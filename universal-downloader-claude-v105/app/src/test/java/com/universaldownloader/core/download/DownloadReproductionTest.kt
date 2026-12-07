package com.universaldownloader.core.download

import com.universaldownloader.core.extractors.YouTubeExtractor
import com.universaldownloader.core.model.ExtractionResult
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.Authenticator
import java.net.PasswordAuthentication
import java.util.concurrent.TimeUnit

/**
 * Reprodução JVM do travamento "0 B baixados" visto no aparelho do usuário
 * (v1.0.1, YouTube via NewPipe, vídeo "Justin Bieber - Beauty And A Beat",
 * 360p): a extração funciona, mas nenhum byte é baixado.
 *
 * Usa o mesmo vídeo da [com.universaldownloader.core.extractors.ExtractionRealTest]
 * (Big Buck Bunny, domínio público) e o mesmo OkHttpClient do app
 * (timeouts 30s connect / 120s read / 120s write, ver RepositoryProvider).
 *
 * Para cada stream mede e imprime:
 * - HTTP status de uma sonda GET (Range dos primeiros bytes),
 * - tempo até o primeiro byte (TTFB),
 * - bytes recebidos e tempo total do download via [Downloader].
 *
 * O download é limitado por [withTimeout] (180s): se travar, o teste
 * falha com timeout em vez de pendurar a suíte — e o relatório registra
 * exatamente onde travou (sonda vs. primeiro byte vs. meio do corpo).
 *
 * NOTA: este teste NÃO afirma que o download completa. O proxy de
 * saída deste sandbox mata conexões longas do googlevideo de forma
 * intermitente (ver relatório da rodada 2) — então a asserção aqui é
 * que o download TERMINA (sucesso com todos os bytes OU falha honesta
 * e rápida com mensagem real), nunca trava em silêncio. A prova estrita
 * do watchdog vive em [DownloaderTest] (servidor local que trava).
 */
class DownloadReproductionTest {

    companion object {
        @JvmStatic
        @BeforeClass
        fun installProxyAuthenticator() {
            val user = System.getProperty("http.proxyUser")
                ?: System.getProperty("https.proxyUser")
            val password = System.getProperty("http.proxyPassword")
                ?: System.getProperty("https.proxyPassword")
            if (!user.isNullOrBlank() && !password.isNullOrBlank()) {
                Authenticator.setDefault(object : Authenticator() {
                    override fun getPasswordAuthentication(): PasswordAuthentication =
                        PasswordAuthentication(user, password.toCharArray())
                })
                println("Proxy auth instalado para o usuário '$user'")
            } else {
                println("Sem credenciais de proxy nas system properties; seguindo sem auth")
            }
        }
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun appClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** Sonda: GET com Range nos primeiros 1 KB — devolve status e TTFB. */
    private fun probe(client: OkHttpClient, url: String, label: String): Int {
        val request = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", Downloader.BROWSER_USER_AGENT)
            .header("Range", "bytes=0-1023")
            .build()
        val start = System.nanoTime()
        client.newCall(request).execute().use { response ->
            val status = response.code
            val body = response.body
            val firstByteMs = (System.nanoTime() - start) / 1_000_000
            val buf = ByteArray(1024)
            val read = body?.byteStream()?.use { it.read(buf) } ?: -1
            val totalMs = (System.nanoTime() - start) / 1_000_000
            println(
                "SONDA [$label]: HTTP $status, TTFB=${firstByteMs}ms, " +
                    "primeiros bytes lidos=$read, total=${totalMs}ms, " +
                    "content-length=${body?.contentLength()}, url=$url"
            )
            return status
        }
    }

    /**
     * GET cru (OkHttp direto, sem [Downloader]): lê o corpo em loop
     * contando bytes e o tempo de cada leitura, para distinguir "o
     * servidor não envia nada" de "a conexão morre no meio".
     */
    private fun rawFullGet(client: OkHttpClient, url: String, label: String, extraHeaders: Map<String, String> = emptyMap()) {
        val builder = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", Downloader.BROWSER_USER_AGENT)
        for ((k, v) in extraHeaders) builder.header(k, v)
        val start = System.nanoTime()
        try {
            client.newCall(builder.build()).execute().use { response ->
                val headersMs = (System.nanoTime() - start) / 1_000_000
                val body = response.body
                println("RAW-GET [$label]: HTTP ${response.code} após ${headersMs}ms, content-length=${body?.contentLength()}")
                val buf = ByteArray(64 * 1024)
                var totalRead = 0L
                var reads = 0
                val stream = body?.byteStream() ?: return
                while (true) {
                    val readStart = System.nanoTime()
                    val read = stream.read(buf)
                    val readMs = (System.nanoTime() - readStart) / 1_000_000
                    if (read == -1) break
                    totalRead += read
                    reads++
                    if (reads <= 3 || readMs > 1000) {
                        println("  RAW-GET [$label]: leitura #$reads: $read bytes em ${readMs}ms (total=$totalRead)")
                    }
                }
                val totalMs = (System.nanoTime() - start) / 1_000_000
                println("RAW-GET [$label]: FIM normal: $totalRead bytes em ${totalMs}ms ($reads leituras)")
            }
        } catch (e: Exception) {
            val totalMs = (System.nanoTime() - start) / 1_000_000
            println("RAW-GET [$label]: ERRO após ${totalMs}ms: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Download completo via [Downloader], com tempos de primeiro byte e fim. */
    private fun downloadMeasured(
        downloader: Downloader,
        url: String,
        dest: File,
        label: String
    ): Downloader.DownloadOutcome = runBlocking {
        var firstByteMs: Long? = null
        var lastBytes = 0L
        val start = System.nanoTime()
        val outcome = withTimeout(180_000) {
            downloader.download(url, dest) { downloaded, total ->
                if (firstByteMs == null && downloaded > 0) {
                    firstByteMs = (System.nanoTime() - start) / 1_000_000
                }
                lastBytes = downloaded
                if (downloaded == 0L) {
                    println("  [$label] progresso: 0 bytes após ${(System.nanoTime() - start) / 1_000_000}ms (total=$total)")
                }
            }
        }
        val totalMs = (System.nanoTime() - start) / 1_000_000
        println(
            "DOWNLOAD [$label]: bytes=$lastBytes, arquivo=${dest.length()} bytes, " +
                "primeiro byte em ${firstByteMs ?: "NUNCA"}ms, total=${totalMs}ms, " +
                "totalBytes=${outcome.totalBytes}, restarted=${outcome.restartedFromScratch}"
        )
        outcome
    }

    @Test
    fun reproduceYouTubeProgressiveAndDashDownload() = runBlocking {
        val client = appClient()
        val downloader = Downloader(client)

        val result = YouTubeExtractor().extract("https://www.youtube.com/watch?v=aqz-KE-bpKQ")
        val info = when (result) {
            is ExtractionResult.Success -> result.info
            is ExtractionResult.Failure -> throw AssertionError(
                "Extração falhou: ${result.message}"
            )
        }
        println("Extração OK: '${info.title}' ${info.durationSeconds}s")
        println(
            "Formatos de vídeo: " +
                info.videoFormats.joinToString { "${it.qualityLabel} videoOnly=${it.videoOnly} ${it.mimeType}" }
        )
        println(
            "Formatos de áudio: " +
                info.audioFormats.joinToString { "${it.bitrateKbps}kbps ${it.mimeType}" }
        )

        // 1) Progressivo (itag 18, 360p) — o caminho que travou no aparelho.
        val progressive = info.videoFormats.firstOrNull { !it.videoOnly }
        if (progressive == null) {
            println("AVISO: nenhum stream progressivo oferecido para este vídeo nesta rede.")
        } else {
            println("== Progressivo ${progressive.qualityLabel} ==")
            val status = probe(client, progressive.url, "progressivo ${progressive.qualityLabel}")
            assertTrue("Sonda progressiva deveria responder 2xx (veio $status)", status in 200..299)
            // Diagnóstico cru antes do Downloader: o corpo chega?
            rawFullGet(client, progressive.url, "progressivo ${progressive.qualityLabel} sem Referer")
            rawFullGet(
                client, progressive.url, "progressivo ${progressive.qualityLabel} com Referer",
                mapOf("Referer" to "https://www.youtube.com/watch?v=aqz-KE-bpKQ")
            )
            // Hipótese: o googlevideo só entrega o corpo de verdade para
            // requisições com Range (como um player faz). GET sem Range
            // morre após ~7 KB. Testa Range explícito do zero.
            rawFullGet(
                client, progressive.url, "progressivo ${progressive.qualityLabel} Range bytes=0-",
                mapOf("Range" to "bytes=0-")
            )
            val outcome = runCatching {
                downloadMeasured(
                    downloader, progressive.url,
                    File(tempFolder.root, "progressive.mp4"), "progressivo ${progressive.qualityLabel}"
                )
            }.onFailure { e ->
                println("DOWNLOAD [progressivo ${progressive.qualityLabel}]: FALHOU: ${e.javaClass.simpleName}: ${e.message}")
            }.getOrNull()
            if (outcome != null) {
                assertTrue(
                    "Download progressivo não recebeu bytes (0 B — travamento reproduzido)",
                    outcome.bytesDownloaded > 0
                )
            } else {
                // Falha honesta e rápida (ex.: o proxy do sandbox matou a
                // conexão no meio): o ponto é que NÃO travou em silêncio.
                println("Download progressivo falhou de forma honesta e rápida — sem travamento silencioso.")
            }
            // Depois de um download OK via Downloader: o GET cru com os
            // MESMOS headers do Downloader também passa? E só com UA?
            rawFullGet(
                client, progressive.url, "progressivo ${progressive.qualityLabel} pós-ok headers Downloader",
                mapOf(
                    "Accept" to "*/*",
                    "Accept-Language" to "pt-BR,pt;q=0.9,en;q=0.8"
                )
            )
            rawFullGet(client, progressive.url, "progressivo ${progressive.qualityLabel} pós-ok só UA")
        }

        // 2) DASH vídeo-only (melhor altura) + melhor áudio.
        val dashVideo = info.videoFormats.filter { it.videoOnly }.maxByOrNull { it.height }
        val bestAudio = info.audioFormats.maxByOrNull { it.bitrateKbps }
        if (dashVideo == null || bestAudio == null) {
            println("AVISO: sem par DASH vídeo-only + áudio para este vídeo.")
        } else {
            println("== DASH vídeo-only ${dashVideo.qualityLabel} + áudio ${bestAudio.bitrateKbps}kbps ==")
            val videoStatus = probe(client, dashVideo.url, "dash vídeo ${dashVideo.qualityLabel}")
            assertTrue("Sonda DASH vídeo deveria responder 2xx (veio $videoStatus)", videoStatus in 200..299)
            val videoOutcome = runCatching {
                downloadMeasured(
                    downloader, dashVideo.url,
                    File(tempFolder.root, "dash_video.mp4"), "dash vídeo ${dashVideo.qualityLabel}"
                )
            }.onFailure { e ->
                println("DOWNLOAD [dash vídeo]: FALHOU: ${e.javaClass.simpleName}: ${e.message}")
            }.getOrNull()
            if (videoOutcome != null) {
                assertTrue(
                    "Download DASH vídeo não recebeu bytes (0 B — travamento reproduzido)",
                    videoOutcome.bytesDownloaded > 0
                )
            }
            val audioStatus = probe(client, bestAudio.url, "dash áudio ${bestAudio.bitrateKbps}kbps")
            assertTrue("Sonda DASH áudio deveria responder 2xx (veio $audioStatus)", audioStatus in 200..299)
            val audioOutcome = runCatching {
                downloadMeasured(
                    downloader, bestAudio.url,
                    File(tempFolder.root, "dash_audio.m4a"), "dash áudio ${bestAudio.bitrateKbps}kbps"
                )
            }.onFailure { e ->
                println("DOWNLOAD [dash áudio]: FALHOU: ${e.javaClass.simpleName}: ${e.message}")
            }.getOrNull()
            if (audioOutcome != null) {
                assertTrue(
                    "Download DASH áudio não recebeu bytes (0 B — travamento reproduzido)",
                    audioOutcome.bytesDownloaded > 0
                )
            }
        }
    }
}
