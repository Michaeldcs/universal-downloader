package com.universaldownloader.update

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * v1.1.0 — background jobs of the APK self-update ([AppUpdater]).
 * - CHECK: any network; at most about once a day (gated in [AppUpdater.check]).
 * - DOWNLOAD: unmetered network only (Wi-Fi), resumable, retried with backoff.
 * - INSTALL: no network; installs only if the gate allows.
 */
class UpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    companion object {
        const val KEY_MODE = "mode"
        const val KEY_USER_TAPPED = "user_tapped"
        const val MODE_CHECK = "check"
        const val MODE_DOWNLOAD = "download"
        const val MODE_INSTALL = "install"

        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<UpdateWorker>(24, TimeUnit.HOURS)
                .setInputData(workDataOf(KEY_MODE to MODE_CHECK))
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build()
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork("app-update-periodic", ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun enqueue(context: Context, mode: String, userTapped: Boolean = false) {
            val network = when (mode) {
                MODE_CHECK -> NetworkType.CONNECTED
                MODE_DOWNLOAD -> NetworkType.UNMETERED
                else -> NetworkType.NOT_REQUIRED
            }
            val request = OneTimeWorkRequestBuilder<UpdateWorker>()
                .setInputData(workDataOf(KEY_MODE to mode, KEY_USER_TAPPED to userTapped))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()
            val policy = if (mode == MODE_INSTALL) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            WorkManager.getInstance(context).enqueueUniqueWork("app-update-$mode", policy, request)
        }
    }

    override suspend fun doWork(): Result {
        val context = applicationContext
        return try {
            when (inputData.getString(KEY_MODE)) {
                MODE_CHECK -> {
                    if (AppUpdater.check(context)) enqueue(context, MODE_DOWNLOAD)
                    AppUpdater.installIfAllowed(context, userTapped = false)
                }
                MODE_DOWNLOAD -> {
                    AppUpdater.downloadPending(context)
                    AppUpdater.installIfAllowed(context, userTapped = false)
                }
                MODE_INSTALL -> AppUpdater.installIfAllowed(context, inputData.getBoolean(KEY_USER_TAPPED, false))
            }
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            // Network/download problem: try again later (download resumes).
            if (runAttemptCount < 8) Result.retry() else Result.failure()
        } catch (t: Throwable) {
            android.util.Log.w("UpdateWorker", "update step failed", t)
            Result.failure()
        }
    }
}
