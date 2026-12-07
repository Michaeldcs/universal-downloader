package com.universaldownloader.core.download

import com.universaldownloader.core.extractors.GenericExtractorFallback
import com.universaldownloader.core.extractors.YouTubeBotCheck
import com.universaldownloader.core.extractors.YtDlpEngine
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import android.util.Log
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
 * v1.0.8 — direção do estudo do Seal (relatório v2): este é o caminho
 * PRIMÁRIO de download. aria2c VOLTOU a ser o padrão (`--downloader
 * libaria2c.so --concurrent-fragments 8`), com fallback automático para
 * o downloader nativo do yt-dlp se a tentativa com aria2c falhar; a
 * qualidade vem do sorter `-S res:<H>,…` e o `-f` só aparece com IDs
 * explícitos. O watchdog conta também o crescimento dos arquivos como
 * progresso (o aria2c pode passar um tempo sem linhas "[download] XX%").
 * As notas abaixo (v1.0.5/v1.0.3) são histórico.
 *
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
    private val mergeTimeoutMs: Long = maxOf(DEFAULT_MERGE_TIMEOUT_MS, stallTimeoutMs),
    /** v1.0.8: aria2c disponível (o init dele pode falhar sem derrubar o motor). */
    private val aria2cAvailable: () -> Boolean = { YtDlpEngine.aria2cReady },
    /** v1.0.9: pausa entre clientes do YouTube após um bot-check. */
    private val botCheckRetryDelayMs: Long = YouTubeBotCheck.RETRY_DELAY_MS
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
        formatIds: String? = null,
        onBytes: suspend (bytes: Long) -> Unit = {},
        onProgress: suspend (percent: Int) -> Unit
    ): File = withPlayerClients(pageUrl, outputDir, VIDEO_PREFIX) { clients ->
        withDownloaderFallback(outputDir, VIDEO_PREFIX) { useAria2c ->
            val request = buildVideoRequest(
                pageUrl, outputFileTemplate(outputDir, VIDEO_PREFIX), height, formatIds, useAria2c, clients
            )
            executeDownload(request, outputDir, VIDEO_PREFIX, onBytes, onProgress)
        }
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
        onBytes: suspend (bytes: Long) -> Unit = {},
        onProgress: suspend (percent: Int) -> Unit
    ): File = withPlayerClients(pageUrl, outputDir, AUDIO_PREFIX) { clients ->
        withDownloaderFallback(outputDir, AUDIO_PREFIX) { useAria2c ->
            val request = buildAudioRequest(
                pageUrl, outputFileTemplate(outputDir, AUDIO_PREFIX), bitrateKbps, useAria2c, clients
            )
            executeDownload(request, outputDir, AUDIO_PREFIX, onBytes, onProgress)
        }
    }

    /**
     * YouTube player-client attempts ([YouTubeBotCheck.attemptsFor]): the
     * client that worked in the analysis first; otherwise v1.0.10's order —
     * yt-dlp's DEFAULT clients (no `--extractor-args`, like Seal), then only
     * PO-token-free clients (`tv` → `visionos` →
     * `tv_downgraded`). v1.0.9 forced `android,web` first, which both need a PO
     * token and were the ones YouTube bot-checked. Only a bot-check
     * ([BotCheckException]) moves to the next client; any other error is
     * thrown at once. Outside YouTube: one attempt, no `--extractor-args`.
     * Each client is tried once (bounded). Never cookies/session/login.
     */
    private suspend fun withPlayerClients(
        pageUrl: String,
        outputDir: File,
        prefix: String,
        attempt: suspend (clients: String?) -> File
    ): File {
        if (!YouTubeBotCheck.isYouTubeUrl(pageUrl)) return attempt(null)
        var last: BotCheckException? = null
        for ((index, clients) in YouTubeBotCheck.attemptsFor(pageUrl).withIndex()) {
            if (index > 0) {
                cleanPartials(outputDir, prefix)
                delay(botCheckRetryDelayMs)
            }
            try {
                val file = attempt(clients)
                YouTubeBotCheck.remember(pageUrl, clients)
                return file
            } catch (e: BotCheckException) {
                runCatching { Log.w(TAG, "Bot-check do YouTube com o cliente ${clients ?: "padrão"}; tentando o próximo.") }
                last = e
            }
        }
        throw last ?: BotCheckException(YouTubeBotCheck.BOT_CHECK_MESSAGE)
    }

    /**
     * v1.0.8 — aria2c como PADRÃO (como o Seal: `--downloader libaria2c.so
     * --concurrent-fragments 8`). Se a tentativa com aria2c falhar (aria2c
     * ausente/quebrado no aparelho, servidor que recusa multi-conexão…), os
     * parciais são apagados e o MESMO pedido roda com o downloader nativo
     * do yt-dlp — uma vez. Cancelamento (pausa) nunca é tratado como falha.
     */
    private suspend fun withDownloaderFallback(
        outputDir: File,
        prefix: String,
        attempt: suspend (useAria2c: Boolean) -> File
    ): File {
        if (!aria2cAvailable()) return attempt(false)
        return try {
            attempt(true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: StallException) {
            // Travamento é rede/servidor, não o aria2c: não repete a espera.
            throw e
        } catch (e: BotCheckException) {
            // Bot-check é do cliente do YouTube, não do aria2c: troca de
            // cliente em vez de repetir com o downloader nativo.
            throw e
        } catch (t: Throwable) {
            coroutineContext.ensureActive()
            if (engine.state.value !is YtDlpEngine.State.Ready) throw t
            runCatching { Log.w(TAG, "yt-dlp + aria2c falhou; tentando o downloader nativo do yt-dlp.", t) }
            cleanPartials(outputDir, prefix)
            attempt(false)
        }
    }

    /**
     * Executa a requisição com progresso, watchdog de stall e cancelamento.
     * Devolve o arquivo produzido no diretório (ou lança).
     */
    private suspend fun executeDownload(
        request: YoutubeDLRequest,
        outputDir: File,
        prefix: String,
        onBytes: suspend (bytes: Long) -> Unit,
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
            // v1.0.8: o crescimento dos arquivos no diretório de saída
            // também conta como progresso — com o aria2c o yt-dlp pode
            // passar um tempo sem imprimir "[download] XX%", mas os bytes
            // continuam chegando. Os bytes também vão para a tela.
            var lastDirBytes = -1L
            val watchdog = launch {
                while (isActive) {
                    delay(WATCHDOG_CHECK_INTERVAL_MS)
                    val dirBytes = producedBytes(outputDir, prefix)
                    if (dirBytes > lastDirBytes) {
                        if (lastDirBytes >= 0) lastProgressAtNanos.set(System.nanoTime())
                        lastDirBytes = dirBytes
                        if (dirBytes > 0) launch { runCatching { onBytes(dirBytes) } }
                    }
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
                engine.withEngine {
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
                if (YouTubeBotCheck.isBotCheck(e.message) || YouTubeBotCheck.isBotCheck(e.cause?.message)) {
                    throw BotCheckException(YouTubeBotCheck.BOT_CHECK_MESSAGE)
                }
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

    /** Download travado (watchdog) — não dispara o fallback para o nativo. */
    class StallException(message: String) : IOException(message)

    /** v1.0.9: bot-check do YouTube — transitório; troca o cliente do player. */
    class BotCheckException(message: String) : IOException(message)

    private fun stallError(): IOException = StallException(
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

        private const val TAG = "YtDlpDownloader"

        /**
         * Sorter `-S` de VÍDEO (v1.0.8, mecanismo do Seal — relatório v2,
         * §3.1) com a altura escolhida pelo usuário:
         * `res:<H>,proto,vcodec:h264,ext,acodec:aac`.
         * - `res:<H>` primeiro: a maior resolução ATÉ H (720/1080/1440/2160).
         *   Vem antes do codec de propósito: no YouTube o H.264 só vai até
         *   1080p — com o codec antes (ordem do Seal) um pedido de 4K
         *   cairia para 1080p H.264. Assim 2160p sai em VP9/AV1 quando é o
         *   que a fonte tem.
         * - `proto`: na mesma altura, HTTPS progressivo antes de HLS (X).
         * - `vcodec:h264,ext,acodec:aac`: na mesma altura, MP4 H.264/AAC,
         *   que toca em qualquer aparelho.
         * Sem altura: teto 2160 ([QualityPolicy.MAX_HEIGHT]).
         */
        fun videoSorter(height: Int?): String {
            val h = (height?.takeIf { it > 0 } ?: com.universaldownloader.core.model.QualityPolicy.MAX_HEIGHT)
                .coerceAtMost(com.universaldownloader.core.model.QualityPolicy.MAX_HEIGHT)
            return "res:$h,proto,vcodec:h264,ext,acodec:aac"
        }

        /**
         * Requisição de VÍDEO (v1.0.8, receita do Seal — relatório v2, §2.2):
         * - Qualidade pelo sorter `-S` ([videoSorter]).
         * - `-f` SÓ com IDs explícitos ([formatIds], ex.: "137+140"), quando
         *   o usuário escolheu a qualidade na tela; o `/bv*+ba/b` depois dos
         *   IDs é a rede de segurança se o ID sumiu (o sorter decide). No
         *   caminho rápido: NENHUM `-f` (o yt-dlp usa `bv*+ba/b` + sorter).
         * - aria2c como padrão ([useAria2c]): `--downloader libaria2c.so
         *   --concurrent-fragments 8` (a biblioteca acrescenta
         *   `--external-downloader-args aria2c:--summary-interval=1`).
         *   Sem aria2c: nativo com fragmentos paralelos e blocos de 10 MB.
         * - HLS/DASH: quem baixa os fragmentos e mescla é o yt-dlp (com o
         *   FFmpeg dele) — o app nunca toca no .m3u8 nesta rota.
         * - `--merge-output-format mp4` + `--remux-video mp4`: saída MP4.
         */
        fun buildVideoRequest(
            pageUrl: String,
            outputTemplate: String,
            height: Int?,
            formatIds: String? = null,
            useAria2c: Boolean = true,
            playerClients: String? = null,
            /**
             * v1.0.10 (amendment): the analysis of this URL only worked with
             * yt-dlp's GENERIC extractor ([GenericExtractorFallback]), so the
             * download uses it too (same extractor → same format IDs).
             */
            forceGeneric: Boolean = GenericExtractorFallback.isForced(pageUrl)
        ): YoutubeDLRequest {
            return YoutubeDLRequest(pageUrl).apply {
                if (forceGeneric) addOption(GenericExtractorFallback.FORCE_GENERIC_OPTION)
                addPlayerClients(playerClients)
                formatIds?.trim()?.takeIf { it.isNotEmpty() }?.let { ids ->
                    addOption("-f", "$ids/bv*+ba/b")
                }
                addOption("-S", videoSorter(height))
                addOption("--merge-output-format", "mp4")
                addOption("--remux-video", "mp4")
                addDownloaderOptions(useAria2c)
                addOption("-R", 5)
                addOption("--fragment-retries", 10)
                addOption("--newline")
                addOption("--no-mtime")
                addOption("--restrict-filenames")
                addOption("--no-playlist")
                addOption("-o", outputTemplate)
            }
        }

        /**
         * Requisição de ÁUDIO: extrai o áudio e converte para MP3 no
         * bitrate pedido (128/192/320). O yt-dlp nunca entrega acima do
         * bitrate real da fonte. Mesmo downloader do vídeo (aria2c padrão).
         */
        fun buildAudioRequest(
            pageUrl: String,
            outputTemplate: String,
            bitrateKbps: Int,
            useAria2c: Boolean = true,
            playerClients: String? = null,
            /**
             * v1.0.10 (amendment): the analysis of this URL only worked with
             * yt-dlp's GENERIC extractor ([GenericExtractorFallback]), so the
             * download uses it too (same extractor → same format IDs).
             */
            forceGeneric: Boolean = GenericExtractorFallback.isForced(pageUrl)
        ): YoutubeDLRequest {
            return YoutubeDLRequest(pageUrl).apply {
                if (forceGeneric) addOption(GenericExtractorFallback.FORCE_GENERIC_OPTION)
                addPlayerClients(playerClients)
                addOption("-x")
                addOption("--audio-format", "mp3")
                addOption("--audio-quality", "${bitrateKbps}K")
                addDownloaderOptions(useAria2c)
                addOption("-R", 5)
                addOption("--newline")
                addOption("--no-mtime")
                addOption("--restrict-filenames")
                addOption("--no-playlist")
                addOption("-o", outputTemplate)
            }
        }

        /** v1.0.9: `--extractor-args youtube:player_client=<clientes>` (sem cookies). */
        private fun YoutubeDLRequest.addPlayerClients(playerClients: String?) {
            playerClients?.takeIf { it.isNotBlank() }?.let {
                addOption("--extractor-args", YouTubeBotCheck.extractorArgs(it))
            }
        }

        private fun YoutubeDLRequest.addDownloaderOptions(useAria2c: Boolean) {
            if (useAria2c) {
                addOption("--downloader", "libaria2c.so")
                addOption("--concurrent-fragments", 8)
            } else {
                addOption("--concurrent-fragments", 4)
                addOption("--http-chunk-size", "10M")
            }
        }

        /**
         * O arquivo de [width]×[height] atende o pedido [requested] (rótulo
         * "<N>p")? Aceita quando qualquer uma vale:
         * - lado MENOR ≥ 85% do pedido (rótulo pelo lado menor: 1920×1080
         *   = 1080p; ultrawide 1920×804 = 804p no yt-dlp);
         * - lado MAIOR entre 90% e 110% do pedido (rótulo pelo lado maior,
         *   vídeo vertical: 720×1280 = "1280p" no yt-dlp/X);
         * - lado MAIOR ≥ 4/3 do pedido (ultrawide rotulado "1080p" pela
         *   NewPipe).
         * Recusa entrega abaixo do pedido (640×360 para 720p, 1280×720
         * para 1080p, 360×640 para 1280p).
         */
        fun qualityAcceptable(width: Int, height: Int, requested: Int): Boolean {
            if (requested <= 0 || width <= 0 || height <= 0) return true
            val short = minOf(width, height)
            val long = maxOf(width, height)
            val shortOk = short * 100 >= requested * 85
            val longLabelOk = long * 100 >= requested * 90 && long * 100 <= requested * 110
            val ultrawideOk = long * 3 >= requested * 4
            return shortOk || longLabelOk || ultrawideOk
        }

        /** Bytes já gravados no diretório pelos arquivos com [prefix] (inclui .part). */
        fun producedBytes(outputDir: File, prefix: String): Long =
            outputDir.listFiles()
                ?.filter { it.isFile && it.name.startsWith(prefix) }
                ?.sumOf { it.length() } ?: 0L

        /** Apaga os parciais de uma tentativa (antes de tentar com outro downloader). */
        fun cleanPartials(outputDir: File, prefix: String) {
            outputDir.listFiles()
                ?.filter { it.isFile && it.name.startsWith(prefix) }
                ?.forEach { runCatching { it.delete() } }
        }

        /**
         * Localiza o arquivo produzido pelo yt-dlp no diretório: o de
         * maior tamanho com o prefixo dado (o yt-dlp pode gerar também
         * `.part` ou arquivos temporários do merge — o final é o maior
         * sem sufixo `.part`).
         */
        fun findProducedFile(outputDir: File, prefix: String): File? {
            val files = outputDir.listFiles()
                ?.filter {
                    it.isFile && it.name.startsWith(prefix) &&
                        !it.name.endsWith(".part") && !it.name.endsWith(".aria2") &&
                        !it.name.endsWith(".ytdl") && !it.name.contains(".part-Frag")
                }
                .orEmpty()
            return files.maxByOrNull { it.length() }?.takeIf { it.length() > 0 }
        }
    }
}
