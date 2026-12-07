package com.universaldownloader.core.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.1.0 — source checks of the self-update glue and release signing, which
 * need the Android SDK / AGP and cannot run as JVM tests. CI compiles them;
 * a real phone proves the behaviour.
 */
class UpdateWiringTest {

    private val app: File = listOfNotNull(
        System.getProperty("ud.src")?.let { File(it).parentFile?.parentFile?.parentFile },
        File("."), File("app")
    ).map { it.canonicalFile }
        .first { File(it, "build.gradle.kts").isFile && File(it, "src/main/AndroidManifest.xml").isFile }

    /** The repo root (the module dir's parent). canonicalFile above is what makes parentFile the real parent: absoluteFile keeps a trailing "/." whose parent is the module dir itself. */
    private val root: File get() = app.parentFile ?: app

    private fun read(path: String) = File(app, path).readText()

    @Test
    fun versionIs110AndPackageUnchanged() {
        val gradle = read("build.gradle.kts")
        assertTrue(gradle.contains("versionCode = 14"))
        assertTrue(gradle.contains("versionName = \"1.1.0\""))
        assertTrue(gradle.contains("applicationId = \"com.universaldownloader\""))
    }

    @Test
    fun releaseSigningComesFromPropertiesOrEnvAndFailsWhenMissing() {
        val gradle = read("build.gradle.kts")
        listOf("UD_KEYSTORE_PATH", "UD_KEYSTORE_PASSWORD", "UD_KEY_ALIAS", "UD_KEY_PASSWORD", "keystore.properties")
            .forEach { assertTrue(it, gradle.contains(it)) }
        assertTrue(gradle.contains("throw GradleException("))
        assertTrue(gradle.contains("signingConfig = if (releaseSigningReady) signingConfigs.getByName(\"release\") else null"))
        val ignore = File(root, ".gitignore").readText()
        listOf("keystore.properties", "*.jks", "*.keystore").forEach { assertTrue(it, ignore.contains(it)) }
        assertTrue("no keystore committed", root.walkTopDown()
            .filter { !it.path.contains("/build/") && !it.path.contains("/.git/") }
            .none { it.extension == "jks" || it.extension == "keystore" || it.name == "keystore.properties" })
    }

    @Test
    fun workflowDecodesKeystoreBuildsReleaseAndPublishes() {
        val workflow = File(root, ".github/workflows/build-apk.yml").readText()
        listOf("secrets.UD_KEYSTORE_BASE64", "secrets.UD_KEYSTORE_PASSWORD", "secrets.UD_KEY_ALIAS",
            "secrets.UD_KEY_PASSWORD", "base64 --decode", "assembleRelease", "apksigner\" verify",
            "UniversalDownloader-v\${{ env.APP_VERSION }}", "gh release create", "testDebugUnitTest")
            .forEach { assertTrue(it, workflow.contains(it)) }
    }

    @Test
    fun manifestAndHooks() {
        val manifest = read("src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("android.permission.REQUEST_INSTALL_PACKAGES"))
        val block = manifest.substringAfter("android:name=\".update.UpdateInstallReceiver\"").substringBefore("/>")
        assertTrue(block.contains("android:exported=\"false\""))
        assertTrue(read("src/main/java/com/universaldownloader/core/DownloaderApplication.kt").contains("AppUpdater.onAppCreate(this)"))
        val activity = read("src/main/java/com/universaldownloader/ui/MainActivity.kt")
        assertTrue(activity.contains("AppUpdater.onAppBackground(this)"))
        assertTrue(activity.contains("AppUpdater.onAppForeground()"))
        assertTrue(read("src/main/java/com/universaldownloader/core/download/DownloadWorker.kt").contains("AppUpdater.onDownloadFinished(applicationContext)"))
        // yt-dlp daily self-update untouched.
        assertTrue(read("src/main/java/com/universaldownloader/core/extractors/YtDlpEngine.kt").contains("private fun maybeUpdateYtDlp()"))
    }

    @Test
    fun updaterUsesGateAndStaysAnonymousAndFree() {
        val updater = read("src/main/java/com/universaldownloader/update/AppUpdater.kt")
        assertTrue(updater.contains("UpdatePolicy.installBlock("))
        assertTrue(updater.contains("ReleaseParser.LATEST_RELEASE_URL"))
        assertTrue(updater.contains("USER_ACTION_NOT_REQUIRED"))
        val dir = File(app, "src/main/java/com/universaldownloader/update")
        dir.listFiles().orEmpty().filter { it.extension == "kt" }.forEach { f ->
            val text = f.readText()
            listOf("Authorization", "CookieManager", "cookieJar", "token", "api_key", "apikey").forEach {
                assertFalse("${f.name}: $it", text.contains(it, ignoreCase = it != "Authorization"))
            }
        }
    }
}
