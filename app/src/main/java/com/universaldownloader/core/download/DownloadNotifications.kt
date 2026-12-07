package com.universaldownloader.core.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.universaldownloader.R
import com.universaldownloader.core.model.DownloadType
import com.universaldownloader.core.quick.DownloadNotificationText
import com.universaldownloader.ui.MainActivity

/**
 * v1.0.11 — notifications of a download (progress, finished, failed), used
 * by [DownloadWorker] for EVERY download (started in the app or from the
 * quick-download notification). Texts come from the pure, unit-tested
 * [DownloadNotificationText].
 *
 * - Progress: app icon (large icon), the title of what is downloading, the
 *   standard progress bar (indeterminate while preparing), and an ANIMATED
 *   small icon that differs for video (screen + moving bar) and audio
 *   (equalizer). The small icon is an `animation-list`: the status bar
 *   animates it on most devices, but Android does not guarantee it (custom
 *   animations inside notifications are not supported on Android 12+), so
 *   the progress bar is the reliable "loading" animation.
 * - Finished: "Vídeo baixado / Áudio baixado", naming where it is listed in
 *   the app (platform folder for videos, "Áudios" for audio). Tapping it
 *   opens the app. Separate id, so it stays after the worker ends.
 */
object DownloadNotifications {

    /** Same channel the worker always used for progress (kept, IMPORTANCE_LOW). */
    const val CHANNEL_PROGRESS = DownloadWorker.CHANNEL_ID
    const val CHANNEL_DONE = "universal_downloader_done"

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_PROGRESS) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_PROGRESS, "Downloads", NotificationManager.IMPORTANCE_LOW)
            )
        }
        if (manager.getNotificationChannel(CHANNEL_DONE) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_DONE, "Downloads concluídos", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }

    fun animatedIcon(type: DownloadType): Int =
        if (type == DownloadType.AUDIO) R.drawable.ic_notif_audio_anim else R.drawable.ic_notif_video_anim

    fun progress(context: Context, title: String?, type: DownloadType, percent: Int): Notification =
        NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(animatedIcon(type))
            .setLargeIcon(appIcon(context))
            .setContentTitle(DownloadNotificationText.progressTitle(title, null))
            .setContentText(DownloadNotificationText.progressText(type, percent))
            .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
            .setColor(ContextCompat.getColor(context, R.color.notification_accent))
            .setContentIntent(openApp(context))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    fun completionId(downloadId: String): Int = ("done-$downloadId").hashCode()

    fun notifyCompleted(context: Context, downloadId: String, title: String?, sourceUrl: String, type: DownloadType) {
        notifySafely(
            context, completionId(downloadId),
            NotificationCompat.Builder(context, CHANNEL_DONE)
                .setSmallIcon(R.drawable.ic_notif_done)
                .setLargeIcon(appIcon(context))
                .setContentTitle(DownloadNotificationText.completionTitle(type))
                .setContentText(DownloadNotificationText.completionText(title, sourceUrl, type))
                .setColor(ContextCompat.getColor(context, R.color.notification_accent))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build()
        )
    }

    fun notifyFailed(context: Context, downloadId: String, title: String?, error: String?) {
        notifySafely(
            context, completionId(downloadId),
            NotificationCompat.Builder(context, CHANNEL_DONE)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setLargeIcon(appIcon(context))
                .setContentTitle(DownloadNotificationText.failureTitle())
                .setContentText(DownloadNotificationText.failureText(title, error))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build()
        )
    }

    /** Posts only when notifications are allowed (POST_NOTIFICATIONS on Android 13+); never throws. */
    fun notifySafely(context: Context, id: Int, notification: Notification) {
        runCatching {
            ensureChannels(context)
            val manager = NotificationManagerCompat.from(context)
            if (manager.areNotificationsEnabled()) manager.notify(id, notification)
        }
    }

    /** The app's launcher icon as a bitmap (adaptive icons cannot be decoded with BitmapFactory). */
    fun appIcon(context: Context): Bitmap? = runCatching {
        ContextCompat.getDrawable(context, R.mipmap.ic_launcher)?.toBitmap(128, 128)
    }.getOrNull()

    fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}
