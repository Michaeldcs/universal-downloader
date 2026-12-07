package com.universaldownloader.core.extractors

import android.content.Context
import android.content.ContextWrapper
import com.universaldownloader.core.download.YtDlpDownloader
import com.universaldownloader.core.model.ExtractionResult
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * v1.0.9 → v1.0.10 — YouTube bot-check, ANONYMOUS ONLY:
 * - never mapped to "requires login";
 * - yt-dlp's default clients first (no --extractor-args), then only
 *   PO-token-free clients; android/web are never forced;
 * - a retry never repeats the identical request; bounded, no loop.
 */
class YouTubeBotCheckTest {

    private val botCheckRaw =
        "ERROR: [youtube] nmhYX5IeJDk: Sign in to confirm you’re not a bot. " +
            "Use --cookies-from-browser or --cookies for the authentication."

    @Before
    fun reset() {
        YouTubeBotCheck.clearMemory()
        YouTubeBotCheck.now = { System.currentTimeMillis() }
    }

    @After
    fun clear() = YouTubeBotCheck.clearMemory()

    @Test
    fun detectsBotCheckWithStraightAndCurlyApostrophe() {
        assertTrue(YouTubeBotCheck.isBotCheck(botCheckRaw))
        assertTrue(YouTubeBotCheck.isBotCheck("Sign in to confirm you're not a bot"))
        assertTrue("Classe da NewPipe", YouTubeBotCheck.isBotCheck("SignInConfirmNotBotException"))
        assertFalse(YouTubeBotCheck.isBotCheck("ERROR: Private video"))
    }

    @Test
    fun botCheckIsNeverALoginRestriction() {
        assertFalse(YouTubeBotCheck.isRealLoginRestriction(botCheckRaw))
        assertTrue(YouTubeBotCheck.isRealLoginRestriction("ERROR: [youtube] x: Private video. Sign in if you've been granted access"))
        assertTrue(YouTubeBotCheck.isRealLoginRestriction("ERROR: [youtube] x: Sign in to confirm your age"))
        assertTrue(YouTubeBotCheck.isRealLoginRestriction("Join this channel to get access to members-only content"))
    }

    @Test
    fun clientOrderStartsWithYtDlpDefaultAndNeverForcesPoTokenClients() {
        assertEquals(listOf(null, "tv", "visionos", "tv_downgraded"), YouTubeBotCheck.CLIENT_ATTEMPTS)
        val forced = YouTubeBotCheck.CLIENT_ATTEMPTS.filterNotNull().flatMap { it.split(",") }
        assertTrue(
            "Nenhum cliente que exige PO token (android/web/ios/mweb…) pode ser forçado: $forced",
            forced.none { it in YouTubeBotCheck.PO_TOKEN_CLIENTS }
        )
        assertEquals("youtube:player_client=tv", YouTubeBotCheck.extractorArgs("tv"))
    }

    @Test
    fun rotationAndMemory() {
        val url = "https://youtu.be/nmhYX5IeJDk"
        assertEquals(YouTubeBotCheck.CLIENT_ATTEMPTS, YouTubeBotCheck.attemptsFor(url))
        YouTubeBotCheck.recordBotCheckRound(url)
        assertEquals(listOf("tv", "visionos", "tv_downgraded", null), YouTubeBotCheck.attemptsFor(url))
        YouTubeBotCheck.remember(url, "visionos")
        assertEquals("Cliente que funcionou vai primeiro", "visionos", YouTubeBotCheck.attemptsFor(url).first())
        assertEquals("Sucesso zera as rodadas", 0, YouTubeBotCheck.roundsFor(url))
    }

    @Test
    fun roundsExpireAfterWindow() {
        var clock = 1_000_000L
        YouTubeBotCheck.now = { clock }
        val url = "https://youtu.be/nmhYX5IeJDk"
        repeat(YouTubeBotCheck.MAX_ROUNDS) { YouTubeBotCheck.recordBotCheckRound(url) }
        assertTrue(YouTubeBotCheck.isExhausted(url))
        clock += YouTubeBotCheck.ROUND_WINDOW_MS + 1
        assertFalse("Depois da janela dá para tentar de novo", YouTubeBotCheck.isExhausted(url))
    }

    // ------------------------------------------------- análise (SocialExtractor)

    private class FakeContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    /** Mesmo truque do YtDlpDisabledFallbackTest (testes JVM compilam com -no-jdk). */
    private fun fakeContext(): Context {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(unsafe, FakeContext::class.java) as Context
    }

    private fun readyEngine(): YtDlpEngine = runBlocking {
        val engine = YtDlpEngine.createForTest(
            initBlock = {},
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            lastUpdateAttemptMs = { System.currentTimeMillis() } // sem update automático
        )
        assertTrue(engine.awaitReady(10_000) is YtDlpEngine.State.Ready)
        engine
    }

    private fun clientsOf(command: List<String>): String? {
        val index = command.indexOf("--extractor-args")
        return if (index >= 0) command[index + 1] else null
    }

    private fun extractor(engine: YtDlpEngine, block: (YoutubeDLRequest) -> com.yausername.youtubedl_android.mapper.VideoInfo) =
        SocialExtractor(fakeContext(), OkHttpClient(), engine, infoBlock = block, botCheckRetryDelayMs = 0L)

    @Test
    fun analysisUsesDefaultClientFirstThenNextClientOnBotCheck() = runBlocking {
        val seen = mutableListOf<String?>()
        val ex = extractor(readyEngine()) { request ->
            seen += clientsOf(request.buildCommand())
            if (seen.size == 1) throw YoutubeDLException(botCheckRaw)
            // 2º cliente passa do bot-check e cai num erro comum: o laço para.
            throw YoutubeDLException("ERROR: [youtube] abc: Unsupported URL")
        }
        val result = ex.extract("https://www.youtube.com/watch?v=abc")
        assertEquals(listOf(null, "youtube:player_client=tv"), seen)
        val failure = result as ExtractionResult.Failure
        assertFalse("Não é bot-check: ${failure.message}", failure.message == YouTubeBotCheck.BOT_CHECK_MESSAGE)
    }

    @Test
    fun publicVideoBlockedByBotCheckIsTransientNotLogin() = runBlocking {
        val seen = mutableListOf<String?>()
        val ex = extractor(readyEngine()) { request ->
            seen += clientsOf(request.buildCommand())
            throw YoutubeDLException(botCheckRaw)
        }
        val failure = ex.extract("https://youtu.be/nmhYX5IeJDk") as ExtractionResult.Failure
        assertFalse("Bot-check NUNCA é needsLogin", failure.needsLogin)
        assertTrue("1ª rodada: ainda oferece Tentar novamente", failure.canRetry)
        assertTrue("Fallback (NewPipe) ainda pode tentar", failure.canFallback)
        assertEquals(YouTubeBotCheck.BOT_CHECK_MESSAGE, failure.message)
        assertFalse(failure.message.contains("exige login"))
        assertEquals("Cada cliente uma vez, sem repetir", 4, seen.size)
        assertEquals(seen.size, seen.toSet().size)
    }

    /** (v) Tentar novamente MUDA a requisição e para depois de MAX_ROUNDS. */
    @Test
    fun retryChangesClientAndStopsAfterMaxRounds() = runBlocking {
        val firstOfEachRound = mutableListOf<String?>()
        val roundRequests = mutableListOf<MutableList<List<String>>>()
        val ex = extractor(readyEngine()) { request ->
            val command = request.buildCommand()
            if (roundRequests.isEmpty() || roundRequests.last().size == YouTubeBotCheck.CLIENT_ATTEMPTS.size) {
                roundRequests += mutableListOf<List<String>>()
                firstOfEachRound += clientsOf(command)
            }
            roundRequests.last() += command
            throw YoutubeDLException(botCheckRaw)
        }
        val url = "https://youtu.be/nmhYX5IeJDk"
        val results = (1..YouTubeBotCheck.MAX_ROUNDS).map { ex.extract(url) as ExtractionResult.Failure }
        assertEquals(YouTubeBotCheck.MAX_ROUNDS, roundRequests.size)
        assertNotEquals("A 2ª tentativa começa com OUTRO cliente", firstOfEachRound[0], firstOfEachRound[1])
        assertNotEquals("A 3ª também", firstOfEachRound[1], firstOfEachRound[2])
        assertNotEquals(
            "Tentar novamente nunca repete a requisição idêntica",
            roundRequests[0].first(), roundRequests[1].first()
        )
        assertTrue(results.dropLast(1).all { it.canRetry })
        val last = results.last()
        assertFalse("Depois de ${YouTubeBotCheck.MAX_ROUNDS} rodadas, sem loop: não oferece mais retry", last.canRetry)
        assertEquals(YouTubeBotCheck.BOT_CHECK_EXHAUSTED_MESSAGE, last.message)
        assertFalse(last.needsLogin)
    }

    @Test
    fun privateVideoStillNeedsLoginMessage() = runBlocking {
        val ex = extractor(readyEngine()) {
            throw YoutubeDLException("ERROR: [youtube] abc: Private video. Sign in if you've been granted access to this video")
        }
        val failure = ex.extract("https://www.youtube.com/watch?v=abc") as ExtractionResult.Failure
        assertTrue(failure.needsLogin)
        assertTrue(failure.message.contains("só baixa vídeos públicos"))
    }

    @Test
    fun nonYouTubeUrlHasNoExtractorArgs() = runBlocking {
        val seen = mutableListOf<String?>()
        val ex = extractor(readyEngine()) { request ->
            seen += clientsOf(request.buildCommand())
            throw YoutubeDLException("ERROR: Unsupported URL")
        }
        ex.extract("https://www.tiktok.com/@u/video/1")
        assertEquals(null, seen.first())
    }

    // ------------------------------------------------- download (YtDlpDownloader)

    @Test
    fun downloadSwitchesClientOnBotCheckWithoutNativeRetry() = runBlocking {
        val dir = createTempDir("ytdlp-botcheck-")
        try {
            val commands = mutableListOf<List<String>>()
            val downloader = YtDlpDownloader(
                engine = readyEngine(),
                executeBlock = { request, _, callback ->
                    val command = request.buildCommand()
                    commands += command
                    if (commands.size <= 2) throw YoutubeDLException(botCheckRaw)
                    File(dir, "ytdlp_video.mp4").writeText("ok")
                    callback(100f, 0L, "[download] 100%")
                },
                aria2cAvailable = { true },
                botCheckRetryDelayMs = 0L
            )
            val file = downloader.downloadVideo("https://youtu.be/nmhYX5IeJDk", dir, 1080) {}
            assertEquals("ok", file.readText())
            assertEquals(
                "Bot-check troca o cliente (padrão → tv → visionos), sem repetir com o nativo",
                listOf(null, "youtube:player_client=tv", "youtube:player_client=visionos"),
                commands.map { clientsOf(it) }
            )
            assertTrue("Todas as tentativas com aria2c", commands.all { it.contains("libaria2c.so") })
            assertEquals("O cliente que funcionou vai primeiro na próxima", "visionos",
                YouTubeBotCheck.attemptsFor("https://youtu.be/nmhYX5IeJDk").first())
        } finally {
            dir.deleteRecursively()
        }
    }
}
