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
        val notification = buildNotification("Baixando vídeo", 0)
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

        val progressReporter = ProgressReporter(dao, id, entity.title)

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
     * Baixa o vídeo e devolve o MP4 final. v1.0.5 — ordem das rotas:
     *
     * 1. **Streams escolhidos na análise** (OkHttp): exatamente a
     *    qualidade que o usuário escolheu na tela (ex.: 1080p vídeo-only
     *    do YouTube + melhor áudio M4A, mesclados com o FFmpeg). É a rota
     *    que garante a qualidade escolhida.
     * 2. **yt-dlp** (se o motor estiver pronto): re-resolve os formatos na
     *    hora e baixa até a altura pedida. O resultado é CONFERIDO com o
     *    FFprobe — se vier abaixo do pedido (ex.: o yt-dlp caiu no 360p),
     *    é descartado em vez de entregue.
     * 3. **Re-extração** (URLs novas, caso as da análise tenham expirado):
     *    vídeo-only na altura pedida (ou a menor acima dela; só sem isso a
     *    maior disponível) + melhor áudio, mesclados.
     *
     * Antes (v1.0.3/1.0.4) o yt-dlp vinha PRIMEIRO, sem conferir a altura,
     * e ele baixava o progressivo 360p quando não conseguia mesclar.
     */
    private suspend fun downloadVideo(
        entity: DownloadEntity,
        tempDir: File,
        engine: RepositoryProvider.EngineComponents,
        reporter: ProgressReporter
    ): File {
        val videoUrl = entity.videoStreamUrl
            ?: throw IllegalStateException("URL do stream de vídeo não encontrada.")
        val requestedHeight = entity.qualityLabel.filter { it.isDigit() }.toIntOrNull()

        val errors = mutableListOf<String>()

        if (isHlsUrl(videoUrl)) {
            // HLS: o FFmpeg baixa os segmentos e remuxa para MP4.
            // v1.0.7 — o FFmpeg pode falhar (CDN barra o UA, playlist
            // expirou, etc.): NÃO é terminal. Cai para o yt-dlp e para a
            // re-extração abaixo, como as outras rotas.
            val outputFile = File(tempDir, "output.mp4")
            val ok = runCatching {
                engine.ffmpegProcessor.downloadHls(
                    videoUrl, outputFile, entity.durationSeconds.takeIf { it > 0 },
                    refererFor(entity.sourceUrl)
                ) { percent -> reporter.report(percent) }
            }.getOrDefault(false)
            if (ok && outputFile.exists()) return outputFile
            android.util.Log.w("DownloadWorker", "HLS via FFmpeg falhou; tentando yt-dlp/re-extração.")
            errors += "HLS/FFmpeg: falha ao baixar o stream"
            reporter.reset()
        } else {
            // 1) Streams escolhidos na análise.
            try {
                return downloadChosenStreams(entity, videoUrl, tempDir, engine, reporter)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.w("DownloadWorker", "Download direto falhou; tentando o yt-dlp.", t)
                errors += "direto: ${t.message ?: t.javaClass.simpleName}"
                reporter.reset()
            }
        }

        // 2) yt-dlp (re-resolve os formatos na hora), com conferência da altura.
        if (engine.ytDlpEngine.state.value is com.universaldownloader.core.extractors.YtDlpEngine.State.Ready) {
            try {
                val ytdlpDir = File(tempDir, "ytdlp").apply { mkdirs() }
                // O yt-dlp reporta vídeo 0–100% e depois áudio 0–100%: a
                // barra só anda para a frente (nunca volta para 0).
                var shown = 0
                val file = engine.ytDlpDownloader.downloadVideo(entity.sourceUrl, ytdlpDir, requestedHeight) { percent ->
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
                android.util.Log.w("DownloadWorker", "Download via yt-dlp falhou; tentando re-extração.", t)
                errors += "yt-dlp: ${t.message ?: t.javaClass.simpleName}"
                reporter.reset()
            }
        }

        // 3) Re-extração com URLs novas.
        try {
            return downloadVideoReExtracted(entity, requestedHeight, tempDir, engine, reporter)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            errors += "re-extração: ${t.message ?: t.javaClass.simpleName}"
            throw IllegalStateException(
                "Não foi possível baixar o vídeo. " + errors.joinToString(" | ").take(280),
                t
            )
        }
    }

    /** Rota 1: baixa o(s) stream(s) guardados na análise e mescla se preciso. */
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

    /**
     * Rota 3: re-extrai [DownloadEntity.sourceUrl] e baixa a altura pedida
     * (ou a menor acima; só sem isso a maior disponível). Prefere vídeo-only
     * + áudio (DASH); sem áudio separado, usa o progressivo.
     */
    private suspend fun downloadVideoReExtracted(
        entity: DownloadEntity,
        requestedHeight: Int?,
        tempDir: File,
        engine: RepositoryProvider.EngineComponents,
        reporter: ProgressReporter
    ): File {
        val result = engine.registry.extract(entity.sourceUrl)
        val info = (result as? ExtractionResult.Success)?.info
            ?: throw IllegalStateException(
                "a re-extração não devolveu formatos" +
                    ((result as? ExtractionResult.Failure)?.message?.let { ": $it" } ?: ".")
            )
        val audio = com.universaldownloader.core.RepositoryImpl.bestAudioForMerge(info.audioFormats)
        val candidates = if (audio != null) info.videoFormats else info.videoFormats.filter { !it.videoOnly }
        val video = pickHeight(candidates, requestedHeight)
            ?: throw IllegalStateException("a re-extração não devolveu nenhum formato de vídeo utilizável.")
        return downloadAndMerge(
            videoUrl = video.url,
            audioUrl = if (video.videoOnly) audio?.url else null,
            prefix = "reextract",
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
     * Confere a resolução real do arquivo (FFprobe). Rejeita quando ela
     * está claramente abaixo do pedido: o lado MAIOR do quadro precisa ter
     * pelo menos 4/3 da altura pedida (720p → ≥ 960 px; 1080p → ≥ 1440 px).
     * Assim um 360p (640×360) entregue no lugar de 720p é recusado, mas
     * vídeos verticais (1080×1920) e ultrawide (1920×804) passam. Se o
     * FFprobe não conseguir ler, não rejeita (não inventa um erro).
     */
    private suspend fun ensureQuality(
        file: File,
        requestedHeight: Int?,
        engine: RepositoryProvider.EngineComponents
    ) {
        if (requestedHeight == null || requestedHeight <= 0) return
        val size = engine.ffmpegProcessor.probeVideoSize(file) ?: return
        val longSide = maxOf(size.first, size.second)
        if (longSide * 3 < requestedHeight * 4) {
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
        // v1.0.3 — rota PREFERIDA quando o yt-dlp está Ready: o yt-dlp
        // baixa e converte para MP3 direto (receita do Seal). Qualquer
        // falha cai para o caminho OkHttp + FFmpeg abaixo.
        if (engine.ytDlpEngine.state.value is com.universaldownloader.core.extractors.YtDlpEngine.State.Ready) {
            val requested = entity.audioBitrateKbps ?: 192
            val ytdlpFile = runCatching {
                engine.ytDlpDownloader.downloadAudio(entity.sourceUrl, tempDir, requested) { percent ->
                    reporter.report(percent)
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

        val sourceUrl = entity.audioStreamUrl ?: entity.videoStreamUrl
            ?: throw IllegalStateException("URL do stream de áudio não encontrada.")
        val sourceFile = File(tempDir, "audio_src.tmp")
        engine.downloader.download(sourceUrl, sourceFile) { downloaded, total ->
            reporter.report(percentOf(downloaded, total, 85), downloaded, total)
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

    private fun buildNotification(title: String, progress: Int): android.app.Notification {
        return NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(if (progress > 0) "Baixando… $progress%" else "Preparando download…")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setProgress(100, progress, progress == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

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
        private val title: String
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
                    .notify(notificationId, buildNotification(title, percent.coerceIn(0, 100)))
            }
        }
    }
}
