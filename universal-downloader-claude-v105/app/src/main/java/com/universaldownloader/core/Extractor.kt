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
 * If no adapter supports the URL, returns Failure("Plataforma não suportada...").
 */
interface ExtractorRegistry {
    suspend fun extract(url: String): ExtractionResult
}
