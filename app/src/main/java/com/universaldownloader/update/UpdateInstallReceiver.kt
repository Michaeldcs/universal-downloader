package com.universaldownloader.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.IntentCompat

/**
 * v1.1.0 — (not exported) "Instalar" taps and PackageInstaller results.
 *
 * STATUS_PENDING_USER_ACTION is the system's one confirmation: shown at
 * once when the app is on screen, otherwise as a notification the user taps
 * (Android blocks background apps from opening screens).
 */
class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AppUpdater.ACTION_INSTALL ->
                UpdateWorker.enqueue(context, UpdateWorker.MODE_INSTALL, userTapped = true)
            AppUpdater.ACTION_STATUS -> onStatus(context, intent)
        }
    }

    private fun onStatus(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val shown = AppUpdater.appVisible && runCatching { context.startActivity(confirm) }.isSuccess
                if (!shown) {
                    AppUpdater.notify(
                        context, "Atualização pronta", "Toque para confirmar a instalação.",
                        PendingIntent.getActivity(
                            context, 32, confirm,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                    )
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // Usually the process is replaced before this arrives; tidy up if it does.
                AppUpdater.cancelNotification(context)
                AppUpdater.clearReady(context)
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                // The user said "Cancelar": keep the APK, retry only on a tap.
                AppUpdater.markAutoFailed(context)
                AppUpdater.notify(context, "Atualização não instalada", "Toque para tentar de novo.", AppUpdater.installTap(context))
            }
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                AppUpdater.clearReady(context)
                AppUpdater.notify(
                    context, "Não foi possível atualizar",
                    "A versão instalada tem outra assinatura (ex.: versão de teste). Desinstale o app uma vez e " +
                        "instale a versão oficial do GitHub.",
                    null
                )
            }
            else -> {
                AppUpdater.markAutoFailed(context)
                AppUpdater.notify(
                    context, "Não foi possível atualizar",
                    (message ?: "Erro $status") + " — toque para tentar de novo.",
                    AppUpdater.installTap(context)
                )
            }
        }
    }
}
