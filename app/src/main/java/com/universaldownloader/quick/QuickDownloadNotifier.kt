package com.universaldownloader.quick

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.universaldownloader.R
import com.universaldownloader.core.download.DownloadNotifications
import com.universaldownloader.core.quick.QuickAction
import com.universaldownloader.core.quick.QuickDownloadMachine
import com.universaldownloader.core.quick.QuickEffect
import com.universaldownloader.core.quick.QuickEvent
import com.universaldownloader.core.quick.QuickState

/**
 * v1.0.11 — Android side of the quick-download notification. The logic
 * (states, events, buttons, texts) is the pure [QuickDownloadMachine]; this
 * object only persists the state, renders it as a standard notification and
 * runs the effects.
 *
 * Standard APIs only: NotificationCompat, RemoteInput (text field to paste
 * or type a link), action buttons → [QuickActionReceiver] (broadcast) or
 * [ClipboardPasteActivity] (reads the clipboard), and [QuickStartWorker]
 * (WorkManager) to analyse and queue the download in the background.
 */
object QuickDownloadNotifier {

    const val NOTIFICATION_ID = 0x51D0
    /** Entry / preparing: silent. */
    const val CHANNEL_ENTRY = "quick_download_entry"
    /** A link to act on: may pop up (heads-up), like the requested "copied link" prompt. */
    const val CHANNEL_LINK = "quick_download_link"

    const val ACTION_CONFIRM = "com.universaldownloader.quick.CONFIRM"
    const val ACTION_TYPED = "com.universaldownloader.quick.TYPED"
    const val ACTION_CHOOSE = "com.universaldownloader.quick.CHOOSE"
    const val ACTION_DOWNLOAD = "com.universaldownloader.quick.DOWNLOAD"
    const val ACTION_DISMISS = "com.universaldownloader.quick.DISMISS"
    const val EXTRA_CHOICE = "choice"
    const val KEY_TEXT = "quick_link_text"

    private const val PREFS = "quick_download"
    private const val KEY_STATE = "state"

    fun load(context: Context): QuickState =
        QuickDownloadMachine.decode(prefs(context).getString(KEY_STATE, null))

    private fun save(context: Context, state: QuickState) {
        prefs(context).edit().putString(KEY_STATE, QuickDownloadMachine.encode(state)).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** One event → new state → notification + effect. Thread-safe. */
    @Synchronized
    fun dispatch(context: Context, event: QuickEvent) {
        val app = context.applicationContext
        val old = load(app)
        val transition = QuickDownloadMachine.reduce(old, event)
        val new = transition.state
        save(app, new)
        when (val effect = transition.effect) {
            is QuickEffect.StartDownload -> {
                render(app, new, alert = false)
                QuickStartWorker.enqueue(app, effect.url, effect.choice)
            }
            QuickEffect.Hide -> hide(app)
            null -> {
                // Pop up only when a link newly appears (copied link / pasted link).
                val alert = (new is QuickState.Offered || new is QuickState.Ready) && new::class != old::class
                if (new != old || event is QuickEvent.LinkTyped) render(app, new, alert)
            }
        }
    }

    /** Removes the notification (or shows the entry state while the 8–9 watcher service needs one). */
    fun hide(context: Context) {
        if (ClipboardWatchService.running) {
            render(context, QuickState.Idle(), alert = false)
        } else {
            runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
        }
    }

    fun render(context: Context, state: QuickState, alert: Boolean) {
        DownloadNotifications.notifySafely(context, NOTIFICATION_ID, build(context, state, alert))
    }

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ENTRY) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ENTRY, "Download rápido", NotificationManager.IMPORTANCE_LOW)
            )
        }
        if (manager.getNotificationChannel(CHANNEL_LINK) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_LINK, "Link copiado", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    fun build(context: Context, state: QuickState, alert: Boolean): Notification {
        ensureChannels(context)
        val linkState = state is QuickState.Offered || state is QuickState.Ready
        val (title, text) = QuickDownloadMachine.content(state)
        val builder = NotificationCompat.Builder(context, if (linkState) CHANNEL_LINK else CHANNEL_ENTRY)
            .setSmallIcon(R.drawable.ic_notif_quick)
            .setLargeIcon(DownloadNotifications.appIcon(context))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setColor(ContextCompat.getColor(context, R.color.notification_accent))
            .setContentIntent(DownloadNotifications.openApp(context))
            .setDeleteIntent(broadcast(context, ACTION_DISMISS, 1))
            .setOnlyAlertOnce(!alert)
            .setSilent(!alert)
        if (state is QuickState.Starting) builder.setProgress(0, 0, true).setOngoing(true)
        if (ClipboardWatchService.running && state is QuickState.Idle) builder.setOngoing(true)
        QuickDownloadMachine.actionsFor(state).forEach { action ->
            builder.addAction(actionFor(context, action, QuickDownloadMachine.label(action, state)))
        }
        return builder.build()
    }

    private fun actionFor(context: Context, action: QuickAction, label: String): NotificationCompat.Action {
        val icon = R.drawable.ic_notif_quick
        return when (action) {
            QuickAction.PASTE_CLIPBOARD -> NotificationCompat.Action.Builder(
                icon, label,
                PendingIntent.getActivity(
                    context, 10,
                    Intent(context, ClipboardPasteActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            ).build()
            QuickAction.TYPE_LINK -> NotificationCompat.Action.Builder(
                icon, label, broadcast(context, ACTION_TYPED, 11, mutable = true)
            ).addRemoteInput(
                RemoteInput.Builder(KEY_TEXT).setLabel("Cole ou digite o link").build()
            ).setAllowGeneratedReplies(false).build()
            QuickAction.CONFIRM_PASTE -> NotificationCompat.Action.Builder(
                icon, label, broadcast(context, ACTION_CONFIRM, 12)
            ).build()
            QuickAction.CHOOSE_VIDEO -> NotificationCompat.Action.Builder(
                icon, label, broadcast(context, ACTION_CHOOSE, 13) { putExtra(EXTRA_CHOICE, "VIDEO") }
            ).build()
            QuickAction.CHOOSE_AUDIO -> NotificationCompat.Action.Builder(
                icon, label, broadcast(context, ACTION_CHOOSE, 14) { putExtra(EXTRA_CHOICE, "AUDIO") }
            ).build()
            QuickAction.DOWNLOAD -> NotificationCompat.Action.Builder(
                icon, label, broadcast(context, ACTION_DOWNLOAD, 15)
            ).build()
            QuickAction.DISMISS -> NotificationCompat.Action.Builder(
                icon, label, broadcast(context, ACTION_DISMISS, 16)
            ).build()
        }
    }

    private fun broadcast(
        context: Context,
        action: String,
        requestCode: Int,
        mutable: Boolean = false,
        extras: Intent.() -> Unit = {}
    ): PendingIntent {
        val intent = Intent(context, QuickActionReceiver::class.java).setAction(action).apply(extras)
        // RemoteInput needs a MUTABLE PendingIntent (the system adds the typed text).
        val mutability = if (mutable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else if (mutable) {
            0
        } else {
            PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getBroadcast(context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutability)
    }

    // ------------------------------------------------------------ app hooks

    /**
     * The app went to the background ([com.universaldownloader.ui.MainActivity.onStop]).
     * - Android 8–9: starts [ClipboardWatchService] (background clipboard
     *   reading is still allowed there), so a copied link pops up by itself.
     * - Android 10+: background apps CANNOT read the clipboard, so the entry
     *   notification ("Baixar um link": Colar link / Digitar link) is posted
     *   instead, ready for the user. Never replaces a link the user is
     *   acting on.
     */
    fun onAppBackground(context: Context) {
        val app = context.applicationContext
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            runCatching { ContextCompat.startForegroundService(app, Intent(app, ClipboardWatchService::class.java)) }
        } else if (load(app) is QuickState.Idle) {
            render(app, QuickState.Idle(), alert = false)
        }
    }

    /** The app is visible again: the in-app clipboard banner takes over. */
    fun onAppForeground(context: Context) {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            runCatching { app.stopService(Intent(app, ClipboardWatchService::class.java)) }
        }
        val state = load(app)
        if (state is QuickState.Idle || state is QuickState.Offered) {
            save(app, QuickState.Idle())
            runCatching { NotificationManagerCompat.from(app).cancel(NOTIFICATION_ID) }
        }
    }
}
