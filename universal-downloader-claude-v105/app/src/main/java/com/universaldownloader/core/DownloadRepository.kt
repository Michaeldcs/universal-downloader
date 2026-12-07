package com.universaldownloader.core

import com.universaldownloader.core.model.DownloadItem
import com.universaldownloader.core.model.DownloadType
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.VideoInfo
import com.universaldownloader.core.extractors.YtDlpEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Single entry point for the UI layer. Implemented by the engine module
 * (see core/RepositoryProvider.kt — [RepositoryProvider.create]).
 *
 * All operations are real: extraction hits the network, downloads stream real
 * bytes with OkHttp, audio extraction/merging uses FFmpeg, history is stored
 * in Room. Nothing here is simulated.
 */
interface DownloadRepository {
    /** Analyse a pasted link (platform detection + formats). Runs on IO. */
    suspend fun extract(url: String): ExtractionResult

    /** All downloads (videos + audios), newest first. Videos and audios are
     *  separated by the UI using [DownloadItem.type]. */
    fun downloadsFlow(): Flow<List<DownloadItem>>

    /**
     * Start a download. Returns the download id.
     * @param info the analysed video
     * @param type VIDEO (merge video+audio if needed) or AUDIO (extract to MP3)
     * @param qualityLabel "720p"/"1080p"/"1440p"/"2160p" for video, "128"/"192"/"320" (kbps) for audio
     * @param outputDirUri SAF tree URI chosen by the user, or null for the default folder
     */
    suspend fun startDownload(
        info: VideoInfo,
        type: DownloadType,
        qualityLabel: String,
        outputDirUri: String?,
        /** v1.0.8: true quando o usuário escolheu a qualidade (→ `-f <ids>`). */
        explicitFormat: Boolean = false
    ): String

    suspend fun pauseDownload(id: String)
    suspend fun resumeDownload(id: String)
    suspend fun cancelDownload(id: String)
    suspend fun deleteDownload(id: String)

    /** True when an identical download (same URL + type + quality) already exists. */
    suspend fun isDuplicate(url: String, type: DownloadType, qualityLabel: String): Boolean

    /** User-chosen output folder (SAF tree URI) or null = default folder. */
    suspend fun setOutputDir(uri: String?)
    fun outputDirFlow(): Flow<String?>

    /** Returns a video URL found in the clipboard, or null. */
    suspend fun detectClipboardLink(): String?

    /** Estado da preparação do extrator yt-dlp (a UI mostra "Preparando…" enquanto inicializa). */
    fun extractorStateFlow(): StateFlow<YtDlpEngine.State>

    /** Tenta preparar o extrator yt-dlp de novo após uma falha; devolve o estado final. */
    suspend fun retryExtractorInit(): YtDlpEngine.State
}
