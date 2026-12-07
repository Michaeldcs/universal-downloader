package com.universaldownloader.quick

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.universaldownloader.core.RepositoryProvider
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.quick.MediaChoice
import com.universaldownloader.core.quick.QuickDefaults
import com.universaldownloader.core.quick.QuickEvent
import com.universaldownloader.core.quick.QuickState

/**
 * v1.0.11 — the yellow "Baixar" of the quick-download notification, in the
 * background: analyses the link (the same anonymous extraction as the app)
 * and queues the download with the app's default quality for the chosen
 * VIDEO/AUDIO. The existing [com.universaldownloader.core.download.DownloadWorker]
 * then downloads it with its own progress and "downloaded" notifications.
 * The link is filed exactly like an in-app download, so it lands in its
 * platform folder ([com.universaldownloader.core.model.SourceFolders]).
 */
class QuickStartWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    companion object {
        const val KEY_URL = "url"
        const val KEY_CHOICE = "choice"

        fun enqueue(context: Context, url: String, choice: MediaChoice) {
            val request = OneTimeWorkRequestBuilder<QuickStartWorker>()
                .setInputData(workDataOf(KEY_URL to url, KEY_CHOICE to choice.name))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .addTag("quick-start")
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("quick-start", ExistingWorkPolicy.KEEP, request)
        }
    }

    /** Needed for expedited work on Android 11 and older: the "preparing" notification. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val url = inputData.getString(KEY_URL).orEmpty()
        val choice = MediaChoice.parse(inputData.getString(KEY_CHOICE)) ?: MediaChoice.VIDEO
        // Own id: WorkManager removes this notification when the worker ends,
        // and that must never remove the quick notification's result/hint.
        return ForegroundInfo(
            QuickDownloadNotifier.NOTIFICATION_ID + 1,
            QuickDownloadNotifier.build(applicationContext, QuickState.Starting(url, choice), alert = false),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    override suspend fun doWork(): Result {
        val url = inputData.getString(KEY_URL)
        val choice = MediaChoice.parse(inputData.getString(KEY_CHOICE))
        if (url == null || choice == null) {
            QuickDownloadNotifier.dispatch(applicationContext, QuickEvent.StartFailed("Pedido inválido."))
            return Result.success()
        }
        val event = try {
            val repository = RepositoryProvider.create(applicationContext)
            when (val result = repository.extract(url)) {
                is ExtractionResult.Success -> {
                    val info = result.info
                    val quality = QuickDefaults.quality(choice, info.videoFormats)
                    if (repository.isDuplicate(info.url, choice.downloadType, quality)) {
                        QuickEvent.StartFailed("Esse download já está na lista.")
                    } else {
                        repository.startDownload(info, choice.downloadType, quality, null, explicitFormat = false)
                        QuickEvent.Started
                    }
                }
                is ExtractionResult.Failure -> QuickEvent.StartFailed(result.message)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            QuickEvent.StartFailed("Não foi possível iniciar o download: " + (t.message ?: t.javaClass.simpleName))
        }
        QuickDownloadNotifier.dispatch(applicationContext, event)
        return Result.success()
    }
}
