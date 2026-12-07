package com.universaldownloader.core.extractors

import com.universaldownloader.core.VideoExtractor
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform
import com.universaldownloader.core.model.VideoFormat
import com.universaldownloader.core.model.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder

/**
 * Links diretos de mídia (.mp4 / .webm / .mov / .m3u8).
 *
 * Valida a URL com HEAD (com fallback para GET com Range, pois alguns
 * servidores rejeitam HEAD) e só oferece o que o servidor realmente serve:
 * content-type de vídeo e tamanho informado pelo servidor.
 *
 * - Arquivo progressivo (.mp4/.webm/.mov): um único formato. A altura real
 *   não é conhecida sem baixar o arquivo, então o rótulo é "Original".
 * - Playlist HLS (.m3u8): a playlist mestre é lida e a maior variante
 *   (RESOLUTION) vira o formato oferecido. O download de HLS é feito pelo
 *   FFmpeg ([com.universaldownloader.core.download.FfmpegProcessor.downloadHls]),
 *   que baixa os segmentos e remuxa para MP4 — baixar a .m3u8 crua pelo
 *   OkHttp só salvaria o texto da playlist, por isso nunca é oferecida
 *   como download direto.
 */
class DirectExtractor(private val client: OkHttpClient) : VideoExtractor {

    companion object {
        private val DIRECT_EXTENSIONS = listOf(".mp4", ".webm", ".mov", ".m3u8")
        private const val MAX_PLAYLIST_BYTES = 512 * 1024L // 512 KB bastam para a mestre
    }

    override fun supports(url: String): Boolean {
        val path = runCatching { java.net.URL(url).path.lowercase() }.getOrNull() ?: return false
        return DIRECT_EXTENSIONS.any { path.endsWith(it) }
    }

    override suspend fun extract(url: String): ExtractionResult = withContext(Dispatchers.IO) {
        val cleanUrl = url.substringBefore("#")
        val isHls = cleanUrl.substringBefore("?").lowercase().endsWith(".m3u8")
        try {
            if (isHls) {
                extractHls(cleanUrl)
            } else {
                extractProgressive(cleanUrl)
            }
        } catch (e: Exception) {
            ExtractionResult.Failure(
                "Não foi possível acessar este link direto. " +
                    "Verifique o link e a sua conexão e tente novamente.",
                platform = Platform.DIRECT
            )
        }
    }

    private fun extractProgressive(url: String): ExtractionResult {
        val head = probe(url) ?: return ExtractionResult.Failure(
            "O servidor não respondeu a este link direto.",
            platform = Platform.DIRECT
        )
        val contentType = head.contentType ?: ""
        val extension = url.substringBefore("?").substringAfterLast('.', "").lowercase()
        if (!contentType.startsWith("video/") && contentType != "application/octet-stream") {
            return ExtractionResult.Failure(
                "Este link não aponta para um arquivo de vídeo (o servidor respondeu \"$contentType\").",
                platform = Platform.DIRECT
            )
        }
        val mime = if (contentType.startsWith("video/")) contentType else "video/$extension"
        val title = url.substringBefore("?")
            .substringAfterLast('/')
            .let { URLDecoder.decode(it, "UTF-8") }
            .substringBeforeLast('.')
            .takeIf { it.isNotBlank() } ?: "Vídeo"
        return ExtractionResult.Success(
            VideoInfo(
                url = url,
                title = title,
                author = "",
                durationSeconds = 0, // desconhecida sem baixar o arquivo
                thumbnailUrl = null,
                platform = Platform.DIRECT,
                videoFormats = listOf(
                    VideoFormat(
                        qualityLabel = "Original",
                        height = 0, // altura real desconhecida (só com probe do arquivo)
                        url = url,
                        mimeType = mime,
                        sizeBytes = head.contentLength,
                        videoOnly = false
                    )
                ),
                audioFormats = emptyList()
            )
        )
    }

    private fun extractHls(url: String): ExtractionResult {
        val playlist = fetchText(url, MAX_PLAYLIST_BYTES)
            ?: return ExtractionResult.Failure(
                "Não foi possível ler a playlist deste stream (HLS).",
                platform = Platform.DIRECT
            )
        if (!playlist.contains("#EXTM3U")) {
            return ExtractionResult.Failure(
                "Este link .m3u8 não é uma playlist HLS válida.",
                platform = Platform.DIRECT
            )
        }
        // Maior RESOLUTION entre as variantes da playlist mestre.
        val maxHeight = Regex("RESOLUTION=\\d+x(\\d+)")
            .findAll(playlist)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .filter { it in 1..2160 }
            .maxOrNull()
        val (label, height) = if (maxHeight != null) "${maxHeight}p" to maxHeight else "Original" to 0
        val title = url.substringBefore("?")
            .substringAfterLast('/')
            .let { URLDecoder.decode(it, "UTF-8") }
            .substringBeforeLast('.')
            .takeIf { it.isNotBlank() } ?: "Stream ao vivo"
        return ExtractionResult.Success(
            VideoInfo(
                url = url,
                title = title,
                author = "",
                durationSeconds = 0, // duração desconhecida (stream HLS)
                thumbnailUrl = null,
                platform = Platform.DIRECT,
                videoFormats = listOf(
                    VideoFormat(
                        qualityLabel = label,
                        height = height,
                        url = url,
                        mimeType = "application/x-mpegURL",
                        sizeBytes = null, // HLS não tem tamanho total conhecido
                        videoOnly = false
                    )
                ),
                audioFormats = emptyList()
            )
        )
    }

    /** HEAD; se o servidor recusar, tenta GET com Range bytes=0-0. */
    private fun probe(url: String): HeadResult? {
        val headRequest = Request.Builder().url(url).head().build()
        client.newCall(headRequest).execute().use { response ->
            if (response.isSuccessful) {
                return HeadResult(
                    contentType = response.header("Content-Type") ?: "",
                    contentLength = response.header("Content-Length")?.toLongOrNull()
                )
            }
        }
        val rangeRequest = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-0")
            .build()
        client.newCall(rangeRequest).execute().use { response ->
            if (response.isSuccessful || response.code == 206) {
                val total = response.header("Content-Range")
                    ?.substringAfter('/')
                    ?.toLongOrNull()
                    ?: response.header("Content-Length")?.toLongOrNull()
                return HeadResult(
                    contentType = response.header("Content-Type") ?: "",
                    contentLength = total
                )
            }
        }
        return null
    }

    private fun fetchText(url: String, maxBytes: Long): String? {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val bytes = response.body?.bytes() ?: return null
            val text = bytes.copyOf(minOf(bytes.size.toLong(), maxBytes).toInt())
            return String(text, Charsets.UTF_8)
        }
    }

    private data class HeadResult(val contentType: String, val contentLength: Long?)
}
