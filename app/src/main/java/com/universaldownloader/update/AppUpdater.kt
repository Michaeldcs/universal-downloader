package com.universaldownloader.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import com.universaldownloader.R
import com.universaldownloader.core.RepositoryProvider
import com.universaldownloader.core.download.DownloadNotifications
import com.universaldownloader.core.model.DownloadStatus
import com.universaldownloader.core.quick.QuickState
import com.universaldownloader.core.update.AppVersion
import com.universaldownloader.core.update.ReleaseInfo
import com.universaldownloader.core.update.ReleaseParser
import com.universaldownloader.core.update.UpdatePolicy
import com.universaldownloader.quick.QuickDownloadNotifier
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * v1.1.0 — APK self-update from the GitHub releases of
 * https://github.com/Michaeldcs/universal-downloader.
 *
 * 1. CHECK (≈ once a day, on app start and by a daily background job): the
 *    anonymous `releases/latest` API (no key, no cookie, no login) →
 *    [ReleaseParser] → newer than the installed version? ([UpdatePolicy]).
 * 2. DOWNLOAD in the background, on unmetered Wi-Fi only, resumable (a
 *    plain WorkManager job is stopped after 10 minutes; it continues where
 *    it stopped). The APK is checked before use: complete, same package,
 *    higher versionCode and — on Android 9+ — the SAME signing certificate
 *    as the installed app (otherwise Android would refuse it anyway).
 * 3. INSTALL with PackageInstaller, only when no download is active
 *    ([UpdatePolicy.installBlock]) and the app is not on screen (or the user
 *    tapped "Instalar"). A normal app can NEVER install silently on
 *    Android 8–11: the system shows one confirmation. On Android 12+ the
 *    app asks for `USER_ACTION_NOT_REQUIRED`, which Android grants for an
 *    app updating itself once "install unknown apps" is allowed for it;
 *    if the system still wants a confirmation, it is one tap.
 *
 * The yt-dlp self-update (YtDlpEngine.maybeUpdateYtDlp, daily) is separate
 * and unchanged.
 */
object AppUpdater {

    const val CHANNEL = "app_updates"
    const val NOTIFICATION_ID = 0x51E0
    const val ACTION_INSTALL = "com.universaldownloader.update.INSTALL"
    const val ACTION_STATUS = "com.universaldownloader.update.STATUS"

    private const val PREFS = "app_update"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_PENDING_TAG = "pending_tag"
    private const val KEY_PENDING_URL = "pending_url"
    private const val KEY_PENDING_SIZE = "pending_size"
    private const val KEY_PENDING_NAME = "pending_name"
    private const val KEY_READY_FILE = "ready_file"
    private const val KEY_READY_TAG = "ready_tag"
    private const val KEY_REJECTED_TAG = "rejected_tag"
    private const val KEY_AUTO_FAILED_TAG = "auto_failed_tag"

    /** Set by MainActivity.onStart/onStop. In PiP the activity stays started (= visible). */
    @Volatile
    var appVisible: Boolean = false

    private val http: OkHttpClient by lazy {
        // Plain client: OkHttp keeps NO cookies by default; no auth header is ever sent.
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun updatesDir(context: Context) = File(context.filesDir, "updates").apply { mkdirs() }

    fun installedInfo(context: Context): PackageInfo =
        context.packageManager.getPackageInfo(context.packageName, 0)

    // ------------------------------------------------------------- hooks

    /** Application.onCreate: tidy old files and schedule the daily check (+ one now, gated). */
    fun onAppCreate(context: Context) {
        val app = context.applicationContext
        runCatching { cleanupInstalled(app) }
        runCatching { UpdateWorker.schedulePeriodic(app) }
        runCatching { UpdateWorker.enqueue(app, UpdateWorker.MODE_CHECK) }
    }

    fun onAppForeground() {
        appVisible = true
    }

    /** The app left the screen: a ready update may be installed now (gate permitting). */
    fun onAppBackground(context: Context) {
        appVisible = false
        if (readyFile(context) != null) runCatching { UpdateWorker.enqueue(context, UpdateWorker.MODE_INSTALL) }
    }

    /** A download finished (DownloadWorker): a deferred install may proceed. */
    fun onDownloadFinished(context: Context) {
        if (readyFile(context) != null) runCatching { UpdateWorker.enqueue(context, UpdateWorker.MODE_INSTALL) }
    }

    // ------------------------------------------------------------- check

    /** Returns true when a newer release is pending download. */
    fun check(context: Context, force: Boolean = false): Boolean {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        if (!UpdatePolicy.shouldCheck(p.getLong(KEY_LAST_CHECK, 0), now, force)) {
            return p.getString(KEY_PENDING_URL, null) != null
        }
        val request = Request.Builder()
            .url(ReleaseParser.LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "UniversalDownloader-updater")
            .build()
        val body = http.newCall(request).execute().use { response ->
            if (response.code == 404) { // no release published yet
                p.edit().putLong(KEY_LAST_CHECK, now).apply()
                return false
            }
            if (!response.isSuccessful) throw IOException("GitHub releases API: HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
        p.edit().putLong(KEY_LAST_CHECK, now).apply()
        val release = ReleaseParser.parse(body) ?: return false
        if (!UpdatePolicy.isNewer(release, installedInfo(context).versionName)) {
            clearPending(context)
            return false
        }
        if (release.tag == p.getString(KEY_REJECTED_TAG, null)) return false // e.g. different signature
        if (release.tag == p.getString(KEY_READY_TAG, null) && readyFile(context) != null) return false
        p.edit()
            .putString(KEY_PENDING_TAG, release.tag)
            .putString(KEY_PENDING_URL, release.apkUrl)
            .putLong(KEY_PENDING_SIZE, release.apkSize)
            .putString(KEY_PENDING_NAME, release.apkName)
            .apply()
        return true
    }

    private fun pending(context: Context): ReleaseInfo? {
        val p = prefs(context)
        val tag = p.getString(KEY_PENDING_TAG, null) ?: return null
        val url = p.getString(KEY_PENDING_URL, null) ?: return null
        val version = AppVersion.parse(tag) ?: return null
        return ReleaseInfo(tag, version, p.getString(KEY_PENDING_NAME, "update.apk")!!, url, p.getLong(KEY_PENDING_SIZE, 0))
    }

    private fun clearPending(context: Context) {
        prefs(context).edit().remove(KEY_PENDING_TAG).remove(KEY_PENDING_URL)
            .remove(KEY_PENDING_SIZE).remove(KEY_PENDING_NAME).apply()
    }

    // ---------------------------------------------------------- download

    /** Downloads the pending APK (resumable). Throws IOException to let WorkManager retry. */
    fun downloadPending(context: Context) {
        val release = pending(context) ?: return
        if (!ReleaseParser.isAllowedUrl(release.apkUrl)) { clearPending(context); return }
        val target = File(updatesDir(context), UpdatePolicy.apkFileName(release.version))
        val part = File(target.path + ".part")
        if (!(target.isFile && UpdatePolicy.isCompleteDownload(target.length(), release.apkSize))) {
            val already = if (part.isFile) part.length() else 0L
            val builder = Request.Builder().url(release.apkUrl).header("User-Agent", "UniversalDownloader-updater")
            if (already > 0) builder.header("Range", "bytes=$already-")
            http.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("APK download: HTTP ${response.code}")
                val append = already > 0 && response.code == 206
                val input = response.body?.byteStream() ?: throw IOException("APK download: empty body")
                FileOutputStream(part, append).use { out -> input.use { it.copyTo(out, 64 * 1024) } }
            }
            if (!UpdatePolicy.isCompleteDownload(part.length(), release.apkSize)) {
                if (release.apkSize > 0 && part.length() > release.apkSize) part.delete()
                throw IOException("APK download incomplete (${part.length()} of ${release.apkSize})")
            }
            target.delete()
            if (!part.renameTo(target)) throw IOException("Could not finalise the APK file")
        }
        when (val problem = verifyApk(context, target)) {
            null -> {
                prefs(context).edit().putString(KEY_READY_FILE, target.path).putString(KEY_READY_TAG, release.tag).apply()
                clearPending(context)
            }
            else -> {
                target.delete()
                prefs(context).edit().putString(KEY_REJECTED_TAG, release.tag).apply()
                clearPending(context)
                notify(context, "Atualização ${release.tag} não pode ser instalada", problem, null)
            }
        }
    }

    /** null = OK; otherwise the reason, in Portuguese, for the user. */
    private fun verifyApk(context: Context, apk: File): String? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else 0
        @Suppress("DEPRECATION")
        val archive = pm.getPackageArchiveInfo(apk.path, flags) ?: return "O arquivo baixado não é um APK válido."
        if (archive.packageName != context.packageName) return "O APK baixado é de outro aplicativo."
        val installed = installedInfo(context)
        if (PackageInfoCompat.getLongVersionCode(archive) <= PackageInfoCompat.getLongVersionCode(installed)) {
            return "O APK baixado não é mais novo que a versão instalada."
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            val installedSigned = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val a = archive.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
            val b = installedSigned.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
            if (a.isEmpty() || a != b) {
                return "A assinatura é diferente da versão instalada (por exemplo, uma versão de teste/debug). " +
                    "Desinstale o app uma vez e instale a versão oficial do GitHub; depois disso ele se atualiza sozinho."
            }
        }
        return null
    }

    fun readyFile(context: Context): File? =
        prefs(context).getString(KEY_READY_FILE, null)?.let(::File)?.takeIf { it.isFile && it.length() > 0 }

    /** After an update was installed: delete APKs that are not newer than this version. */
    private fun cleanupInstalled(context: Context) {
        val installed = AppVersion.parse(installedInfo(context).versionName) ?: return
        val p = prefs(context)
        p.getString(KEY_READY_TAG, null)?.let(AppVersion::parse)?.let { ready ->
            if (ready <= installed) p.edit().remove(KEY_READY_FILE).remove(KEY_READY_TAG).remove(KEY_AUTO_FAILED_TAG).apply()
        }
        updatesDir(context).listFiles().orEmpty().forEach { file ->
            val version = AppVersion.parse(file.name.removePrefix("UniversalDownloader-").removeSuffix(".part").removeSuffix(".apk"))
            if (version == null || version <= installed) file.delete()
        }
    }

    // ----------------------------------------------------------- install

    /**
     * Installs the ready APK if the gate allows. [userTapped] = the user
     * tapped "Instalar" in the notification (allowed while the app is open,
     * never while a download runs).
     */
    suspend fun installIfAllowed(context: Context, userTapped: Boolean) {
        val apk = readyFile(context)
        val statuses = runCatching {
            RepositoryProvider.engine(context).dao.observeAll().first().map { DownloadStatus.valueOf(it.status) }
        }.getOrElse { listOf(DownloadStatus.DOWNLOADING) } // unknown → assume busy, never risk a download
        val preparing = QuickDownloadNotifier.load(context) is QuickState.Starting
        val tag = prefs(context).getString(KEY_READY_TAG, null) ?: "nova versão"
        when (UpdatePolicy.installBlock(statuses, preparing, appVisible, apk != null, userTapped)) {
            UpdatePolicy.Block.NOTHING_READY -> return
            UpdatePolicy.Block.ACTIVE_DOWNLOAD -> {
                if (userTapped) notify(context, "Atualização $tag pronta",
                    "Será instalada quando o download em andamento terminar.", installTap(context))
                return
            }
            UpdatePolicy.Block.APP_VISIBLE -> {
                notify(context, "Atualização $tag pronta", "Toque para instalar.", installTap(context))
                return
            }
            null -> Unit
        }
        if (!userTapped && prefs(context).getString(KEY_AUTO_FAILED_TAG, null) == tag) {
            // An automatic attempt already failed for this version: only a tap retries (no loops).
            notify(context, "Atualização $tag pronta", "Toque para instalar.", installTap(context))
            return
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            notify(
                context, "Permita atualizar o app",
                "Toque e ative \"Permitir desta fonte\" para o Universal Downloader (uma vez só).",
                PendingIntent.getActivity(
                    context, 31,
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            return
        }
        startSession(context, apk!!)
    }

    private fun startSession(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Android 12+: an app updating itself may skip the prompt (system decides).
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 64 * 1024) }
                    session.fsync(out)
                }
                val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val status = PendingIntent.getBroadcast(
                    context, sessionId,
                    Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION_STATUS),
                    PendingIntent.FLAG_UPDATE_CURRENT or mutable // the system adds the status extras
                )
                session.commit(status.intentSender)
            }
        } catch (t: Throwable) {
            runCatching { installer.abandonSession(sessionId) }
            throw t
        }
    }

    internal fun markAutoFailed(context: Context) {
        prefs(context).getString(KEY_READY_TAG, null)?.let {
            prefs(context).edit().putString(KEY_AUTO_FAILED_TAG, it).apply()
        }
    }

    internal fun clearReady(context: Context) {
        readyFile(context)?.delete()
        prefs(context).edit().remove(KEY_READY_FILE).remove(KEY_READY_TAG).remove(KEY_AUTO_FAILED_TAG).apply()
    }

    // ------------------------------------------------------ notifications

    fun installTap(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 30,
        Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION_INSTALL),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun notify(context: Context, title: String, text: String, tap: PendingIntent?) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Atualizações do app", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif_quick)
            .setLargeIcon(DownloadNotifications.appIcon(context))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setColor(ContextCompat.getColor(context, R.color.notification_accent))
            .setContentIntent(tap ?: DownloadNotifications.openApp(context))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        DownloadNotifications.notifySafely(context, NOTIFICATION_ID, notification)
    }

    fun cancelNotification(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }
}
