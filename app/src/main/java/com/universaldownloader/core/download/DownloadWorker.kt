package com.universaldownloader.core.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.universaldownloader.core.RepositoryProvider
import com.universaldownloader.core.model.DownloadStatus
import com.universaldownloader.core.model.DownloadType
import com.universaldownloader.core.model.ExtractionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream

/**
 * Executa um download em segundo plano com notificação de progresso
 * (foreground service do tipo dataSync).
 *
 * Fluxo:
 * 1. Lê o item no Room (as URLs dos streams já foram guardadas na criação).
 * 2. Baixa o(s) stream(s) para arquivos temporários no cache (com retomada
 *    por Range — ver [Downloader]).
 * 3. Se for vídeo-only (DASH), mescla com o melhor áudio via FFmpeg.
 *    Se for áudio, extrai para MP3 no bitrate pedido (limitado ao real).
 *    Se for HLS (.m3u8), o FFmpeg baixa os segmentos direto para MP4.
 * 4. Move o arquivo final para a pasta de saída: por padrão
 *    MediaStore Downloads/UniversalDownloader; se o usuário escolheu uma
 *    pasta via SAF, usa DocumentFile nessa árvore.
 * 5. Atualiza o Room (COMPLETED + URI do arquivo) e limpa os temporários.
 *
 * PAUSE: cancelar o Work cancela a coroutine; o parcial é mantido e o Room
 * fica PAUSED com os bytes já baixados, para a retomada continuar de onde
 * parou. CANCEL/DELETE são feitos pelo repositório (apagam os parciais).
 */
class DownloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        const val KEY_DOWNLOAD_ID = "download_id"
        const val CHANNEL_ID = "universal_downloader_downloads"
        private const val CHANNEL_NAME = "Downloads"
    }

    private val notificationId: Int
        get() = inputData.getString(KEY_DOWNLOAD_ID)?.hashCode() ?: 0

    override suspend fun getForegroundInfo(): ForegroundInfo {
        createChannelIfNeeded()
        // v1.0.11: the real title and type (video/audio animation) when known.
        val entity = runCatching {
            inputData.getString(KEY_DOWNLOAD_ID)?.let { RepositoryProvider.engine(applicationContext).dao.getById(it) }
        }.getOrNull()
        val notification = buildNotification(entity?.title, entity?.let { typeOf(it) } ?: DownloadType.VIDEO, 0)
        return ForegroundInfo(
            notificationId,
            notification,
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_DOWNLOAD_ID)
            ?: return Result.failure(workDataOf("error" to "id do download ausente"))

        // TUDO dentro de try/catch de Throwable (nunca só Exception): nenhuma
        // falha aqui dentro pode escapar do worker e derrubar o app — nem
        // foreground negado, nem Room inacessível, nem Error do nativo
        // (ex.: UnsatisfiedLinkError ao carregar o FFmpeg). A única exceção
        // que escapa é CancellationException (pausa).
        val engine: RepositoryProvider.EngineComponents
        val dao: DownloadDao
        try {
            engine = RepositoryProvider.engine(applicationContext)
            dao = engine.dao
        } catch (t: Throwable) {
            android.util.Log.e("DownloadWorker", "Falha ao inicializar o motor de download.", t)
            return Result.failure(
                workDataOf("error" to (t.message ?: "Falha ao inicializar o download."))
            )
        }

        val entity = try {
            dao.getById(id)
        } catch (t: Throwable) {
            android.util.Log.e("DownloadWorker", "Falha ao ler o download no banco.", t)
            return Result.failure(
                workDataOf("error" to (t.message ?: "Falha ao ler o download."))
            )
        } ?: return Result.failure(workDataOf("error" to "Download não encontrado."))
        if (entity.status == DownloadStatus.COMPLETED.name) return Result.success()

        val progressReporter = ProgressReporter(dao, id, entity.title, typeOf(entity))

        // Foreground é melhor esforço: se o sistema negar (ex.: permissão
        // de notificação, foreground negado), o download continua em
        // segundo plano em vez de derrubar o app.
        try {
            setForeground(getForegroundInfo())
        } catch (t: Throwable) {
            android.util.Log.w(
                "DownloadWorker",
                "Foreground indisponível; continuando em segundo plano.",
                t
            )
        }

        val tempDir = File(applicationContext.cacheDir, "downloads/$id").apply { mkdirs() }

        try {
            dao.update(entity.copy(status = DownloadStatus.DOWNLOADING.name, errorMessage = null))
            val finalFile = when (DownloadType.valueOf(entity.type)) {
                DownloadType.VIDEO -> downloadVideo(entity, tempDir, engine, progressReporter)
                DownloadType.AUDIO -> downloadAudio(entity, tempDir, engine, progressReporter)
            }
            progressReporter.report(95, finalFile.length(), finalFile.length())
            val outputUri = moveToOutput(finalFile, entity)
                ?: throw IllegalStateException("Não foi possível salvar o arquivo na pasta de saída.")
            dao.update(
                entity.copy(
                    status = DownloadStatus.COMPLETED.name,
                    progress = 100,
                    downloadedBytes = finalFile.length(),
                    totalBytes = finalFile.length(),
                    filePath = outputUri,
                    errorMessage = null
                )
            )
            progressReporter.report(100, finalFile.length(), finalFile.length())
            tempDir.deleteRecursively()
            // v1.0.11: "downloaded" notification naming where it is listed
            // (platform folder for videos, "Áudios" for audio).
            DownloadNotifications.notifyCompleted(applicationContext, id, entity.title, entity.sourceUrl, typeOf(entity))
            // v1.1.0: an app update waiting for this download may install now.
            com.universaldownloader.update.AppUpdater.onDownloadFinished(applicationContext)
            return Result.success()
        } catch (e: CancellationException) {
            // Pausa: mantém os parciais para retomar depois.
            withContext(NonCancellable) {
                runCatching {
                    val current = dao.getById(id)
                    if (current != null) {
                        dao.update(
                            current.copy(
                                status = DownloadStatus.PAUSED.name,
                                errorMessage = null
                            )
                        )
                    }
                }
            }
            throw e
        } catch (t: Throwable) {
            // Qualquer falha — inclui Error (ex.: UnsatisfiedLinkError do
            // FFmpeg nativo): marca FAILED com a mensagem real e retorna
            // failure. Nunca relança: um worker nunca pode derrubar o app.
            android.util.Log.e("DownloadWorker", "Download $id falhou.", t)
            DownloadNotifications.notifyFailed(applicationContext, id, entity.title, t.message ?: t.javaClass.simpleName)
            com.universaldownloader.update.AppUpdater.onDownloadFinished(applicationContext)
            runCatching {
                val current = dao.getById(id)
                if (current != null) {
                    dao.update(
                        current.copy(
                            status = DownloadStatus.FAILED.name,
                            errorMessage = (t.message ?: t.javaClass.simpleName).take(300)
                        )
                    )
                }
            }
            return Result.failure(
                workDataOf("error" to (t.message ?: t.javaClass.simpleName).take(300))
            )
        }
    }

    /**
     * Baixa o vídeo e devolve o MP4 final. v1.0.8 — ordem das rotas
     * (direção do estudo do Seal, relatório v2 §6):
     *
     * 1. **yt-dlp + aria2c (PRIMÁRIO):** a URL da página vai para o yt-dlp,
     *    que re-resolve os formatos, escolhe pela altura com o sorter `-S`
     *    (ou pelos IDs `-f`, se o usuário escolheu), baixa (aria2c; se
     *    falhar, o nativo) e mescla. HLS/DASH ficam inteiramente com o
     *    yt-dlp. O arquivo é conferido com o FFprobe (nunca abaixo do pedido).
     * 2. **OkHttp direto** com os streams guardados na análise — só URLs
     *    progressivas (nunca .m3u8).
     * 3. **Re-extração** (URLs novas) + OkHttp — também sem HLS.
     * 4. **Último recurso: HLS via FFmpeg** (o caminho que falhava no X
     *    com "Falha ao baixar o stream (HLS)" deixa de ser rota principal).
     */
    private suspend fun downloadVideo(
        entity: DownloadEntity,
        tempDir: File,
        engine: RepositoryProvider.EngineComponents,
        reporter: ProgressReporter
    ): File {
        val requestedHeight = entity.qualityLabel.filter { it.isDigit() }.toIntOrNull()
        val errors = mutableListOf<String>()

        // 1) yt-dlp + aria2c — rota primária.
        if (awaitYtDlp(engine)) {
            try {
                val ytdlpDir = File(tempDir, "ytdlp").apply { mkdirs() }
                // O yt-dlp reporta vídeo 0–100% e depois áudio 0–100%: a
                // barra só anda para a frente (nunca volta para 0).
                var shown = 0
                val file = engine.ytDlpDownloader.downloadVideo(
                    pageUrl = entity.sourceUrl,
                    outputDir = ytdlpDir,
                    height = requestedHeight,
                    formatIds = entity.ytdlpFormat,
                    onBytes = { bytes -> if (shown == 0) reporter.report(0, bytes, null) }
                ) { percent ->
                    val value = percent * 95 / 100
                    if (value > shown) {
                        shown = value
                        reporter.report(value)
                    }
                }
                ensureQuality(file, requestedHeight, engine)
                return file
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.w("DownloadWorker", "Download via yt-dlp falhou; tentando o caminho direto (OkHttp).", t)
                errors += "yt-dlp: ${t.message ?: t.javaClass.simpleName}"
                reporter.reset()
            }
        } else {
            errors += "yt-dlp: indisponível neste aparelho"
        }

        // 2) OkHttp direto com os streams da análise — nunca HLS.
        val videoUrl = entity.videoStreamUrl
        var hlsCandidate: String? = videoUrl?.takeIf { isHlsUrl(it) }
        val audioIsHls = entity.audioStreamUrl?.let { isHlsUrl(it) } == true
        if (videoUrl != null && hlsCandidate == null && !audioIsHls) {
            try {
                return downloadChosenStreams(entity, videoUrl, tempDir, engine, reporter)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.w("DownloadWorker", "Download direto falhou; tentando re-extração.", t)
                errors += "direto: ${t.message ?: t.javaClass.simpleName}"
                reporter.reset()
            }
        }

        // 3) Re-extração com URLs novas + OkHttp — nunca HLS.
        try {
            val info = reExtract(entity, engine)
            val audio = com.universaldownloader.core.RepositoryImpl.bestAudioForMerge(
                info.audioFormats.filterNot { isHlsUrl(it.url) }
            )
            val progressive = info.videoFormats.filterNot { isHlsUrl(it.url) }
            val candidates = if (audio != null) progressive else progressive.filter { !it.videoOnly }
            val video = pickHeight(candidates, requestedHeight)
            if (video == null) {
                hlsCandidate = hlsCandidate ?: pickHeight(
                    info.videoFormats.filter { isHlsUrl(it.url) && !it.videoOnly }, requestedHeight
                )?.url
                throw IllegalStateException("a re-extração só devolveu streams HLS.")
            }
            return downloadAndMerge(
                videoUrl = video.url,
                audioUrl = if (video.videoOnly) audio?.url else null,
                prefix = "reextract",
                tempDir = tempDir,
                durationSeconds = entity.durationSeconds,
                engine = engine,
                reporter = reporter
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            errors += "re-extração: ${t.message ?: t.javaClass.simpleName}"
            reporter.reset()
        }

        // 4) Último recurso: HLS via FFmpeg.
        val hls = hlsCandidate
        if (hls != null) {
            val outputFile = File(tempDir, "output_hls.mp4")
            val ok = runCatching {
                engine.ffmpegProcessor.downloadHls(
                    hls, outputFile, entity.durationSeconds.takeIf { it > 0 },
                    refererFor(entity.sourceUrl)
                ) { percent -> reporter.report(percent) }
            }.getOrDefault(false)
            if (ok && outputFile.exists() && outputFile.length() > 0) return outputFile
            errors += "HLS/FFmpeg: falha ao baixar o stream"
        }
        throw IllegalStateException(
            "Não foi possível baixar o vídeo. " + errors.joinToString(" | ").take(280)
        )
    }

    /**
     * Espera o motor yt-dlp (até 60s — na primeira abertura ele ainda pode
     * estar se preparando). True só quando ele está pronto.
     */
    private suspend fun awaitYtDlp(engine: RepositoryProvider.EngineComponents): Boolean {
        val state = runCatching { engine.ytDlpEngine.awaitReady(60_000) }.getOrNull()
        return state is com.universaldownloader.core.extractors.YtDlpEngine.State.Ready
    }

    /** Re-extrai a página e devolve o [com.universaldownloader.core.model.VideoInfo] (ou lança). */
    private suspend fun reExtract(
        entity: DownloadEntity,
        engine: RepositoryProvider.EngineComponents
    ): com.universaldownloader.core.model.VideoInfo {
        val result = engine.registry.extract(entity.sourceUrl)
        return (result as? ExtractionResult.Success)?.info
            ?: throw IllegalStateException(
                "a re-extração não devolveu formatos" +
                    ((result as? ExtractionResult.Failure)?.message?.let { ": $it" } ?: ".")
            )
    }

    /** Rota 2: baixa por OkHttp o(s) stream(s) guardados na análise e mescla se preciso. */
    private suspend fun downloadChosenStreams(
        entity: DownloadEntity,
        videoUrl: String,
        tempDir: File,
        engine: RepositoryProvider.EngineComponents,
        reporter: ProgressReporter
    ): File {
        val audioUrl = entity.audioStreamUrl.takeIf { entity.videoOnly }
        if (entity.videoOnly && audioUrl == null) {
            throw IllegalStateException("Vídeo sem áudio e nenhum stream de áudio para mesclar.")
        }
        return downloadAndMerge(
            videoUrl = videoUrl,
            audioUrl = audioUrl,
            prefix = "direct",
            tempDir = tempDir,
            durationSeconds = entity.durationSeconds,
            engine = engine,
            reporter = reporter
        )
    }

    /** Altura pedida exata; senão a menor acima; senão a maior disponível. */
    private fun pickHeight(
        formats: List<com.universaldownloader.core.model.VideoFormat>,
        requestedHeight: Int?
    ): com.universaldownloader.core.model.VideoFormat? {
        if (formats.isEmpty()) return null
        if (requestedHeight == null) return formats.maxByOrNull { it.height }
        return formats.filter { it.height == requestedHeight }.let { exact ->
            exact.firstOrNull { it.videoOnly } ?: exact.firstOrNull()
        }
            ?: formats.filter { it.height > requestedHeight }.minByOrNull { it.height }
            ?: formats.maxByOrNull { it.height }
    }

    /**
     * Baixa vídeo (e áudio, se houver) por OkHttp e mescla com o FFmpeg.
     * Progresso: vídeo 0–70% (ou 0–95% sem áudio), áudio 70–90%, merge 90–100%.
     */
    private suspend fun downloadAndMerge(
        videoUrl: String,
        audioUrl: String?,
        prefix: String,
        tempDir: File,
        durationSeconds: Long,
        engine: RepositoryProvider.EngineComponents,
        reporter: ProgressReporter
    ): File {
        val videoFile = File(tempDir, "${prefix}_video.tmp")
        val videoWeight = if (audioUrl != null) 70 else 95
        engine.downloader.download(videoUrl, videoFile) { downloaded, total ->
            reporter.report(percentOf(downloaded, total, videoWeight), downloaded, total)
        }
        if (!videoFile.exists() || videoFile.length() <= 0L) {
            throw IllegalStateException("o servidor não enviou nenhum dado de vídeo.")
        }
        if (audioUrl == null) return videoFile

        val audioFile = File(tempDir, "${prefix}_audio.tmp")
        engine.downloader.download(audioUrl, audioFile) { downloaded, total ->
            reporter.report(70 + percentOf(downloaded, total, 20), downloaded, total)
        }
        val outputFile = File(tempDir, "${prefix}_output.mp4")
        val merged = engine.ffmpegProcessor.mergeVideoAudio(
            videoFile, audioFile, outputFile, durationSeconds.takeIf { it > 0 }
        ) { percent -> reporter.report(90 + (percent * 10 / 100)) }
        if (!merged || !outputFile.exists() || outputFile.length() <= 0L) {
            throw IllegalStateException("falha ao mesclar vídeo e áudio.")
        }
        // Libera espaço: os streams separados não são mais necessários.
        videoFile.delete()
        audioFile.delete()
        return outputFile
    }

    /**
     * Confere a resolução real do arquivo (FFprobe) com
     * [YtDlpDownloader.qualityAcceptable] — v1.0.8: aceita também vídeo
     * VERTICAL rotulado pelo lado maior (o yt-dlp rotula um 720×1280 do X
     * como "1280p"; a regra antiga o recusava). Se o FFprobe não conseguir
     * ler, não rejeita (não inventa um erro).
     */
    private suspend fun ensureQuality(
        file: File,
        requestedHeight: Int?,
        engine: RepositoryProvider.EngineComponents
    ) {
        if (requestedHeight == null || requestedHeight <= 0) return
        val size = engine.ffmpegProcessor.probeVideoSize(file) ?: return
        if (!YtDlpDownloader.qualityAcceptable(size.first, size.second, requestedHeight)) {
            file.delete()
            throw IllegalStateException(
                "o arquivo veio em ${size.first}x${size.second}, abaixo de ${requestedHeight}p."
            )
        }
    }

    /** Baixa a fonte de áudio e extrai para MP3 no bitrate pedido (limitado ao real). */
    private suspend fun downloadAudio(
        entity: DownloadEntity,
        tempDir: File,
        engine: RepositoryProvider.EngineComponents,
        reporter: ProgressReporter
    ): File {
        // v1.0.8 — yt-dlp (+ aria2c) é a rota PRIMÁRIA: baixa e converte
        // para MP3 direto (receita do Seal). Qualquer falha cai para o
        // caminho OkHttp + FFmpeg abaixo (e HLS só como último recurso).
        if (awaitYtDlp(engine)) {
            val requested = entity.audioBitrateKbps ?: 192
            val ytdlpDir = File(tempDir, "ytdlp_audio").apply { mkdirs() }
            var shown = 0
            val ytdlpFile = runCatching {
                engine.ytDlpDownloader.downloadAudio(
                    pageUrl = entity.sourceUrl,
                    outputDir = ytdlpDir,
                    bitrateKbps = requested,
                    onBytes = { bytes -> if (shown == 0) reporter.report(0, bytes, null) }
                ) { percent ->
                    if (percent > shown) {
                        shown = percent
                        reporter.report(percent)
                    }
                }
            }.onFailure { t ->
                if (t is CancellationException) throw t
                android.util.Log.w(
                    "DownloadWorker",
                    "Download de áudio via yt-dlp falhou; tentando o caminho direto (OkHttp).",
                    t
                )
            }.getOrNull()
            if (ytdlpFile != null && ytdlpFile.exists() && ytdlpFile.length() > 0) {
                return ytdlpFile
            }
            reporter.reset()
        }

        val sourceUrl = entity.audioStreamUrl?.takeIf { !isHlsUrl(it) }
            ?: entity.videoStreamUrl
            ?: entity.audioStreamUrl
            ?: throw IllegalStateException("URL do stream de áudio não encontrada.")
        val sourceIsHls = isHlsUrl(sourceUrl)
        // O FFmpeg escolhe o contêiner pela extensão: HLS precisa de .mp4.
        val sourceFile = File(tempDir, if (sourceIsHls) "audio_src.mp4" else "audio_src.tmp")
        if (sourceIsHls) {
            // Último recurso: o FFmpeg baixa o HLS para um MP4 e o áudio
            // sai dele (o OkHttp nunca baixa .m3u8).
            val ok = runCatching {
                engine.ffmpegProcessor.downloadHls(
                    sourceUrl, sourceFile, entity.durationSeconds.takeIf { it > 0 },
                    refererFor(entity.sourceUrl)
                ) { percent -> reporter.report(percent * 85 / 100) }
            }.getOrDefault(false)
            if (!ok || !sourceFile.exists()) throw IllegalStateException("Falha ao baixar o áudio (HLS).")
        } else {
            engine.downloader.download(sourceUrl, sourceFile) { downloaded, total ->
                reporter.report(percentOf(downloaded, total, 85), downloaded, total)
            }
        }

        val requested = entity.audioBitrateKbps ?: 192
        val actual = engine.ffmpegProcessor.probeAudioBitrateKbps(sourceFile)
        // Nunca promete acima do bitrate real da fonte.
        val effective = if (actual != null) minOf(requested, actual) else requested

        val outputFile = File(tempDir, "output.mp3")
        val ok = engine.ffmpegProcessor.extractAudioToMp3(
            sourceFile, outputFile, effective, entity.durationSeconds.takeIf { it > 0 }
        ) { percent -> reporter.report(85 + (percent * 15 / 100)) }
        if (!ok || !outputFile.exists()) throw IllegalStateException("Falha ao converter o áudio para MP3.")
        return outputFile
    }

    /**
     * Copia o arquivo final para a saída e devolve a URI (string) do arquivo.
     * Padrão: MediaStore Downloads/UniversalDownloader. Se [DownloadEntity.outputDirUri]
     * estiver preenchido, usa a árvore SAF escolhida pelo usuário.
     */
    private suspend fun moveToOutput(finalFile: File, entity: DownloadEntity): String? {
        val isAudio = DownloadType.valueOf(entity.type) == DownloadType.AUDIO
        val extension = if (isAudio) "mp3" else "mp4"
        val mime = if (isAudio) "audio/mpeg" else "video/mp4"
        val fileName = "${sanitizeFileName(entity.title)}.$extension"

        val safUri = entity.outputDirUri?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        if (safUri != null) {
            val tree = DocumentFile.fromTreeUri(applicationContext, safUri) ?: return null
            if (!tree.exists() || !tree.canWrite()) return null
            val doc = tree.createFile(mime, fileName) ?: return null
            applicationContext.contentResolver.openOutputStream(doc.uri)?.use { out ->
                FileInputStream(finalFile).use { input -> input.copyTo(out) }
            } ?: return null
            return doc.uri.toString()
        }

        // Pasta padrão: MediaStore (Android 10+) ou pasta pública direta (pré-Q).
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/UniversalDownloader"
                )
            }
            val resolver = applicationContext.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(finalFile).use { input -> input.copyTo(out) }
            } ?: run {
                resolver.delete(uri, null, null)
                return null
            }
            return uri.toString()
        } else {
            // Android 9 ou anterior: escrita direta na pasta pública de Downloads.
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "UniversalDownloader"
            )
            if (!dir.exists() && !dir.mkdirs()) return null
            val dest = File(dir, fileName)
            FileInputStream(finalFile).use { input ->
                dest.outputStream().use { out -> input.copyTo(out) }
            }
            return dest.absolutePath
        }
    }

    private fun isHlsUrl(url: String): Boolean {
        val lower = url.lowercase()
        val path = lower.substringBefore("?")
        return path.contains(".m3u8") || path.contains("hls_playlist") || path.contains("/manifest/hls")
    }

    /**
     * Origem da página para o Referer do FFmpeg no download HLS (v1.0.7):
     * alguns CDNs (ex.: video.twimg.com do X) exigem o Referer da
     * plataforma. Null = o FFmpeg não manda Referer.
     */
    private fun refererFor(sourceUrl: String): String? {
        val host = runCatching { java.net.URL(sourceUrl).host.lowercase() }.getOrNull()
            ?: return null
        return when {
            host.contains("x.com") || host.contains("twitter") -> "https://x.com/"
            host.contains("facebook") || host.contains("fb.watch") -> "https://www.facebook.com/"
            host.contains("pinterest") || host.contains("pin.it") -> "https://www.pinterest.com/"
            host.contains("vimeo") -> "https://vimeo.com/"
            else -> null
        }
    }

    /** % de uma fase: downloaded/total mapeado para 0..[weight]. Sem total, devolve 0. */
    private fun percentOf(downloaded: Long, total: Long?, weight: Int): Int {
        if (total == null || total <= 0) return 0
        return ((downloaded * weight) / total).toInt().coerceIn(0, weight)
    }

    private fun sanitizeFileName(title: String): String {
        val clean = title.replace(Regex("[\\\\/:*?\"<>|]"), "").trim()
            .replace(Regex("\\s+"), " ")
        return clean.take(100).ifBlank { "video" }
    }

    private fun createChannelIfNeeded() {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    /** v1.0.11: title + video/audio animated icon ([DownloadNotifications.progress]). */
    private fun buildNotification(title: String?, type: DownloadType, progress: Int): android.app.Notification =
        DownloadNotifications.progress(applicationContext, title, type, progress)

    private fun typeOf(entity: DownloadEntity): DownloadType =
        runCatching { DownloadType.valueOf(entity.type) }.getOrDefault(DownloadType.VIDEO)

    /**
     * Atualiza Room + notificação, com throttle para não sobrecarregar o
     * banco durante o download. Sem Content-Length o % fica parado em 0 —
     * o progresso real são os bytes: por isso o reporte também deixa
     * passar quando os bytes mudarem bastante (>= 256 KB) ou voltarem a
     * zero (retomada rejeitada), e não só quando o % muda ou 1s passa.
     */
    private inner class ProgressReporter(
        private val dao: DownloadDao,
        private val downloadId: String,
        private val title: String,
        private val type: DownloadType
    ) {
        private var lastPercent = -1
        private var lastReportMs = 0L
        private var lastDownloadedBytes = -1L

        /** Bytes novos que forçam um reporte mesmo sem mudança de %. */
        private val minBytesDelta = 256 * 1024L

        /**
         * v1.0.5: zera o progresso ao trocar de rota (direto → yt-dlp →
         * re-extração), para a barra não ficar presa no valor da rota que
         * falhou e os bytes/total antigos não confundirem a tela.
         */
        suspend fun reset() {
            lastPercent = -1
            lastReportMs = 0L
            lastDownloadedBytes = -1L
            val entity = dao.getById(downloadId) ?: return
            dao.update(entity.copy(progress = 0, downloadedBytes = 0L, totalBytes = 0L))
        }

        suspend fun report(percent: Int, downloadedBytes: Long? = null, totalBytes: Long? = null) {
            val now = System.currentTimeMillis()
            val timePassed = now - lastReportMs >= 1000
            val bytesDelta = if (downloadedBytes != null && lastDownloadedBytes >= 0) {
                downloadedBytes - lastDownloadedBytes
            } else 0L
            // Retomada rejeitada: os bytes voltam a zero — não é "sem progresso".
            val restarted = downloadedBytes != null &&
                lastDownloadedBytes >= 0 && downloadedBytes < lastDownloadedBytes
            if (percent == lastPercent && !timePassed &&
                bytesDelta < minBytesDelta && !restarted
            ) return
            lastPercent = percent
            lastReportMs = now
            if (downloadedBytes != null) lastDownloadedBytes = downloadedBytes
            val entity = dao.getById(downloadId) ?: return
            dao.update(
                entity.copy(
                    progress = percent.coerceIn(0, 100),
                    downloadedBytes = downloadedBytes ?: entity.downloadedBytes,
                    totalBytes = totalBytes ?: entity.totalBytes
                )
            )
            runCatching {
                NotificationManagerCompat.from(applicationContext)
                    .notify(notificationId, buildNotification(title, type, percent.coerceIn(0, 100)))
            }
        }
    }
}
