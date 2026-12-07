package com.universaldownloader.quick

import android.app.Service
import android.content.ClipboardManager
import android.content.Intent
import android.os.IBinder
import com.universaldownloader.core.quick.QuickEvent
import com.universaldownloader.core.quick.QuickState

/**
 * v1.0.11 — watches the clipboard while the app is in the background, ONLY
 * on Android 8–9 ([QuickDownloadNotifier.onAppBackground] never starts it on
 * Android 10+, where background clipboard reading is blocked by the system).
 *
 * A copied LINK pops up the "Link copiado" notification ([QuickState.Offered]);
 * copied text without a link shows nothing. It is a foreground service, so
 * Android requires its own ongoing notification — that is the quick-download
 * entry notification itself. Stopped when the app is opened again.
 */
class ClipboardWatchService : Service() {

    companion object {
        @Volatile
        var running: Boolean = false
            private set
    }

    private var clipboard: ClipboardManager? = null

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        val text = runCatching {
            clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)
        }.getOrNull()
        runCatching { QuickDownloadNotifier.dispatch(this, QuickEvent.ClipboardChanged(text)) }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        val state = QuickDownloadNotifier.load(this).takeUnless { it is QuickState.Starting } ?: QuickState.Idle()
        runCatching {
            startForeground(QuickDownloadNotifier.NOTIFICATION_ID, QuickDownloadNotifier.build(this, state, alert = false))
        }.onFailure { stopSelf(); return }
        clipboard = getSystemService(ClipboardManager::class.java)
        runCatching { clipboard?.addPrimaryClipChangedListener(listener) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        runCatching { clipboard?.removePrimaryClipChangedListener(listener) }
        running = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
