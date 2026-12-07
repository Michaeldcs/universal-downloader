package com.universaldownloader.quick

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.universaldownloader.core.quick.QuickEvent

/**
 * v1.0.11 — buttons of the quick-download notification (not exported).
 * Maps each action to a pure [QuickEvent]; [QuickDownloadNotifier] does the
 * rest (state, notification, starting the background download).
 */
class QuickActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = when (intent.action) {
            QuickDownloadNotifier.ACTION_CONFIRM -> QuickEvent.ConfirmOffered
            QuickDownloadNotifier.ACTION_TYPED -> QuickEvent.LinkTyped(
                RemoteInput.getResultsFromIntent(intent)?.getCharSequence(QuickDownloadNotifier.KEY_TEXT)
            )
            QuickDownloadNotifier.ACTION_CHOOSE -> QuickEvent.Choose(intent.getStringExtra(QuickDownloadNotifier.EXTRA_CHOICE))
            QuickDownloadNotifier.ACTION_DOWNLOAD -> QuickEvent.DownloadTapped
            QuickDownloadNotifier.ACTION_DISMISS -> QuickEvent.Dismiss
            else -> return
        }
        runCatching { QuickDownloadNotifier.dispatch(context, event) }
    }
}
