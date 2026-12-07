package com.universaldownloader.core.extractors

import java.util.concurrent.ConcurrentHashMap

/**
 * v1.0.10 (amendment) — UNIVERSAL LINK policy: the app downloads from any
 * http(s) link that has video or audio, whatever the site.
 *
 * - No allowlist: [isWebUrl] is the ONLY gate in front of yt-dlp — any
 *   http/https URL with a host. yt-dlp itself picks a site extractor when
 *   it has one and otherwise its GENERIC extractor (HTML5 `<video>`,
 *   `og:video`, embedded players, direct media, HLS/DASH manifests).
 * - Forced generic retry: when yt-dlp's own SITE extractor fails for a site
 *   the app has no dedicated support for (and the error is not "Unsupported
 *   URL", which already means the generic extractor ran and found nothing),
 *   one more attempt is made with `--force-generic-extractor`. The URL is
 *   remembered so the download uses the same extractor as the analysis.
 *   Bounded: exactly one extra attempt, never for YouTube.
 * - Only after every attempt failed does the app say the link failed — and
 *   [EXTRACTION_FAILED_MESSAGE] says extraction failed, never "site not
 *   supported".
 *
 * Always anonymous: no cookies, session, login or credential (same request
 * as v1.0.10 + at most `--force-generic-extractor`).
 */
object GenericExtractorFallback {

    const val FORCE_GENERIC_OPTION = "--force-generic-extractor"

    /** Shown only after yt-dlp (site + generic) and every fallback failed. */
    const val EXTRACTION_FAILED_MESSAGE =
        "Não foi possível extrair vídeo ou áudio deste link: o yt-dlp (extrator do site e " +
            "extrator genérico) e as alternativas do app foram tentados e nenhum encontrou " +
            "uma mídia baixável. A página pode não ter vídeo/áudio público, ou o site " +
            "bloqueou o acesso anônimo."

    /** Input that is not a web link at all (the only up-front refusal). */
    const val NOT_A_LINK_MESSAGE =
        "Isto não parece um link. Cole um endereço que comece com http:// ou https://."

    private val forced = ConcurrentHashMap.newKeySet<String>()

    /** True for any http(s) URL with a host — no site allowlist. */
    fun isWebUrl(url: String): Boolean {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    /**
     * Should a failed first yt-dlp attempt be retried with
     * `--force-generic-extractor`? Only for sites without dedicated app
     * support ([appHasDedicatedSupport] false), not YouTube, and not when
     * the error is already from the generic extractor ("Unsupported URL")
     * or is definitive (DRM, private/login, removed).
     */
    fun shouldForceGeneric(url: String, appHasDedicatedSupport: Boolean, errorText: String): Boolean {
        if (appHasDedicatedSupport || YouTubeBotCheck.isYouTubeUrl(url)) return false
        val lower = errorText.lowercase()
        if (lower.contains("unsupported url") || lower.contains("generic")) return false
        val definitive = listOf(
            "drm", "encrypted", "private", "login required", "log in", "sign in",
            "removed", "deleted", "does not exist", "404"
        )
        return definitive.none { lower.contains(it) }
    }

    /** The analysis only worked with the generic extractor: the download must use it too. */
    fun rememberForced(url: String) {
        forced += key(url)
    }

    fun isForced(url: String): Boolean = key(url) in forced

    internal fun clearMemory() = forced.clear()

    private fun key(url: String) = url.trim()
}
