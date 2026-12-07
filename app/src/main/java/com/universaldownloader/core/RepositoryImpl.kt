package com.universaldownloader.core

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.universaldownloader.core.download.DownloadDao
import com.universaldownloader.core.download.DownloadEntity
import com.universaldownloader.core.download.DownloadWorker
import com.universaldownloader.core.download.toDownloadItem
import com.universaldownloader.core.model.DownloadItem
import com.universaldownloader.core.model.DownloadStatus
import com.universaldownloader.core.model.DownloadType
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform
import com.universaldownloader.core.model.VideoInfo
import com.universaldownloader.core.extractors.YtDlpEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Implementação completa de [DownloadRepository].
 *
 * - Extração via [ExtractorRegistry] (YouTube/Vimeo/Social/Direto).
 * - Histórico no Room; downloads executados pelo [DownloadWorker].
 * - Pasta de saída em DataStore Preferences (URI SAF ou null = padrão).
 */
class RepositoryImpl(
    private val context: Context,
    private val registry: ExtractorRegistry,
    private val dao: DownloadDao,
    private val dataStore: DataStore<Preferences>,
    private val ytDlpEngine: YtDlpEngine
) : DownloadRepository {

    private val appContext: Context = context.applicationContext

    companion object {
        private val OUTPUT_DIR_KEY = stringPreferencesKey("output_dir_uri")
        private const val VIDEO_HOST_PATTERN =
            "(youtube\\.com|youtu\\.be|tiktok\\.com|instagram\\.com|facebook\\.com|fb\\.watch|x\\.com|twitter\\.com|vimeo\\.com)"
        private val URL_REGEX = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

        /**
         * Escolhe os streams de um [VideoInfo] para [type]/[qualityLabel].
         * Função pura (sem Android) para ser testável em JVM.
         *
         * VÍDEO no YouTube: prefere DASH como caminho PRINCIPAL — o
         * formato vídeo-only na altura pedida + o melhor áudio (o worker
         * mescla com FFmpeg). O stream progressivo (itag 18 etc.) é o
         * caminho que travou em "0 B" no aparelho: além de limitado a
         * 360p, é um formato legado que o googlevideo estrangula para
         * clientes que não são o player; os streams DASH são os que o
         * próprio player do YouTube usa. Só cai para o progressivo
         * quando NÃO há vídeo-only naquela altura (ex.: o vídeo só tem
         * 360p progressivo) — e o worker ainda tenta o DASH como
         * fallback se o progressivo falhar. Outras plataformas: o
         * comportamento não muda (qualidade exata, senão a maior).
         */
        internal fun chooseStreams(
            info: VideoInfo,
            type: DownloadType,
            qualityLabel: String,
            /** v1.0.8: true quando o USUÁRIO escolheu a qualidade na tela. */
            explicitFormat: Boolean = false
        ): ChosenStreams = when (type) {
            DownloadType.VIDEO -> {
                val requestedHeight = qualityLabel.filter { it.isDigit() }.toIntOrNull()
                // v1.0.8: na mesma altura, URL não-HLS primeiro — o fallback
                // OkHttp nunca baixa .m3u8 (só o yt-dlp mexe em HLS).
                val exact = info.videoFormats
                    .filter { it.qualityLabel == qualityLabel }
                    .sortedBy { isHlsUrl(it.url) }
                // v1.0.5: nunca escolhe ABAIXO do pedido quando a fonte tem
                // o pedido. Sem o rótulo exato, usa a menor altura >= pedida
                // e, só se não houver, a maior disponível (o teto real da
                // fonte — nunca inventa qualidade).
                val fallback = requestedHeight?.let { h ->
                    info.videoFormats.filter { it.height >= h }.minByOrNull { it.height }
                } ?: info.videoFormats.maxByOrNull { it.height }
                val video = if (info.platform == Platform.YOUTUBE) {
                    exact.firstOrNull { it.videoOnly }
                        ?: exact.firstOrNull()
                        ?: fallback
                        ?: throw IllegalArgumentException("Qualidade \"$qualityLabel\" não disponível para este vídeo.")
                } else {
                    // Outras plataformas: o progressivo (já com áudio) na
                    // altura pedida é o mais simples; senão o vídeo-only
                    // naquela altura (mesclado com o melhor áudio).
                    exact.firstOrNull { !it.videoOnly }
                        ?: exact.firstOrNull()
                        ?: fallback
                        ?: throw IllegalArgumentException("Qualidade \"$qualityLabel\" não disponível para este vídeo.")
                }
                val audio = if (video.videoOnly) bestAudioForMerge(info.audioFormats) else null
                // v1.0.8: `-f` com IDs explícitos só quando o usuário
                // escolheu a qualidade e a análise veio do yt-dlp (IDs reais
                // do JSON). Caminho rápido: null → só o sorter `-S`.
                val ytdlpFormat = if (explicitFormat) {
                    video.formatId?.let { videoId ->
                        when {
                            !video.videoOnly -> videoId
                            audio?.formatId != null -> "$videoId+${audio.formatId}"
                            else -> "$videoId+ba"
                        }
                    }
                } else {
                    null
                }
                ChosenStreams(video.url, audio?.url, video.videoOnly, null, ytdlpFormat)
            }
            DownloadType.AUDIO -> {
                val requestedKbps = qualityLabel.toIntOrNull() ?: 192
                val audio = info.audioFormats
                    .filter { it.bitrateKbps <= requestedKbps }
                    .maxByOrNull { it.bitrateKbps }
                    ?: info.audioFormats.minByOrNull { it.bitrateKbps }
                // Sem stream só-áudio: o worker extrai o áudio do melhor vídeo.
                val videoFallback = info.videoFormats.maxByOrNull { it.height }?.url
                ChosenStreams(videoFallback, audio?.url, false, requestedKbps)
            }
        }

        /**
         * Melhor áudio para mesclar num MP4: prefere AAC/M4A (audio/mp4) —
         * cópia direta para MP4 sem re-encode, compatível com qualquer
         * player — e só usa outro (Opus/WebM) se não houver M4A.
         */
        internal fun bestAudioForMerge(audios: List<com.universaldownloader.core.model.AudioFormat>) =
            audios.filter { it.mimeType == "audio/mp4" }.maxByOrNull { it.bitrateKbps }
                ?: audios.maxByOrNull { it.bitrateKbps }

        /** Streams escolhidos na criação do download (guardados no Room). */
        internal data class ChosenStreams(
            val videoUrl: String?,
            val audioUrl: String?,
            val videoOnly: Boolean,
            val audioBitrateKbps: Int?,
            /** v1.0.8: IDs para `-f` do yt-dlp (null = caminho rápido, só `-S`). */
            val ytdlpFormat: String? = null
        )

        /** URL de HLS (.m3u8 / manifesto HLS do YouTube). */
        internal fun isHlsUrl(url: String): Boolean {
            val path = url.lowercase().substringBefore("?")
            return path.contains(".m3u8") || path.contains("hls_playlist") || path.contains("/manifest/hls")
        }
    }

    override suspend fun extract(url: String): ExtractionResult =
        withContext(Dispatchers.IO) { registry.extract(url) }

    override fun extractorStateFlow(): StateFlow<YtDlpEngine.State> = ytDlpEngine.state

    override suspend fun retryExtractorInit(): YtDlpEngine.State = ytDlpEngine.retry()

    override fun downloadsFlow(): Flow<List<DownloadItem>> =
        dao.observeAll().map { entities -> entities.map { it.toDownloadItem() } }

    override suspend fun startDownload(
        info: VideoInfo,
        type: DownloadType,
        qualityLabel: String,
        outputDirUri: String?,
        explicitFormat: Boolean
    ): String = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        // Pasta escolhida pelo usuário (ou null = pasta padrão). Se o chamador
        // não passou uma, usa a salva no DataStore.
        val effectiveOutputDir = outputDirUri
            ?: dataStore.data.map { prefs -> prefs[OUTPUT_DIR_KEY] }.first()

        val chosen = chooseStreams(info, type, qualityLabel, explicitFormat)
        val videoUrl = chosen.videoUrl
        val audioUrl = chosen.audioUrl
        val videoOnly = chosen.videoOnly
        val audioBitrate = chosen.audioBitrateKbps

        val entity = DownloadEntity(
            id = id,
            title = info.title,
            sourceUrl = info.url,
            type = type.name,
            qualityLabel = qualityLabel,
            progress = 0,
            status = DownloadStatus.QUEUED.name,
            filePath = null,
            totalBytes = 0,
            downloadedBytes = 0,
            thumbnailUrl = info.thumbnailUrl,
            errorMessage = null,
            createdAt = System.currentTimeMillis(),
            videoStreamUrl = videoUrl,
            audioStreamUrl = audioUrl,
            outputDirUri = effectiveOutputDir,
            videoOnly = videoOnly,
            audioBitrateKbps = audioBitrate,
            durationSeconds = info.durationSeconds,
            ytdlpFormat = chosen.ytdlpFormat
        )
        dao.insert(entity)
        enqueueWork(id, replace = false)
        id
    }

    override suspend fun pauseDownload(id: String) {
        WorkManager.getInstance(appContext).cancelUniqueWork(workName(id))
        val entity = dao.getById(id) ?: return
        if (entity.status == DownloadStatus.DOWNLOADING.name ||
            entity.status == DownloadStatus.QUEUED.name
        ) {
            dao.update(entity.copy(status = DownloadStatus.PAUSED.name))
        }
    }

    override suspend fun resumeDownload(id: String) {
        val entity = dao.getById(id) ?: return
        if (entity.status != DownloadStatus.PAUSED.name &&
            entity.status != DownloadStatus.FAILED.name
        ) return
        dao.update(entity.copy(status = DownloadStatus.QUEUED.name, errorMessage = null))
        enqueueWork(id, replace = true)
    }

    override suspend fun cancelDownload(id: String) {
        WorkManager.getInstance(appContext).cancelUniqueWork(workName(id))
        deleteTempFiles(id)
        val entity = dao.getById(id) ?: return
        dao.update(entity.copy(status = DownloadStatus.CANCELLED.name))
    }

    override suspend fun deleteDownload(id: String) {
        WorkManager.getInstance(appContext).cancelUniqueWork(workName(id))
        deleteTempFiles(id)
        val entity = dao.getById(id)
        if (entity?.filePath != null) deleteOutputFile(entity.filePath)
        dao.deleteById(id)
    }

    override suspend fun isDuplicate(url: String, type: DownloadType, qualityLabel: String): Boolean {
        return dao.findDuplicate(url.trim(), type.name, qualityLabel) != null
    }

    override suspend fun setOutputDir(uri: String?) {
        dataStore.edit { prefs ->
            if (uri == null) prefs.remove(OUTPUT_DIR_KEY) else prefs[OUTPUT_DIR_KEY] = uri
        }
    }

    override fun outputDirFlow(): Flow<String?> =
        dataStore.data.map { prefs -> prefs[OUTPUT_DIR_KEY] }

    /**
     * Lê o clipboard e devolve a primeira URL de vídeo encontrada
     * (YouTube, TikTok, Instagram, Facebook, X, Vimeo ou arquivo direto).
     * Null quando não há texto ou não há URL de vídeo.
     */
    override suspend fun detectClipboardLink(): String? = withContext(Dispatchers.Main) {
        runCatching {
            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            if (!clipboard.hasPrimaryClip()) return@runCatching null
            val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(appContext)?.toString()
                ?: return@runCatching null
            URL_REGEX.findAll(text)
                .map { it.value.trimEnd('.', ',', ')', ']', ';') }
                .firstOrNull { candidate ->
                    val lower = candidate.lowercase()
                    lower.contains(Regex(VIDEO_HOST_PATTERN)) ||
                        listOf(".mp4", ".webm", ".mov", ".m3u8").any { lower.substringBefore("?").endsWith(it) }
                }
        }.getOrNull()
    }

    private fun workName(id: String) = "download-$id"

    private fun enqueueWork(id: String, replace: Boolean) {
        // v1.0.5: trabalho EXPEDITED — começa na hora (antes podia esperar
        // o agendador do sistema e ficar "parado em 0" até o app ser
        // reaberto). Sem cota de expedited, roda como trabalho normal.
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf(DownloadWorker.KEY_DOWNLOAD_ID to id))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag("download")
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            workName(id),
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    private fun deleteTempFiles(id: String) {
        runCatching { File(appContext.cacheDir, "downloads/$id").deleteRecursively() }
    }

    /** Apaga o arquivo de saída (URI MediaStore/SAF ou caminho de arquivo). */
    private fun deleteOutputFile(filePath: String) {
        runCatching {
            if (filePath.startsWith("content://")) {
                appContext.contentResolver.delete(Uri.parse(filePath), null, null)
            } else {
                File(filePath).delete()
            }
        }
    }
}
