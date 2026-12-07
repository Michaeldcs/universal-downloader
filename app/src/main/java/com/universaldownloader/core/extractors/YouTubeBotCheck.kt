package com.universaldownloader.core.extractors

import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform
import java.util.concurrent.ConcurrentHashMap

/**
 * YouTube bot-check policy for yt-dlp (and the NewPipe fallback).
 *
 * v1.0.9 introduced this object after a PUBLIC video failed with
 * `[youtube] …: Sign in to confirm you're not a bot` and the app wrongly
 * reported it as "requires login".
 *
 * v1.0.10 — ANONYMOUS ONLY, and the client order was WRONG in v1.0.9.
 * Evidence read from the yt-dlp 2026.12.06 source (`yt_dlp/extractor/
 * youtube/_base.py` and `_video.py`, the binary bundled in this version):
 *
 * - v1.0.9 forced `player_client=android,web` first. In 2026.12.06 both
 *   `android` and `web` (and `web_embedded`, `mweb`, `ios`, `tv_simply`,
 *   `android_vr`) have `GVS_PO_TOKEN_POLICY` with `required=True` for
 *   HTTPS/DASH — without a PO token their streams are refused, and
 *   `android_vr` is noted as fully 403'd since 2026.08.17. Forcing them is
 *   what kept the Shorts link failing even with `player_client=android`.
 * - yt-dlp's own logged-out default is `_DEFAULT_CLIENTS = ('tv_samsung',
 *   'visionos')` — clients WITHOUT a GVS PO-token requirement. So the
 *   first attempt is now the yt-dlp default: no `--extractor-args` at all,
 *   exactly like Seal.
 * - Fallbacks (only after a bot-check) are the other PO-token-free
 *   clients of 2026.12.06: `tv`, then `visionos` alone (it does not need
 *   the JS player, so it still works if JS challenge solving fails), then
 *   `tv_downgraded`. No client that requires a PO token is ever forced.
 * - Retry ("Tentar novamente") never repeats the identical request: each
 *   new analysis of the same URL ROTATES the client order (the first
 *   request is a different client than last time) and, through the
 *   recovery in SocialExtractor, a fresh yt-dlp update check. After
 *   [MAX_ROUNDS] fully bot-checked analyses within [ROUND_WINDOW_MS], the
 *   app stops offering retry and says plainly that every anonymous client
 *   was blocked (this is an IP-reputation block; changing network is the
 *   only anonymous remedy) — no infinite loop.
 * - Never cookies, sessions, tokens obtained from an account, or login.
 *   A bot-check is never mapped to "requires login"; `needsLogin` stays for
 *   genuinely private / age-restricted / members-only content.
 *
 * Pure functions + in-memory state, tested on the JVM.
 */
object YouTubeBotCheck {

    /**
     * Client order. `null` = no `--extractor-args` (yt-dlp's own default
     * clients, which avoid PO-token clients when logged out).
     */
    val CLIENT_ATTEMPTS: List<String?> = listOf(null, "tv", "visionos", "tv_downgraded")

    /**
     * Clients whose video streams require a PO token in yt-dlp 2026.12.06
     * (GVS policy `required=True`) or that are documented as blocked —
     * never forced by the app.
     */
    val PO_TOKEN_CLIENTS: Set<String> = setOf(
        "android", "android_vr", "ios", "web", "web_embedded", "web_safari",
        "mweb", "tv_simply", "web_music", "web_creator"
    )

    /** Pause between clients after a bot-check. */
    const val RETRY_DELAY_MS = 1_200L

    /** Fully bot-checked analyses of one URL before retry is no longer offered. */
    const val MAX_ROUNDS = 3

    /** Window after which the round counter of a URL resets (try again later). */
    const val ROUND_WINDOW_MS = 30L * 60 * 1000

    /** Public video blocked by the bot-check (retry is still useful). */
    const val BOT_CHECK_MESSAGE =
        "O YouTube pediu uma confirmação de que você não é um robô e bloqueou esta " +
            "tentativa. O vídeo é público — não é preciso login. Toque em " +
            "\"Tentar novamente\": a próxima tentativa usa outro cliente do YouTube."

    /** Every anonymous client was blocked repeatedly — no more retry offered. */
    const val BOT_CHECK_EXHAUSTED_MESSAGE =
        "O YouTube bloqueou todas as tentativas anônimas para este vídeo (verificação " +
            "de robô em todos os clientes). Esse bloqueio vem da rede/IP, não do vídeo — " +
            "o app não usa login nem cookies. Tente mais tarde ou em outra rede " +
            "(Wi-Fi ↔ dados móveis)."

    /** `--extractor-args` value for [clients]. */
    fun extractorArgs(clients: String): String = "youtube:player_client=$clients"

    fun isYouTubeUrl(url: String): Boolean {
        val host = runCatching { java.net.URL(url.trim()).host.lowercase() }.getOrNull() ?: return false
        return host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtu.be" || host == "youtube-nocookie.com" ||
            host.endsWith(".youtube-nocookie.com")
    }

    /**
     * Bot-check error ("Sign in to confirm you're not a bot", straight or
     * curly apostrophe) — or NewPipe's SignInConfirmNotBotException.
     */
    fun isBotCheck(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.lowercase().replace('’', '\'')
        return lower.contains("not a bot") ||
            lower.contains("confirm you're not a robot") ||
            lower.contains("signinconfirmnotbot")
    }

    /**
     * Restrictions where a real login would be required (the app never
     * logs in): private, age-restricted, members-only. Never a bot-check.
     */
    fun isRealLoginRestriction(text: String?): Boolean {
        if (text.isNullOrBlank() || isBotCheck(text)) return false
        val lower = text.lowercase()
        return lower.contains("private video") || lower.contains("video is private") ||
            lower.contains("confirm your age") || lower.contains("age-restricted") ||
            lower.contains("age restricted") || lower.contains("inappropriate for some users") ||
            lower.contains("members-only") || lower.contains("join this channel") ||
            lower.contains("login required") || lower.contains("requires authentication")
    }

    // ------------------------------------------------ per-URL in-memory state

    private const val DEFAULT_KEY = ""
    private val lastWorking = ConcurrentHashMap<String, String>()
    private data class Rounds(val count: Int, val lastAtMs: Long)
    private val rounds = ConcurrentHashMap<String, Rounds>()

    /** Clock (tests replace it). */
    @Volatile
    internal var now: () -> Long = { System.currentTimeMillis() }

    private fun key(url: String) = url.trim()

    /** The client that worked (analysis) — the download starts with it. Clears the round counter. */
    fun remember(url: String, clients: String?) {
        lastWorking[key(url)] = clients ?: DEFAULT_KEY
        rounds.remove(key(url))
    }

    /** Fully bot-checked analyses of [url] in the current window. */
    fun roundsFor(url: String): Int {
        val r = rounds[key(url)] ?: return 0
        if (now() - r.lastAtMs > ROUND_WINDOW_MS) {
            rounds.remove(key(url))
            return 0
        }
        return r.count
    }

    /** Records one more fully bot-checked analysis of [url]; returns the new count. */
    fun recordBotCheckRound(url: String): Int {
        val count = roundsFor(url) + 1
        rounds[key(url)] = Rounds(count, now())
        return count
    }

    fun isExhausted(url: String): Boolean = roundsFor(url) >= MAX_ROUNDS

    /**
     * Attempt order for [url]:
     * - a client that already worked for it goes first;
     * - otherwise [CLIENT_ATTEMPTS] ROTATED by the number of previous
     *   bot-checked rounds, so a retry never starts with the same request.
     * Every client still appears exactly once (bounded, no loop).
     */
    fun attemptsFor(url: String): List<String?> {
        val cached = lastWorking[key(url)]
        if (cached != null) {
            val first: String? = cached.takeIf { it != DEFAULT_KEY }
            return listOf(first) + CLIENT_ATTEMPTS.filter { it != first }
        }
        val shift = roundsFor(url) % CLIENT_ATTEMPTS.size
        return CLIENT_ATTEMPTS.drop(shift) + CLIENT_ATTEMPTS.take(shift)
    }

    /**
     * Failure for a bot-checked YouTube URL. Retry is offered until
     * [MAX_ROUNDS]; then the exhausted message, without retry.
     */
    fun failure(url: String, platform: Platform = Platform.YOUTUBE): ExtractionResult.Failure {
        val exhausted = isExhausted(url)
        return ExtractionResult.Failure(
            if (exhausted) BOT_CHECK_EXHAUSTED_MESSAGE else BOT_CHECK_MESSAGE,
            platform = platform,
            canRetry = !exhausted,
            canFallback = true
        )
    }

    /** Tests only. */
    internal fun clearMemory() {
        lastWorking.clear()
        rounds.clear()
    }
}
