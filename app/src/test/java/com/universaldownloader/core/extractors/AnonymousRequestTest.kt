package com.universaldownloader.core.extractors

import android.content.Context
import android.content.ContextWrapper
import com.universaldownloader.core.download.YtDlpDownloader
import com.yausername.youtubedl_android.YoutubeDLException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * v1.0.10 — (iv) the failing Shorts link goes to yt-dlp VERBATIM with the
 * Seal-like anonymous argument set, for analysis and for download.
 */
class AnonymousRequestTest {

    private val shorts = "https://youtu.be/nmhYX5IeJDk"

    /** Options that would mean a session/credential or a non-standard request. */
    private val forbidden = listOf(
        "--cookies", "--cookies-from-browser", "--username", "--password", "--netrc",
        "--add-header", "--user-agent", "--referer", "--no-check-certificate",
        "--impersonate", "--proxy"
    )

    @Before
    fun reset() = YouTubeBotCheck.clearMemory()

    @Test
    fun infoRequestIsExactlyTheSealLikeAnonymousSet() {
        val command = SocialExtractor.buildAnonymousInfoRequest(shorts, null).buildCommand()
        assertEquals(listOf("--no-playlist", "-R", "1", "--socket-timeout", "5", shorts), command)
    }

    @Test
    fun fallbackInfoRequestOnlyAddsThePlayerClient() {
        val command = SocialExtractor.buildAnonymousInfoRequest(shorts, "tv").buildCommand()
        assertEquals(
            listOf("--no-playlist", "-R", "1", "--socket-timeout", "5",
                "--extractor-args", "youtube:player_client=tv", shorts),
            command
        )
        assertTrue(command.none { arg -> forbidden.any { arg == it } })
        assertTrue("Sem player_skip/po_token/visitor_data", command.none { it.contains("player_skip") || it.contains("po_token") || it.contains("visitor_data") })
    }

    private class FakeContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private fun fakeContext(): Context {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, FakeContext::class.java) as Context
    }

    private fun readyEngine(): YtDlpEngine = runBlocking {
        val engine = YtDlpEngine.createForTest(
            initBlock = {},
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            lastUpdateAttemptMs = { System.currentTimeMillis() }
        )
        engine.awaitReady(10_000)
        engine
    }

    @Test
    fun shortsUrlReachesYtDlpVerbatimInAnalysis() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val extractor = SocialExtractor(fakeContext(), OkHttpClient(), readyEngine(), infoBlock = { request ->
            commands += request.buildCommand()
            throw YoutubeDLException("ERROR: [youtube] nmhYX5IeJDk: Unsupported URL (simulado)")
        }, botCheckRetryDelayMs = 0L)
        extractor.extract(shorts)
        assertEquals("1ª requisição = conjunto anônimo do Seal, URL intacta",
            listOf("--no-playlist", "-R", "1", "--socket-timeout", "5", shorts), commands.first())
        assertTrue("A URL nunca é reescrita (youtu.be → watch?v=/shorts)", commands.all { it.last() == shorts })
    }

    @Test
    fun shortsDownloadRequestIsVerbatimSorterAria2cAndAnonymous() = runBlocking {
        val dir = createTempDir("ytdlp-anon-")
        try {
            val commands = mutableListOf<List<String>>()
            val downloader = YtDlpDownloader(
                engine = readyEngine(),
                executeBlock = { request, _, callback ->
                    commands += request.buildCommand()
                    File(dir, "ytdlp_video.mp4").writeText("ok")
                    callback(100f, 0L, "[download] 100%")
                },
                aria2cAvailable = { true },
                botCheckRetryDelayMs = 0L
            )
            downloader.downloadVideo(shorts, dir, 1080) {}
            val command = commands.single()
            assertEquals("URL verbatim por último", shorts, command.last())
            assertEquals("res:1080,proto,vcodec:h264,ext,acodec:aac", command[command.indexOf("-S") + 1])
            assertEquals("libaria2c.so", command[command.indexOf("--downloader") + 1])
            assertTrue("1ª tentativa sem --extractor-args (clientes padrão do yt-dlp)", !command.contains("--extractor-args"))
            assertTrue("Sem -f no caminho rápido", !command.contains("-f"))
            assertTrue("Nada de cookies/sessão/cabeçalhos: $command", command.none { arg -> forbidden.any { arg == it } })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun audioDownloadRequestIsAnonymousToo() {
        val command = YtDlpDownloader.buildAudioRequest(shorts, "/tmp/o.%(ext)s", 320).buildCommand()
        assertEquals(shorts, command.last())
        assertEquals("mp3", command[command.indexOf("--audio-format") + 1])
        assertEquals("320K", command[command.indexOf("--audio-quality") + 1])
        assertTrue(command.none { arg -> forbidden.any { arg == it } })
    }
}
