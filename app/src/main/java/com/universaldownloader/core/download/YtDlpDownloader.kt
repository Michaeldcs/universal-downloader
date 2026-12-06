package com.universaldownloader.core.download

import com.universaldownloader.core.extractors.YtDlpEngine
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * v1.0.5 — MUDANÇAS: (1) não usa mais o aria2c (o progresso dele não
 * chegava ao app: barra parada em 0 e watchdog matando o download); usa o
 * downloader nativo do yt-dlp com fragmentos paralelos e blocos de 10 MB;
 * (2) seletor de formato que exige no mínimo min(pedida, 720p) antes de
 * aceitar qualquer coisa menor; (3) watchdog com carência inicial e limite
 * próprio para a fase de merge. O texto abaixo descreve a versão v1.0.3 e
 * fica como histórico (as menções ao aria2c não valem mais).
 *
 * Download pela rota do yt-dlp + aria2c — a receita do Seal 1.13.1
 * (`relatorio-seal-universal-downloader.md`), reimplementada aqui com
 * código próprio (nada copiado do Seal; a mecânica observada foi: o
 * yt-dlp resolve os formatos da página e baixa com o aria2c externo,
 * multi-conexão, com merge pelo FFmpeg embutido).
 *
 * POR QUE esta rota existe: o download direto por OkHttp usa as URLs de
 * stream extraídas, que podem expirar ou ser negadas a clientes que não
 * são o player (o caso do YouTube 360p itag 18, que ficava parado em
 * "0 B" na v1.0.1 — o stream progressivo morria após ~7 KB). O yt-dlp
 * re-resolve os formatos na hora do download e baixa com o aria2c
 * (`--downloader libaria2c.so`, 8 fragmentos concorrentes), que retoma
 * e re-tenta os fragmentos sozinho; o FFmpeg embutido mescla
 * vídeo+áudio quando são streams separados (DASH). É a rota PREFERIDA
 * quando o motor yt-dlp está Ready; qualquer falha aqui cai para o
 * caminho OkHttp do [Downloader] (o worker decide — ver DownloadWorker).
 *
 * Detalhes da receita (biblioteca youtubedl-android 0.15.0, confirmada
 * no código-fonte dela, tag 0.15.0):
 * - `YoutubeDL.execute()` já injeta `--ffmpeg-location <libffmpeg.so>`
 *   e `--no-cache-dir` sozinho; o PATH do processo inclui o
 *   nativeLibraryDir do app — por isso `--downloader libaria2c.so`
 *   funciona: o binário `libaria2c.so` está nesse diretório.
 * - `--external-downloader-args "aria2c:--summary-interval=1"` faz o
 *   aria2c imprimir o progresso a cada 1s; o `StreamProcessExtractor`
 *   da biblioteca entende TANTO as linhas `[download] XX%` (downloader
 *   nativo) quanto as linhas `[#xxxxxx (XX%)]` do aria2c — o callback
 *   de progresso funciona nos dois casos.
 * - O `execute()` é BLOQUEANTE e roda no Dispatchers.IO; o cancelamento
 *   (pausa) destrói o processo via `destroyProcessById` — a biblioteca
 *   lança então `YoutubeDL.CanceledException`, convertida aqui em
 *   [CancellationException] do Kotlin (pausa, não falha).
 * - WATCHDOG DE STALL (mesma ideia do [Downloader]): se nenhum
 *   progresso chegar em [stallTimeoutMs], o processo é destruído e o
 *   erro é claro em PT-BR — nunca fica parado em "0 B" para sempre.
 *
 * Saída: o yt-dlp escreve em `<outputDir>/<prefix>.%(ext)s` (a extensão
 * real depende do formato); [findProducedFile] localiza o arquivo
 * produzido. Vídeo sai sempre em MP4 (`--merge-output-format mp4` +
 * `--remux-video mp4`); áudio sai sempre em MP3
 * (`-x --audio-format mp3`).
 *
 * @param engine o motor yt-dlp (só executa quando está Ready).
 * @param executeBlock executa a requisição de verdade (por padrão
 *   `YoutubeDL.execute`). Injetável para testes JVM.
 * @param destroyBlock destrói o processo pelo id (por padrão
 *   `YoutubeDL.destroyProcessById`). Injetável para testes.
 * @param stallTimeoutMs ms sem nenhum progresso antes de abortar como
 *   travado (padrão 30s, igual ao watchdog do [Downloader]).
 */
class YtDlpDownloader(
    private val engine: YtDlpEngine,
    private val executeBlock: (YoutubeDLRequest, String, (Float, Long, String) -> Unit) -> Unit =
        { request, processId, callback -> YoutubeDL.execute(request, processId, callback) },
    private val destroyBlock: (String) -> Boolean =
        { processId -> YoutubeDL.destroyProcessById(processId) },
    private val stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
    private val initialGraceMs: Long = maxOf(DEFAULT_INITIAL_GRACE_MS, stallTimeoutMs),
    private val mergeTimeoutMs: Long = maxOf(DEFAULT_MERGE_TIMEOUT_MS, stallTimeoutMs)
) {

    /**
     * Baixa o VÍDEO da página [pageUrl] (o yt-dlp escolhe o melhor
     * formato até [height] e mescla com o melhor áudio) e devolve o
     * arquivo MP4 final em [outputDir].
     *
     * @param height altura máxima pedida (ex.: 720) ou null (melhor
     *   disponível). Nunca acima da fonte — o seletor limita por altura.
     * @param onProgress progresso 0..100 do yt-dlp.
     */
    suspend fun downloadVideo(
        pageUrl: String,
        outputDir: File,
        height: Int?,
        onProgress: suspend (percent: Int) -> Unit
    ): File {
        val request = buildVideoRequest(pageUrl, outputFileTemplate(outputDir, VIDEO_PREFIX), height)
        return executeDownload(request, outputDir, VIDEO_PREFIX, onProgress)
    }

    /**
     * Baixa o ÁUDIO da página [pageUrl] como MP3 no bitrate pedido e
     * devolve o arquivo final em [outputDir].
     *
     * @param bitrateKbps bitrate MP3 pedido (128/192/320). O yt-dlp
     *   nunca entrega acima do bitrate real da fonte.
     */
    suspend fun downloadAudio(
        pageUrl: String,
        outputDir: File,
        bitrateKbps: Int,
        onProgress: suspend (percent: Int) -> Unit
    ): File {
        val request = buildAudioRequest(pageUrl, outputFileTemplate(outputDir, AUDIO_PREFIX), bitrateKbps)
        return executeDownload(request, outputDir, AUDIO_PREFIX, onProgress)
    }

    /**
     * Executa a requisição com progresso, watchdog de stall e cancelamento.
     * Devolve o arquivo produzido no diretório (ou lança).
     */
    private suspend fun executeDownload(
        request: YoutubeDLRequest,
        outputDir: File,
        prefix: String,
        onProgress: suspend (percent: Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        if (engine.state.value !is YtDlpEngine.State.Ready) {
            throw IllegalStateException("yt-dlp não está pronto para baixar.")
        }
        outputDir.mkdirs()
        val processId = "ytdlp-${UUID.randomUUID()}"
        val lastProgressAtNanos = AtomicLong(System.nanoTime())
        val stalled = AtomicBoolean(false)
        val lastPercent = AtomicLong(-1L)

        coroutineContext.job.invokeOnCompletion { cause ->
            if (cause is CancellationException) runCatching { destroyBlock(processId) }
        }

        coroutineScope {
            // v1.0.5 — o watchdog matava downloads SAUDÁVEIS:
            // (a) antes do 1º progresso o yt-dlp ainda está abrindo o Python
            //     e resolvendo a página (YouTube com desafio JS pode passar
            //     de 30s) — agora a carência inicial é [initialGraceMs];
            // (b) depois de 100% o FFmpeg está MESCLANDO e não imprime
            //     progresso — com 30s de limite, um 1080p/4K grande era
            //     morto no meio do merge. Agora, a partir de 99%, o limite
            //     passa a ser [mergeTimeoutMs].
            val watchdog = launch {
                while (isActive) {
                    delay(WATCHDOG_CHECK_INTERVAL_MS)
                    val percent = lastPercent.get()
                    val limitMs = when {
                        percent < 0L -> initialGraceMs
                        percent >= 99L -> mergeTimeoutMs
                        else -> stallTimeoutMs
                    }
                    if (System.nanoTime() - lastProgressAtNanos.get() > limitMs * 1_000_000L) {
                        stalled.set(true)
                        runCatching { destroyBlock(processId) }
                        break
                    }
                }
            }
            try {
                executeBlock(request, processId) { progress, _, _ ->
                    lastProgressAtNanos.set(System.nanoTime())
                    if (progress >= 0f) {
                        val percent = progress.toInt().coerceIn(0, 100)
                        if (percent.toLong() != lastPercent.getAndSet(percent.toLong())) {
                            // Reporte é suspend: não pode rodar dentro do
                            // callback síncrono da biblioteca — o progresso
                            // é lido pelo loop do watchdog? Não: o callback
                            // roda na thread do StreamProcessExtractor. Para
                            // reportar sem bloquear, lançamos uma coroutine
                            // filha (o escopo vive até o execute terminar).
                            launch { runCatching { onProgress(percent) } }
                        }
                    }
                }
            } catch (e: YoutubeDL.CanceledException) {
                // O processo foi destruído — ou pelo watchdog (stall) ou
                // pelo cancelamento do usuário (pausa). O flag distingue.
                coroutineContext.ensureActive()
                if (stalled.get()) throw stallError()
                throw IllegalStateException("Download cancelado pelo yt-dlp.", e)
            } catch (e: YoutubeDLException) {
                coroutineContext.ensureActive()
                if (stalled.get()) throw stallError()
                throw IOException("yt-dlp falhou: ${e.message ?: e.javaClass.simpleName}", e)
            } finally {
                watchdog.cancel()
            }
        }

        if (stalled.get()) throw stallError()
        onProgress(100)
        findProducedFile(outputDir, prefix)
            ?: throw IOException("yt-dlp terminou mas não produziu nenhum arquivo.")
    }

    private fun stallError(): IOException = IOException(
        "Download travado: o yt-dlp não enviou nenhum progresso em ${stallTimeoutMs / 1000}s. " +
            "Verifique a sua conexão e tente novamente."
    )

    companion object {
        /** ms sem progresso antes de abortar como travado (igual ao Downloader). */
        const val DEFAULT_STALL_TIMEOUT_MS = 60_000L

        /** Carência antes do 1º progresso (Python + extração da página). */
        const val DEFAULT_INITIAL_GRACE_MS = 120_000L

        /** Limite sem saída depois de 99% (merge/conversão do FFmpeg). */
        const val DEFAULT_MERGE_TIMEOUT_MS = 15 * 60_000L

        private const val WATCHDOG_CHECK_INTERVAL_MS = 1_000L
        private const val VIDEO_PREFIX = "ytdlp_video"
        private const val AUDIO_PREFIX = "ytdlp_audio"

        /** Template de saída: o yt-dlp substitui %(ext)s pela extensão real. */
        fun outputFileTemplate(outputDir: File, prefix: String): String =
            File(outputDir, "$prefix.%(ext)s").absolutePath

        /**
         * Requisição de VÍDEO (receita do Seal, adaptada):
         * - `-f "bv[height<=H]+ba/b[height<=H]"`: melhor vídeo até H +
         *   melhor áudio; se não houver streams separados, o melhor
         *   combinado até H. Sem H, o melhor disponível.
         * - `--merge-output-format mp4` + `--remux-video mp4`: saída
         *   sempre MP4.
         * - `--downloader libaria2c.so` + `--concurrent-fragments 8`:
         *   download multi-conexão com retomada de fragmentos.
         * - `--external-downloader-args "aria2c:--summary-interval=1"`:
         *   progresso do aria2c a cada 1s (a biblioteca entende).
         * - `-4`: IPv4 (o Seal força; evita falhas de IPv6 em redes
         *   móveis). `--newline`: progresso linha a linha.
         * - `--no-mtime`, `--restrict-filenames`: arquivos previsíveis.
         * - `--socket-timeout 30`, `--no-playlist`: robustez.
         */
        fun buildVideoRequest(pageUrl: String, outputTemplate: String, height: Int?): YoutubeDLRequest {
            return YoutubeDLRequest(pageUrl).apply {
                addOption("-f", videoFormatSelector(height))
                // Entre formatos válidos, prefere a maior resolução e, na
                // mesma resolução, H.264/AAC (MP4 que toca em qualquer lugar).
                addOption("-S", "res,vcodec:h264,acodec:m4a")
                addOption("--merge-output-format", "mp4")
                addOption("--remux-video", "mp4")
                // v1.0.5: downloader NATIVO do yt-dlp (sem aria2c). Com o
                // aria2c o progresso não chegava ao app (as linhas dele
                // não seguem o formato "[download] XX%"), a barra ficava
                // em 0 e o watchdog matava o download. O nativo baixa os
                // fragmentos em paralelo e em blocos de 10 MB (o YouTube
                // estrangula pedidos grandes sem Range).
                addOption("--concurrent-fragments", 4)
                addOption("--http-chunk-size", "10M")
                addOption("-R", 5)
                addOption("--fragment-retries", 10)
                addOption("-4")
                addOption("--newline")
                addOption("--no-mtime")
                addOption("--restrict-filenames")
                addOption("--socket-timeout", 30)
                addOption("--no-playlist")
                addOption("-o", outputTemplate)
            }
        }

        /**
         * Seletor de formato: o melhor vídeo ATÉ a altura pedida, mas nunca
         * abaixo de min(pedida, 720) se existir — `bv*[height<=H][height>=L]`
         * + melhor áudio; depois o combinado na mesma faixa; e, por último
         * (fonte que realmente não tem 720p), o melhor até H. O worker
         * ainda confere o arquivo final com o FFprobe.
         */
        fun videoFormatSelector(height: Int?): String {
            if (height == null || height <= 0) return "bv*+ba/b"
            val low = minOf(height, 720)
            return "bv*[height<=$height][height>=$low]+ba/" +
                "b[height<=$height][height>=$low]/" +
                "bv*[height<=$height]+ba/b[height<=$height]"
        }

        /**
         * Requisição de ÁUDIO (receita do Seal, adaptada): extrai o áudio
         * e converte para MP3 no bitrate pedido. O yt-dlp nunca entrega
         * acima do bitrate real da fonte.
         */
        fun buildAudioRequest(pageUrl: String, outputTemplate: String, bitrateKbps: Int): YoutubeDLRequest {
            return YoutubeDLRequest(pageUrl).apply {
                addOption("-x")
                addOption("--audio-format", "mp3")
                addOption("--audio-quality", "${bitrateKbps}K")
                addOption("--concurrent-fragments", 4)
                addOption("--http-chunk-size", "10M")
                addOption("-R", 5)
                addOption("-4")
                addOption("--newline")
                addOption("--no-mtime")
                addOption("--restrict-filenames")
                addOption("--socket-timeout", 30)
                addOption("--no-playlist")
                addOption("-o", outputTemplate)
            }
        }

        /**
         * Localiza o arquivo produzido pelo yt-dlp no diretório: o de
         * maior tamanho com o prefixo dado (o yt-dlp pode gerar também
         * `.part` ou arquivos temporários do merge — o final é o maior
         * sem sufixo `.part`).
         */
        fun findProducedFile(outputDir: File, prefix: String): File? {
            val files = outputDir.listFiles()
                ?.filter { it.isFile && it.name.startsWith(prefix) && !it.name.endsWith(".part") }
                .orEmpty()
            return files.maxByOrNull { it.length() }?.takeIf { it.length() > 0 }
        }
    }
}
