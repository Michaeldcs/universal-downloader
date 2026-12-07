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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.0.9 — bot-check do YouTube ("Sign in to confirm you're not a bot"):
 * NUNCA vira "exige login"; o yt-dlp troca o cliente do player
 * (android,web → android → web → padrão) na análise e no download.
 */
class YouTubeBotCheckTest {

    private val botCheckRaw =
        "ERROR: [youtube] dQw4w9WgXcQ: Sign in to confirm you’re not a bot. " +
            "Use --cookies-from-browser or --cookies for the authentication."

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
    fun clientOrderAndMemory() {
        assertEquals(listOf("android,web", "android", "web", null), YouTubeBotCheck.CLIENT_ATTEMPTS)
        assertEquals("youtube:player_client=android,web", YouTubeBotCheck.extractorArgs("android,web"))
        val url = "https://www.youtube.com/watch?v=abc"
        YouTubeBotCheck.remember(url, "web")
        assertEquals(listOf("web", "android,web", "android", null), YouTubeBotCheck.attemptsFor(url))
        assertTrue(YouTubeBotCheck.isYouTubeUrl("https://youtu.be/abc"))
        assertFalse(YouTubeBotCheck.isYouTubeUrl("https://x.com/a/status/1"))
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

    private fun clientsOf(request: YoutubeDLRequest): String? {
        val command = request.buildCommand()
        val index = command.indexOf("--extractor-args")
        return if (index >= 0) command[index + 1] else null
    }

    @Test
    fun analysisTriesAndroidFirstThenNextClientOnBotCheck() = runBlocking {
        val seen = mutableListOf<String?>()
        val extractor = SocialExtractor(fakeContext(), OkHttpClient(), readyEngine()) { request ->
            seen += clientsOf(request)
            if (seen.size == 1) throw YoutubeDLException(botCheckRaw)
            // 2º cliente passa do bot-check e cai num erro comum: o laço para.
            throw YoutubeDLException("ERROR: [youtube] abc: Unsupported URL")
        }
        val result = extractor.extract("https://www.youtube.com/watch?v=abc")
        assertEquals(
            listOf("youtube:player_client=android,web", "youtube:player_client=android"),
            seen
        )
        val failure = result as ExtractionResult.Failure
        assertFalse("Não é bot-check: ${failure.message}", failure.message == YouTubeBotCheck.BOT_CHECK_MESSAGE)
    }

    @Test
    fun publicVideoBlockedByBotCheckIsTransientNotLogin() = runBlocking {
        val seen = mutableListOf<String?>()
        val extractor = SocialExtractor(fakeContext(), OkHttpClient(), readyEngine()) { request ->
            seen += clientsOf(request)
            throw YoutubeDLException(botCheckRaw)
        }
        val result = extractor.extract("https://www.youtube.com/watch?v=abc")
        val failure = result as ExtractionResult.Failure
        assertFalse("Bot-check NUNCA é needsLogin", failure.needsLogin)
        assertTrue("Bot-check é transitório", failure.canRetry)
        assertTrue("Fallback (NewPipe) ainda pode tentar", failure.canFallback)
        assertEquals(YouTubeBotCheck.BOT_CHECK_MESSAGE, failure.message)
        assertFalse(failure.message.contains("exige login"))
        assertTrue("Tentou os 4 clientes (o último é o padrão, sem extractor-args)", seen.take(4) == listOf(
            "youtube:player_client=android,web", "youtube:player_client=android",
            "youtube:player_client=web", null
        ))
    }

    @Test
    fun privateVideoStillNeedsLogin() = runBlocking {
        val extractor = SocialExtractor(fakeContext(), OkHttpClient(), readyEngine()) {
            throw YoutubeDLException("ERROR: [youtube] abc: Private video. Sign in if you've been granted access to this video")
        }
        val failure = extractor.extract("https://www.youtube.com/watch?v=abc") as ExtractionResult.Failure
        assertTrue(failure.needsLogin)
    }

    @Test
    fun nonYouTubeUrlHasNoExtractorArgs() = runBlocking {
        val seen = mutableListOf<String?>()
        val extractor = SocialExtractor(fakeContext(), OkHttpClient(), readyEngine()) { request ->
            seen += clientsOf(request)
            throw YoutubeDLException("ERROR: Unsupported URL")
        }
        extractor.extract("https://www.tiktok.com/@u/video/1")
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
            val file = downloader.downloadVideo("https://www.youtube.com/watch?v=abc", dir, 1080) {}
            assertEquals("ok", file.readText())
            val clients = commands.map { it.getOrNull(it.indexOf("--extractor-args") + 1) }
            assertEquals(
                "Bot-check troca o cliente (não repete com o downloader nativo)",
                listOf("youtube:player_client=android,web", "youtube:player_client=android", "youtube:player_client=web"),
                clients
            )
            assertTrue("Todas as tentativas com aria2c", commands.all { it.contains("libaria2c.so") })
            assertEquals("O cliente que funcionou vai primeiro na próxima", "web",
                YouTubeBotCheck.attemptsFor("https://www.youtube.com/watch?v=abc").first())
        } finally {
            dir.deleteRecursively()
        }
    }
}
