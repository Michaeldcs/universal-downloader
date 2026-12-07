package com.universaldownloader.core

import com.universaldownloader.core.model.ExtractionResult

/**
 * One platform adapter. Implementations must do REAL extraction (network calls to the
 * platform's public endpoints / a real extractor library). Never return fabricated
 * formats, never bypass DRM, never pretend a protected/private video is downloadable.
 */
interface VideoExtractor {
    /** True when this adapter is responsible for the given URL. */
    fun supports(url: String): Boolean

    /** Analyse the URL and return title/duration/thumbnail/real available formats. */
    suspend fun extract(url: String): ExtractionResult
}

/**
 * Tries the registered adapters in order and returns the first result.
 * v1.0.10: the yt-dlp adapter supports every http(s) URL (no site allowlist),
 * so a link is only reported as failed after extraction itself failed; a
 * non-link input gets "Isto não parece um link".
 */
interface ExtractorRegistry {
    suspend fun extract(url: String): ExtractionResult
}
