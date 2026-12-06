package com.universaldownloader.core.model

/** Platforms the app can identify. UNKNOWN = not recognized (show a clear error, never a fake download). */
enum class Platform(val displayName: String) {
    YOUTUBE("YouTube"),
    INSTAGRAM("Instagram"),
    TIKTOK("TikTok"),
    FACEBOOK("Facebook"),
    X("X / Twitter"),
    VIMEO("Vimeo"),
    PINTEREST("Pinterest"),
    DIRECT("Link direto"),
    UNKNOWN("Desconhecida")
}

/** One downloadable video stream. videoOnly=true means it has no audio track (DASH) and must be merged with an audio stream. */
data class VideoFormat(
    val qualityLabel: String, // e.g. "720p", "1080p"
    val height: Int, // e.g. 720, 1080, 1440, 2160
    val url: String,
    val mimeType: String, // e.g. "video/mp4"
    val sizeBytes: Long?,
    val videoOnly: Boolean,
    val fps: Int? = null
)

/** One downloadable audio-only stream. */
data class AudioFormat(
    val bitrateKbps: Int, // e.g. 128, 192, 320 (approx. from source; never claim above the source)
    val url: String,
    val mimeType: String, // e.g. "audio/mp4"
    val sizeBytes: Long?
)

data class VideoInfo(
    val url: String,
    val title: String,
    val author: String,
    val durationSeconds: Long,
    val thumbnailUrl: String?,
    val platform: Platform,
    val videoFormats: List<VideoFormat>, // only formats <= the source's real max quality
    val audioFormats: List<AudioFormat>
)

/** Result of analysing a pasted link. */
sealed class ExtractionResult {
    data class Success(val info: VideoInfo) : ExtractionResult()
    data class Failure(
        val message: String, // user-facing, in PT-BR
        val needsLogin: Boolean = false,
        val platform: Platform = Platform.UNKNOWN,
        /** True quando vale a pena tentar de novo (ex.: extrator falhou ao preparar). A UI mostra "Tentar novamente". */
        val canRetry: Boolean = false,
        /**
         * True quando outro adaptador que também suporte a URL ainda pode
         * tentar (ex.: a extração direta não achou o vídeo, mas o yt-dlp
         * pode conseguir). O [com.universaldownloader.core.extractors.ExtractorRegistryImpl]
         * só passa para o próximo adaptador quando a falha tem este flag.
         */
        val canFallback: Boolean = false,
        /**
         * True quando a falha é "o motor yt-dlp não está disponível neste
         * aparelho" (a inicialização falhou e o motor foi desabilitado).
         * O [com.universaldownloader.core.extractors.ExtractorRegistryImpl]
         * nunca deixa uma falha dessas sobrescrever uma falha anterior
         * com mais informação (ex.: o erro honesto do extrator direto do
         * Facebook/X/Pinterest) — ela só é devolvida quando não há
         * nenhuma outra falha na cadeia (ex.: TikTok/Instagram, que só
         * têm o yt-dlp).
         */
        val engineUnavailable: Boolean = false
    ) : ExtractionResult()
}

enum class DownloadType { VIDEO, AUDIO }

enum class DownloadStatus { QUEUED, DOWNLOADING, PAUSED, COMPLETED, FAILED, CANCELLED }

data class DownloadItem(
    val id: String,
    val title: String,
    val sourceUrl: String,
    val type: DownloadType,
    val qualityLabel: String, // e.g. "1080p" or "MP3 192 kbps"
    val progress: Int, // 0..100
    val status: DownloadStatus,
    val filePath: String?,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val thumbnailUrl: String?,
    val errorMessage: String?,
    val createdAt: Long
)
