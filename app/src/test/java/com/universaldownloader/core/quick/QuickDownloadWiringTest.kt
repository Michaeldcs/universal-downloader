package com.universaldownloader.core.quick

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.0.11 — source checks of the notification/service glue, which needs the
 * Android SDK and cannot run as a JVM test. They guard the wiring only; CI
 * compiles it and a real phone proves the behaviour.
 */
class QuickDownloadWiringTest {

    private val main: File = listOfNotNull(
        System.getProperty("ud.src")?.let { File(it).parentFile },
        File("src/main"), File("app/src/main")
    ).first { File(it, "AndroidManifest.xml").isFile }

    private fun read(path: String) = File(main, path).readText()

    @Test
    fun componentsAreDeclaredAndNotExported() {
        val manifest = read("AndroidManifest.xml")
        listOf(".quick.QuickActionReceiver", ".quick.ClipboardPasteActivity", ".quick.ClipboardWatchService").forEach { name ->
            val block = manifest.substringAfter("android:name=\"$name\"").substringBefore("/>")
            assertTrue("$name declared", manifest.contains("android:name=\"$name\""))
            assertTrue("$name not exported", block.contains("android:exported=\"false\""))
        }
        assertTrue(manifest.contains("android.permission.POST_NOTIFICATIONS"))
    }

    @Test
    fun appHooksAndAndroidVersionGateAreInPlace() {
        val activity = read("java/com/universaldownloader/ui/MainActivity.kt")
        assertTrue(activity.contains("QuickDownloadNotifier.onAppBackground(this)"))
        assertTrue(activity.contains("QuickDownloadNotifier.onAppForeground(this)"))
        val notifier = read("java/com/universaldownloader/quick/QuickDownloadNotifier.kt")
        // The background clipboard watcher is started only below Android 10 (Q).
        assertTrue(notifier.contains("if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {\n            runCatching { ContextCompat.startForegroundService"))
        assertTrue("RemoteInput text field", notifier.contains("addRemoteInput("))
    }

    @Test
    fun workersUseThePureLogicAndPostCompletion() {
        val start = read("java/com/universaldownloader/quick/QuickStartWorker.kt")
        assertTrue(start.contains("QuickDefaults.quality(choice, info.videoFormats)"))
        assertTrue(start.contains("explicitFormat = false"))
        val worker = read("java/com/universaldownloader/core/download/DownloadWorker.kt")
        assertTrue(worker.contains("DownloadNotifications.notifyCompleted(applicationContext, id, entity.title, entity.sourceUrl, typeOf(entity))"))
        assertTrue(worker.contains("DownloadNotifications.notifyFailed("))
    }

    @Test
    fun quickGlueStaysAnonymous() {
        val dir = File(main, "java/com/universaldownloader/quick")
        val banned = listOf("CookieManager", "--cookies", "cookies-from-browser", "--username", "--password", "getCookie(")
        dir.listFiles().orEmpty().filter { it.extension == "kt" }.forEach { file ->
            banned.forEach { assertFalse("${file.name} contains $it", file.readText().contains(it)) }
        }
    }
}
