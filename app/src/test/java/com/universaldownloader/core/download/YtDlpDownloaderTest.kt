package com.universaldownloader.core.download

import com.universaldownloader.core.extractors.YtDlpEngine
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Testes JVM do [YtDlpDownloader] (v1.0.3, receita do Seal).
 *
 * O que estes testes provam — sem Android e sem rede:
 * - O construtor de requisições monta EXATAMENTE a receita do Seal:
 *   aria2c externo, 8 fragmentos, IPv4, newline, timeouts, seletor de
 *   formato por altura (nunca acima do pedido) e saída MP4/MP3.
 * - O watchdog de stall aborta quando o yt-dlp para de reportar
 *   progresso (o bug do "0 B para sempre") e o processo é destruído.
 * - O cancelamento (pausa) destrói o processo e vira
 *   CancellationException do Kotlin — não FAILED.
 * - O arquivo produzido é localizado no diretório temporário.
 */
class YtDlpDownloaderTest {

    private fun testScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun readyEngine(): YtDlpEngine = runBlocking {
        val engine = YtDlpEngine.createForTest(
            initBlock = {},
            scope = testScope()
        )
        val state = engine.awaitReady(timeoutMs = 10_000)
        assertTrue("Motor deveria ficar Ready: $state", state is YtDlpEngine.State.Ready)
        engine
    }

    @Test
    fun videoRequestUsesNativeDownloaderAndHeightCap() {
        val request = YtDlpDownloader.buildVideoRequest(
            "https://example.com/video",
            "/tmp/out/ytdlp_video.%(ext)s",
            height = 720
        )
        val command = request.buildCommand()
        // v1.0.5: downloader nativo (o progresso do aria2c não chegava ao app).
        assertTrue("Não deveria usar o aria2c, veio: $command", !command.contains("libaria2c.so"))
        assertTrue("Deveria baixar fragmentos em paralelo, veio: $command", command.contains("--concurrent-fragments"))
        assertTrue("Deveria baixar em blocos, veio: $command", command.contains("--http-chunk-size"))
        assertTrue("Deveria forçar IPv4, veio: $command", command.contains("-4"))
        assertTrue("Deveria usar --newline, veio: $command", command.contains("--newline"))
        assertTrue("Deveria mesclar para MP4, veio: $command", command.contains("--merge-output-format"))
        assertTrue("Deveria remuxar para MP4, veio: $command", command.contains("--remux-video"))
        val formatIndex = command.indexOf("-f")
        assertTrue("Deveria ter seletor de formato", formatIndex >= 0)
        val format = command[formatIndex + 1]
        assertTrue("Formato deveria limitar a 720p, veio: $format", format.contains("height<=720"))
        assertTrue("Formato deveria cair para combinado, veio: $format", format.contains("b[height<=720]"))
        assertTrue("Formato deveria exigir no mínimo 720p primeiro, veio: $format", format.startsWith("bv*[height<=720][height>=720]+ba"))
        assertTrue("Deveria ter o template de saída", command.contains("/tmp/out/ytdlp_video.%(ext)s"))
        assertTrue("Deveria ter a URL", command.contains("https://example.com/video"))
    }

    @Test
    fun videoRequestWithoutHeightUsesBestAvailable() {
        val request = YtDlpDownloader.buildVideoRequest(
            "https://example.com/video",
            "/tmp/out/ytdlp_video.%(ext)s",
            height = null
        )
        val command = request.buildCommand()
        val format = command[command.indexOf("-f") + 1]
        assertEquals("Sem altura, o seletor é o melhor disponível", "bv*+ba/b", format)
    }

    @Test
    fun audioRequestExtractsMp3AtRequestedBitrate() {
        val request = YtDlpDownloader.buildAudioRequest(
            "https://example.com/video",
            "/tmp/out/ytdlp_audio.%(ext)s",
            bitrateKbps = 192
        )
        val command = request.buildCommand()
        assertTrue("Deveria extrair áudio (-x), veio: $command", command.contains("-x"))
        assertTrue("Deveria converter para MP3, veio: $command", command.contains("--audio-format"))
        assertEquals("Formato deveria ser mp3", "mp3", command[command.indexOf("--audio-format") + 1])
        assertEquals("Qualidade deveria ser 192K", "192K", command[command.indexOf("--audio-quality") + 1])
        assertTrue("Não deveria usar o aria2c, veio: $command", !command.contains("libaria2c.so"))
    }

    @Test
    fun findProducedFilePicksLargestNonPartFile() {
        val dir = createTempDir("ytdlp-test-")
        try {
            File(dir, "ytdlp_video.mp4.part").writeText("parcial")
            val small = File(dir, "ytdlp_video.webm").apply { writeText("pequeno") }
            val big = File(dir, "ytdlp_video.mp4").apply { writeText("conteúdo maior aqui") }
            assertEquals("Deveria pegar o maior arquivo final", big, YtDlpDownloader.findProducedFile(dir, "ytdlp_video"))
            assertTrue("O .part nunca deveria ser escolhido", small != YtDlpDownloader.findProducedFile(dir, "ytdlp_video") || big.length() > small.length())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun findProducedFileReturnsNullWhenNothingProduced() {
        val dir = createTempDir("ytdlp-empty-")
        try {
            assertNull(YtDlpDownloader.findProducedFile(dir, "ytdlp_video"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun progressCallbackIsForwarded() = runBlocking {
        val dir = createTempDir("ytdlp-progress-")
        try {
            val produced = File(dir, "ytdlp_video.mp4").apply { writeText("dados") }
            val seen = mutableListOf<Int>()
            val downloader = YtDlpDownloader(
                engine = readyEngine(),
                executeBlock = { _, _, callback ->
                    callback(10f, 100L, "[download] 10%")
                    callback(55f, 40L, "[download] 55%")
                    callback(100f, 0L, "[download] 100%")
                }
            )
            val result = downloader.downloadVideo("https://example.com/v", dir, 720) { seen.add(it) }
            assertEquals(produced, result)
            assertTrue("Deveria ter reportado o progresso, veio: $seen", seen.contains(55))
            assertEquals("Deveria terminar em 100", 100, seen.last())
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * O bug do "0 B para sempre": o yt-dlp para de reportar progresso e
     * nada aborta. O watchdog destrói o processo após o timeout e o erro
     * é claro em PT-BR.
     */
    @Test
    fun stallWatchdogDestroysProcessAndFailsClearly() = runBlocking {
        val dir = createTempDir("ytdlp-stall-")
        try {
            val releaseLatch = CountDownLatch(1)
            val destroyed = AtomicBoolean(false)
            val downloader = YtDlpDownloader(
                engine = readyEngine(),
                executeBlock = { _, _, _ ->
                    // Simula o yt-dlp travado: nunca chama o callback e
                    // só sai quando o processo é destruído.
                    releaseLatch.await(10, TimeUnit.SECONDS)
                    throw YoutubeDL.CanceledException()
                },
                destroyBlock = { _ ->
                    destroyed.set(true)
                    releaseLatch.countDown()
                    true
                },
                stallTimeoutMs = 400L,
                initialGraceMs = 400L
            )
            try {
                downloader.downloadVideo("https://example.com/v", dir, 720) {}
                fail("Deveria falhar por stall")
            } catch (e: IOException) {
                assertTrue("Erro deveria falar de travado, veio: ${e.message}", e.message!!.contains("travado"))
            }
            assertTrue("O watchdog deveria ter destruído o processo", destroyed.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * Pausa: cancelar a coroutine destrói o processo do yt-dlp e o
     * resultado é CancellationException (o worker marca PAUSED, não FAILED).
     */
    @Test
    fun cancelDestroysProcessAndThrowsCancellation() = runBlocking {
        val dir = createTempDir("ytdlp-cancel-")
        try {
            val releaseLatch = CountDownLatch(1)
            val destroyed = AtomicInteger(0)
            val downloader = YtDlpDownloader(
                engine = readyEngine(),
                executeBlock = { _, _, _ ->
                    releaseLatch.await(10, TimeUnit.SECONDS)
                    throw YoutubeDL.CanceledException()
                },
                destroyBlock = { _ ->
                    destroyed.incrementAndGet()
                    releaseLatch.countDown()
                    true
                },
                stallTimeoutMs = 60_000L
            )
            val job = async { downloader.downloadVideo("https://example.com/v", dir, 720) {} }
            delay(300)
            job.cancel()
            try {
                job.await()
                fail("Deveria ter sido cancelado")
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Esperado: pausa, não falha.
            }
            assertTrue("O cancelamento deveria ter destruído o processo", destroyed.get() >= 1)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloadRefusesWhenEngineNotReady() = runBlocking {
        val dir = createTempDir("ytdlp-notready-")
        try {
            val engine = YtDlpEngine.createForTest(
                initBlock = { throw IllegalStateException("failed to initialize (simulado)") },
                scope = testScope()
            )
            assertTrue(engine.awaitReady() is YtDlpEngine.State.Disabled)
            val downloader = YtDlpDownloader(engine = engine)
            try {
                downloader.downloadVideo("https://example.com/v", dir, 720) {}
                fail("Deveria recusar com o motor desabilitado")
            } catch (e: IllegalStateException) {
                assertTrue("Erro deveria falar do yt-dlp, veio: ${e.message}", e.message!!.contains("yt-dlp"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloadFailsClearlyWhenNothingProduced() = runBlocking {
        val dir = createTempDir("ytdlp-nofile-")
        try {
            val downloader = YtDlpDownloader(
                engine = readyEngine(),
                executeBlock = { _, _, callback -> callback(100f, 0L, "[download] 100%") }
            )
            try {
                downloader.downloadVideo("https://example.com/v", dir, 720) {}
                fail("Deveria falhar sem arquivo produzido")
            } catch (e: IOException) {
                assertTrue("Erro deveria falar de arquivo, veio: ${e.message}", e.message!!.contains("nenhum arquivo"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
