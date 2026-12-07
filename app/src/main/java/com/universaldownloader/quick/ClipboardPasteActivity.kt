package com.universaldownloader.quick

import android.app.Activity
import android.content.ClipboardManager
import android.os.Bundle
import com.universaldownloader.core.quick.QuickEvent

/**
 * v1.0.11 — the "Colar link" button of the quick-download notification.
 *
 * Android 10+ lets an app read the clipboard ONLY while it has input focus
 * (or is the keyboard). A notification button or a background service never
 * has focus, so this invisible, translucent activity is opened for a moment:
 * it reads the clipboard once it has focus, passes the text to the pure
 * state machine (a non-link shows a hint, never starts anything) and closes
 * at once. No app screen is shown. Android 12+ shows its own toast
 * ("… colou da área de transferência"), which cannot be suppressed.
 */
class ClipboardPasteActivity : Activity() {

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        val text = runCatching {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)
        }.getOrNull()
        runCatching { QuickDownloadNotifier.dispatch(this, QuickEvent.PasteFromClipboard(text)) }
        finish()
        overridePendingTransition(0, 0)
    }
}
