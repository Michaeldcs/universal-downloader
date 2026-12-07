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
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Extração do Vimeo via endpoints públicos (sem login e sem API key):
 *
 * 1. oEmbed (https://vimeo.com/api/oembed.json) — título, autor,
 *    miniatura, duração e id do vídeo.
 * 2. Config pública do player (https://player.vimeo.com/video/{id}/config)
 *    — arquivos progressivos (MP4 com áudio) e, quando só houver HLS,
 *    a URL da playlist mestre (baixada depois via FFmpeg).
 *
 * LIMITAÇÕES REAIS (não contornadas):
 * - O NewPipeExtractor 0.25.2 NÃO tem serviço Vimeo, por isso não é usado aqui.
 * - Vídeos privados, com senha, com download desativado ou protegidos por
 *   DRM não expõem arquivos progressivos: nesses casos retornamos Failure
 *   honesto em vez de inventar formatos.
 * - Os arquivos progressivos do Vimeo já incluem áudio; por isso
 *   [VideoInfo.audioFormats] fica vazio e a extração de MP3 é feita a
 *   partir do próprio vídeo com FFmpeg.
 */
class VimeoExtractor(private val client: OkHttpClient) : VideoExtractor {

    override fun supports(url: String): Boolean {
        val host = runCatching { java.net.URL(url).host.lowercase() }.getOrNull() ?: return false
        return host == "vimeo.com" || host.endsWith(".vimeo.com")
    }

    override suspend fun extract(url: String): ExtractionResult = withContext(Dispatchers.IO) {
        try {
            val oembed = fetchOembed(url)
                ?: return@withContext ExtractionResult.Failure(
                    "Vídeo do Vimeo não encontrado ou privado.",
                    platform = Platform.VIMEO
                )
            val videoId = oembed.optLong("video_id", 0L)
            val title = oembed.optString("title", "").takeIf { it.isNotBlank() } ?: "Vídeo do Vimeo"
            val author = oembed.optString("author_name", "")
            val thumbnail = oembed.optString("thumbnail_url", "").takeIf { it.isNotBlank() }
            val duration = oembed.optLong("duration", 0L).coerceAtLeast(0)

            val formats = if (videoId > 0) fetchProgressiveFormats(videoId) else emptyList()
            if (formats.isEmpty()) {
                return@withContext ExtractionResult.Failure(
                    "Este vídeo do Vimeo não disponibiliza arquivos para download. " +
                        "Ele pode ser privado, ter senha ou estar protegido por DRM.",
                    platform = Platform.VIMEO
                )
            }

            ExtractionResult.Success(
                VideoInfo(
                    url = url,
                    title = title,
                    author = author,
                    durationSeconds = duration,
                    thumbnailUrl = thumbnail,
                    platform = Platform.VIMEO,
                    videoFormats = formats,
                    audioFormats = emptyList() // o MP4 progressivo já tem áudio
                )
            )
        } catch (e: Exception) {
            ExtractionResult.Failure(
                "Não foi possível analisar este link do Vimeo. " +
                    "Verifique o link e a sua conexão e tente novamente.",
                platform = Platform.VIMEO
            )
        }
    }

    private fun fetchOembed(videoUrl: String): JSONObject? {
        val encoded = URLEncoder.encode(videoUrl, "UTF-8")
        val request = Request.Builder()
            .url("https://vimeo.com/api/oembed.json?url=$encoded")
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) return null
            val body = response.body?.string() ?: return null
            return JSONObject(body)
        }
    }

    /**
     * Lê a config pública do player e devolve os arquivos progressivos,
     * deduplicados por altura (fica o de maior qualidade). Se só houver HLS,
     * devolve um único formato com a playlist mestre (download via FFmpeg).
     */
    private fun fetchProgressiveFormats(videoId: Long): List<VideoFormat> {
        val request = Request.Builder()
            .url("https://player.vimeo.com/video/$videoId/config")
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://vimeo.com/")
            .build()
        val body = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body?.string() ?: return emptyList()
        }
        val files = JSONObject(body).optJSONObject("request")?.optJSONObject("files")
            ?: return emptyList()

        val byHeight = linkedMapOf<Int, VideoFormat>()
        val progressive = files.optJSONArray("progressive")
        if (progressive != null) {
            for (i in 0 until progressive.length()) {
                val file = progressive.optJSONObject(i) ?: continue
                val fileUrl = file.optString("url", "").takeIf { it.isNotBlank() } ?: continue
                val height = file.optInt("height", 0)
                if (height <= 0 || height > 2160) continue
                val mime = file.optString("mime", "video/mp4").takeIf { it.isNotBlank() } ?: "video/mp4"
                val size = file.optLong("size", 0L).takeIf { it > 0 }
                val format = VideoFormat(
                    qualityLabel = "${height}p",
                    height = height,
                    url = fileUrl,
                    mimeType = mime,
                    sizeBytes = size,
                    videoOnly = false,
                    fps = file.optInt("fps", 0).takeIf { it > 0 }
                )
                val existing = byHeight[height]
                if (existing == null || (size ?: 0L) > (existing.sizeBytes ?: 0L)) {
                    byHeight[height] = format
                }
            }
        }
        if (byHeight.isNotEmpty()) return byHeight.values.sortedBy { it.height }

        // Só HLS disponível: oferece a playlist mestre (o worker baixa via FFmpeg).
        val hlsUrl = files.optJSONObject("hls")?.let { hls ->
            hls.optString("url", "").takeIf { it.isNotBlank() }
                ?: hls.optJSONObject("cdns")?.let { cdns ->
                    cdns.keys().asSequence()
                        .mapNotNull { key -> cdns.optJSONObject(key)?.optString("url") }
                        .firstOrNull { it.isNotBlank() }
                }
        }
        if (!hlsUrl.isNullOrBlank()) {
            return listOf(
                VideoFormat(
                    qualityLabel = "Original",
                    height = 0,
                    url = hlsUrl,
                    mimeType = "application/x-mpegURL",
                    sizeBytes = null,
                    videoOnly = false
                )
            )
        }
        return emptyList()
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    }
}
