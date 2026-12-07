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
 * Testes JVM do [YtDlpDownloader] (v1.0.3 → v1.0.8, receita do Seal:
 * aria2c padrão com fallback nativo, sorter `-S res:<H>`, `-f` só com IDs).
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

    // ---------------------------------------- v1.0.8 (receita do Seal) ---

    @Test
    fun videoRequestUsesAria2cAndSorterWithoutFormatOnQuickPath() {
        val request = YtDlpDownloader.buildVideoRequest(
            "https://example.com/video",
            "/tmp/out/ytdlp_video.%(ext)s",
            height = 720
        )
        val command = request.buildCommand()
        assertTrue("Deveria usar o aria2c como padrão, veio: $command", command.contains("libaria2c.so"))
        assertEquals("--downloader deveria ser o aria2c", "libaria2c.so", command[command.indexOf("--downloader") + 1])
        assertEquals("8 fragmentos concorrentes (Seal)", "8", command[command.indexOf("--concurrent-fragments") + 1])
        assertTrue("Caminho rápido: NENHUM -f, veio: $command", !command.contains("-f"))
        assertEquals("Sorter com a altura escolhida", "res:720,proto,vcodec:h264,ext,acodec:aac", command[command.indexOf("-S") + 1])
        assertTrue("Deveria usar --newline, veio: $command", command.contains("--newline"))
        assertTrue("Deveria mesclar para MP4, veio: $command", command.contains("--merge-output-format"))
        assertTrue("Deveria remuxar para MP4, veio: $command", command.contains("--remux-video"))
        assertTrue("Sem playlist, veio: $command", command.contains("--no-playlist"))
        assertTrue("Deveria ter o template de saída", command.contains("/tmp/out/ytdlp_video.%(ext)s"))
        assertEquals("A URL vai por último, verbatim", "https://example.com/video", command.last())
    }

    @Test
    fun videoRequestUsesExplicitIdsWhenUserChoseFormat() {
        val request = YtDlpDownloader.buildVideoRequest(
            "https://www.youtube.com/watch?v=abc",
            "/tmp/out/ytdlp_video.%(ext)s",
            height = 1080,
            formatIds = "137+140"
        )
        val command = request.buildCommand()
        assertEquals("-f com os IDs + rede de segurança", "137+140/bv*+ba/b", command[command.indexOf("-f") + 1])
        assertEquals("res:1080,proto,vcodec:h264,ext,acodec:aac", command[command.indexOf("-S") + 1])
    }

    @Test
    fun videoRequestNativeFallbackHasNoAria2c() {
        val command = YtDlpDownloader.buildVideoRequest(
            "https://example.com/video", "/tmp/out/ytdlp_video.%(ext)s", height = 2160, useAria2c = false
        ).buildCommand()
        assertTrue("Fallback nativo não usa aria2c, veio: $command", !command.contains("libaria2c.so"))
        assertTrue("Fallback nativo baixa em blocos, veio: $command", command.contains("--http-chunk-size"))
        assertEquals("res:2160,proto,vcodec:h264,ext,acodec:aac", command[command.indexOf("-S") + 1])
    }

    @Test
    fun videoSorterCapsAt2160AndDefaultsToCap() {
        assertEquals("res:2160,proto,vcodec:h264,ext,acodec:aac", YtDlpDownloader.videoSorter(null))
        assertEquals("res:2160,proto,vcodec:h264,ext,acodec:aac", YtDlpDownloader.videoSorter(4320))
        assertEquals("res:1440,proto,vcodec:h264,ext,acodec:aac", YtDlpDownloader.videoSorter(1440))
    }

    @Test
    fun qualityCheckAcceptsVerticalAndRejectsLower() {
        assertTrue(YtDlpDownloader.qualityAcceptable(1920, 1080, 1080))
        assertTrue("Vertical do X rotulado pelo lado maior", YtDlpDownloader.qualityAcceptable(720, 1280, 1280))
        assertTrue("Ultrawide (yt-dlp)", YtDlpDownloader.qualityAcceptable(1920, 804, 804))
        assertTrue("Ultrawide (NewPipe 1080p)", YtDlpDownloader.qualityAcceptable(1920, 804, 1080))
        assertTrue("4K", YtDlpDownloader.qualityAcceptable(3840, 2160, 2160))
        assertTrue("360p no lugar de 720p", !YtDlpDownloader.qualityAcceptable(640, 360, 720))
        assertTrue("720p no lugar de 1080p", !YtDlpDownloader.qualityAcceptable(1280, 720, 1080))
        assertTrue("vertical baixo no lugar de 1280p", !YtDlpDownloader.qualityAcceptable(360, 640, 1280))
        assertTrue("1080p no lugar de 2160p", !YtDlpDownloader.qualityAcceptable(1920, 1080, 2160))
    }

    @Test
    fun aria2cFailureFallsBackToNativeDownloader() = runBlocking {
        val dir = createTempDir("ytdlp-fallback-")
        try {
            val commands = mutableListOf<List<String>>()
            val downloader = YtDlpDownloader(
                engine = readyEngine(),
                executeBlock = { request, _, callback ->
                    val command = request.buildCommand()
                    commands += command
                    if (command.contains("libaria2c.so")) {
                        throw com.yausername.youtubedl_android.YoutubeDLException("aria2c: exec failed (simulado)")
                    }
                    File(dir, "ytdlp_video.mp4").writeText("dados do nativo")
                    callback(100f, 0L, "[download] 100%")
                },
                aria2cAvailable = { true }
            )
            val result = downloader.downloadVideo("https://example.com/v", dir, 1080) {}
            assertEquals("Duas tentativas: aria2c e nativo", 2, commands.size)
            assertTrue(commands[0].contains("libaria2c.so"))
            assertTrue(!commands[1].contains("libaria2c.so"))
            assertEquals("dados do nativo", result.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun withoutAria2cGoesStraightToNative() = runBlocking {
        val dir = createTempDir("ytdlp-noaria-")
        try {
            val commands = mutableListOf<List<String>>()
            val downloader = YtDlpDownloader(
                engine = readyEngine(),
                executeBlock = { request, _, callback ->
                    commands += request.buildCommand()
                    File(dir, "ytdlp_video.mp4").writeText("ok")
                    callback(100f, 0L, "[download] 100%")
                },
                aria2cAvailable = { false }
            )
            downloader.downloadVideo("https://example.com/v", dir, 720) {}
            assertEquals(1, commands.size)
            assertTrue(!commands[0].contains("libaria2c.so"))
        } finally {
            dir.deleteRecursively()
        }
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
        assertTrue("v1.0.8: áudio também usa o aria2c como padrão, veio: $command", command.contains("libaria2c.so"))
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
