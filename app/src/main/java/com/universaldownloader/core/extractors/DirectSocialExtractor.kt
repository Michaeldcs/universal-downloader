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
import java.net.URL

/**
 * Extração DIRETA (HTTP + parsing) para X, Pinterest e Facebook — sem yt-dlp.
 *
 * O yt-dlp pode não estar operacional no aparelho (a inicialização do
 * [SocialExtractor] falha em alguns dispositivos); este extrator usa só
 * endpoints públicos e páginas públicas, com o [OkHttpClient] injetado:
 *
 * - **X / Twitter**: o ID do tweet é extraído da URL e o endpoint público
 *   de syndication (`cdn.syndication.twimg.com/tweet?id=<id>`, sem auth)
 *   devolve o JSON do tweet; o vídeo está em `video.variants` (mp4).
 *   A altura de cada variante é lida do caminho da URL (`/1280x720/`),
 *   nunca inventada. Sem variantes de vídeo → Failure com canFallback=true.
 * - **Pinterest**: GET na página do pin com User-Agent de navegador.
 *   Primeiro tenta as meta tags `og:video` / `og:video:secure_url`.
 *   Na prática o Pinterest serve a página do pin sem essas tags para
 *   pedidos anônimos, mas embute o JSON do vídeo na página (`videoList`
 *   com url/width/height/duration/thumbnail e o array `videoUrls`) — o
 *   parse usa esse JSON como segunda fonte, preferindo o mp4 progressivo
 *   (e a playlist HLS quando só ela existe, baixada depois via FFmpeg).
 *   Sem nenhuma URL de vídeo → Failure com canFallback=true.
 * - **Facebook**: GET na página com User-Agent de navegador e procura por
 *   `"playable_url"` (e `"playable_url_quality_hd"`) no HTML, fazendo o
 *   unescape dos escapes JSON (`\/`, `\uXXXX`). Se a página for de login
 *   (URL final com `/login`) ou não houver `playable_url` nem `og:video`,
 *   devolve Failure com needsLogin=true e canFallback=false — o yt-dlp sem
 *   cookies também não passaria do login.
 *
 * Regras de honestidade (iguais às dos outros extratores):
 * - Nunca contorna DRM, login ou bloqueio; nunca inventa formato.
 * - Duração 0 quando desconhecida; altura 0 ("Original") quando a fonte
 *   não informa a resolução sem baixar o arquivo.
 * - `extract()` nunca lança exceção: qualquer erro vira
 *   [ExtractionResult.Failure] (com canFallback=true quando fizer sentido
 *   tentar o yt-dlp depois).
 *
 * LIMITAÇÕES REAIS (não contornadas):
 * - O endpoint de syndication do X limita pedidos por IP (HTTP 429) e
 *   devolve 404 para alguns tweets existentes; nesses casos o erro é
 *   devolvido com canFallback=true para o yt-dlp tentar.
 * - O Facebook frequentemente responde 400 ou uma página vazia a pedidos
 *   sem cookies/sessão; nesse caso a falha é honesta (needsLogin ou
 *   canFallback), sem contorno.
 */
class DirectSocialExtractor(private val client: OkHttpClient) : VideoExtractor {

    private val shareLinkResolver = ShareLinkResolver(client)

    override fun supports(url: String): Boolean {
        val parsed = runCatching { URL(url) }.getOrNull() ?: return false
        val host = parsed.host.lowercase()
        val path = parsed.path.lowercase()
        return when {
            host == "x.com" || host.endsWith(".x.com") ||
                host == "twitter.com" || host.endsWith(".twitter.com") -> true
            host == "pinterest.com" || host.endsWith(".pinterest.com") -> path.startsWith("/pin/")
            host == "pin.it" || host.endsWith(".pin.it") -> true
            host == "facebook.com" || host.endsWith(".facebook.com") ||
                host == "fb.watch" || host.endsWith(".fb.watch") -> true
            else -> false
        }
    }

    override suspend fun extract(url: String): ExtractionResult = withContext(Dispatchers.IO) {
        try {
            val resolved = shareLinkResolver.resolve(url.trim())
            when (platformOf(resolved)) {
                Platform.X -> extractX(resolved)
                Platform.FACEBOOK -> extractFacebook(resolved)
                else -> extractPinterest(resolved)
            }
        } catch (e: Exception) {
            ExtractionResult.Failure(
                "Não foi possível analisar este link. " +
                    "Verifique o link e a sua conexão e tente novamente.",
                canFallback = true
            )
        }
    }

    // ---------------------------------------------------------------- X ---

    private fun extractX(url: String): ExtractionResult {
        val tweetId = extractTweetId(url)
            ?: return ExtractionResult.Failure(
                "Não foi possível identificar o tweet neste link.",
                platform = Platform.X,
                canFallback = true
            )
        val page = fetchPage("$SYNDICATION_URL$tweetId", MAX_JSON_BYTES)
            ?: return ExtractionResult.Failure(
                "Não foi possível acessar o X. " +
                    "Verifique a sua conexão e tente novamente.",
                platform = Platform.X,
                canFallback = true
            )
        when (page.code) {
            404 -> return ExtractionResult.Failure(
                "Tweet não encontrado. Ele pode ter sido apagado ou ser privado.",
                platform = Platform.X,
                canFallback = true
            )
            429 -> return ExtractionResult.Failure(
                "O X limitou temporariamente os pedidos (erro 429). " +
                    "Tente novamente em alguns minutos.",
                platform = Platform.X,
                canFallback = true
            )
            !in 200..299 -> return ExtractionResult.Failure(
                "O X respondeu com erro HTTP ${page.code} ao buscar este tweet.",
                platform = Platform.X,
                canFallback = true
            )
        }
        val data = page.body?.let { parseXSyndication(it) }
        if (data == null || data.formats.isEmpty()) {
            return ExtractionResult.Failure(
                "Este tweet não tem vídeo público para baixar.",
                platform = Platform.X,
                canFallback = true
            )
        }
        return ExtractionResult.Success(
            VideoInfo(
                url = url,
                title = data.title,
                author = data.author,
                durationSeconds = data.durationSeconds,
                thumbnailUrl = data.thumbnailUrl,
                platform = Platform.X,
                videoFormats = data.formats,
                audioFormats = emptyList() // o MP4 progressivo do X já tem áudio
            )
        )
    }

    // ---------------------------------------------------------- Pinterest ---

    private fun extractPinterest(url: String): ExtractionResult {
        val page = fetchPage(url)
            ?: return ExtractionResult.Failure(
                "Não foi possível acessar o Pinterest. " +
                    "Verifique a sua conexão e tente novamente.",
                platform = Platform.PINTEREST,
                canFallback = true
            )
        if (page.code !in 200..299) {
            return ExtractionResult.Failure(
                "O Pinterest respondeu com erro HTTP ${page.code} ao abrir este pin.",
                platform = Platform.PINTEREST,
                canFallback = true
            )
        }
        val data = (page.body ?: "").let { parsePinterestHtml(it) }
            ?: return ExtractionResult.Failure(
                "Não foi possível encontrar o vídeo neste pin do Pinterest. " +
                    "Ele pode ser apenas uma imagem, exigir login ou ter sido removido.",
                platform = Platform.PINTEREST,
                canFallback = true
            )
        val (label, height) =
            if (data.height > 0) "${data.height}p" to data.height else "Original" to 0
        return ExtractionResult.Success(
            VideoInfo(
                url = page.finalUrl,
                title = data.title ?: "Vídeo do Pinterest",
                author = "",
                durationSeconds = data.durationSeconds,
                thumbnailUrl = data.thumbnailUrl,
                platform = Platform.PINTEREST,
                videoFormats = listOf(
                    VideoFormat(
                        qualityLabel = label,
                        height = height,
                        url = data.videoUrl,
                        mimeType = data.mimeType,
                        sizeBytes = null,
                        videoOnly = false
                    )
                ),
                audioFormats = emptyList()
            )
        )
    }

    // ---------------------------------------------------------- Facebook ---

    private fun extractFacebook(url: String): ExtractionResult {
        val page = fetchPage(url)
            ?: return ExtractionResult.Failure(
                "Não foi possível acessar o Facebook. " +
                    "Verifique a sua conexão e tente novamente.",
                platform = Platform.FACEBOOK,
                canFallback = true
            )
        if (page.code !in 200..299) {
            return ExtractionResult.Failure(
                "O Facebook respondeu com erro HTTP ${page.code} ao abrir este vídeo.",
                platform = Platform.FACEBOOK,
                canFallback = true
            )
        }
        val body = page.body ?: ""
        val data = parseFacebookHtml(body)
        if (data == null || page.finalUrl.contains("/login")) {
            return ExtractionResult.Failure(
                "Este conteúdo pode exigir que você conecte sua conta para continuar.",
                needsLogin = true,
                platform = Platform.FACEBOOK,
                canFallback = false
            )
        }
        return ExtractionResult.Success(
            VideoInfo(
                url = page.finalUrl,
                title = data.title ?: "Vídeo do Facebook",
                author = "",
                durationSeconds = 0, // desconhecida sem baixar o arquivo
                thumbnailUrl = data.thumbnailUrl,
                platform = Platform.FACEBOOK,
                videoFormats = listOf(
                    VideoFormat(
                        qualityLabel = "Original",
                        height = 0, // altura real desconhecida (só com probe do arquivo)
                        url = data.videoUrl,
                        mimeType = "video/mp4",
                        sizeBytes = null,
                        videoOnly = false
                    )
                ),
                audioFormats = emptyList()
            )
        )
    }

    // ------------------------------------------------------------- Rede ---

    private fun platformOf(url: String): Platform {
        val host = runCatching { URL(url).host.lowercase() }.getOrNull() ?: return Platform.UNKNOWN
        return when {
            host == "x.com" || host.endsWith(".x.com") ||
                host == "twitter.com" || host.endsWith(".twitter.com") -> Platform.X
            host == "facebook.com" || host.endsWith(".facebook.com") ||
                host == "fb.watch" || host.endsWith(".fb.watch") -> Platform.FACEBOOK
            else -> Platform.PINTEREST // Pinterest
        }
    }

    /**
     * GET com User-Agent de navegador. Devolve null só em falha de rede;
     * o HTTP não-2xx vem no [PageFetch.code] para a mensagem ser honesta.
     * O corpo é lido até [maxBytes] (a página do Facebook é grande).
     */
    private fun fetchPage(url: String, maxBytes: Long = MAX_HTML_BYTES): PageFetch? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                // Lê no MÁXIMO maxBytes sem lançar EOFException: o
                // `readByteArray(n)` do Okio exige EXATAMENTE n bytes e
                // estoura EOFException quando a página é menor que o teto
                // (quase sempre) — esse era o bug que fazia TODA extração
                // direta falhar com "Não foi possível acessar".
                val bytes = response.body?.source()?.use { src ->
                    val sink = okio.Buffer()
                    var remaining = maxBytes
                    while (remaining > 0) {
                        val read = src.read(sink, minOf(32 * 1024L, remaining))
                        if (read == -1L) break
                        remaining -= read
                    }
                    sink.readByteArray()
                }
                val text = bytes?.let { String(it, Charsets.UTF_8) }
                PageFetch(response.request.url.toString(), response.code, text)
            }
        } catch (e: Exception) {
            null
        }
    }

    private data class PageFetch(val finalUrl: String, val code: Int, val body: String?)

    companion object {
        private const val SYNDICATION_URL = "https://cdn.syndication.twimg.com/tweet?id="
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
        private const val MAX_HTML_BYTES = 4L * 1024 * 1024 // 4 MB bastam p/ og tags e playable_url
        private const val MAX_JSON_BYTES = 1L * 1024 * 1024 // o JSON de syndication é pequeno

        // -------------------------------------------- parsing puro (testável) ---

        /** Dados do vídeo de um tweet (JSON de syndication). Null = sem objeto `video`. */
        internal data class XVideoData(
            val title: String,
            val author: String,
            val thumbnailUrl: String?,
            val durationSeconds: Long,
            val formats: List<VideoFormat>
        )

        /** Extrai o ID numérico do tweet de URLs /status/<id> (inclui /i/status/). */
        internal fun extractTweetId(url: String): String? =
            Regex("/status(?:es)?/(\\d+)").find(url)?.groupValues?.getOrNull(1)

        /**
         * Parse do JSON de syndication do X. Usa extração direcionada
         * (regex + scan com contagem de chaves/colchetes) em vez de
         * org.json, para o parse ser testável na JVM sem o android.jar.
         * Variantes que não são `video/mp4` (ex.: playlist HLS) são
         * ignoradas; a altura vem do caminho da URL (`/1280x720/`).
         */
        internal fun parseXSyndication(json: String): XVideoData? {
            val videoObj = jsonObjectAfter(json, "video") ?: return null
            val variantsArray = jsonArrayAfter(videoObj, "variants") ?: ""
            val byHeight = linkedMapOf<Int, VideoFormat>()
            val bitrateByHeight = mutableMapOf<Int, Long>()
            for (variant in splitTopLevelObjects(variantsArray)) {
                if (jsonStringAfter(variant, "content_type") != "video/mp4") continue
                val videoUrl = jsonStringAfter(variant, "url")?.takeIf { it.isNotBlank() } ?: continue
                val height = heightFromTwimgUrl(videoUrl) ?: continue
                val bitrate = jsonLongAfter(variant, "bitrate") ?: 0L
                val format = VideoFormat(
                    qualityLabel = "${height}p",
                    height = height,
                    url = videoUrl,
                    mimeType = "video/mp4",
                    sizeBytes = null,
                    videoOnly = false
                )
                // Mesma altura em dois bitrates: fica o de maior bitrate.
                if (byHeight[height] == null || bitrate > (bitrateByHeight[height] ?: 0L)) {
                    byHeight[height] = format
                    bitrateByHeight[height] = bitrate
                }
            }
            val poster = jsonStringAfter(videoObj, "poster")?.takeIf { it.isNotBlank() }
            val durationMs = jsonLongAfter(videoObj, "duration_ms") ?: 0L
            val text = jsonStringAfter(json, "text")?.trim()?.takeIf { it.isNotBlank() }
                ?: "Vídeo do X"
            val author = authorFromSyndication(json)
            return XVideoData(
                title = text,
                author = author,
                thumbnailUrl = poster,
                durationSeconds = (durationMs / 1000).coerceAtLeast(0),
                formats = byHeight.values.sortedBy { it.height }
            )
        }

        private fun authorFromSyndication(json: String): String {
            val userStart = Regex("\"user\"\\s*:\\s*\\{").find(json)?.range?.last ?: return ""
            val window = json.substring(userStart, minOf(json.length, userStart + 3000))
            val name = jsonStringAfter(window, "name")?.takeIf { it.isNotBlank() }
            val screenName = jsonStringAfter(window, "screen_name")?.takeIf { it.isNotBlank() }
            return listOfNotNull(name, screenName?.let { "@$it" }).joinToString(" ")
        }

        /** Altura lida do caminho da URL do vídeo do X (`/1280x720/` → 720). */
        internal fun heightFromTwimgUrl(url: String): Int? {
            val match = Regex("/(\\d+)x(\\d+)/").find(url) ?: return null
            val height = match.groupValues[2].toIntOrNull() ?: return null
            return height.takeIf { it in 1..2160 }
        }

        /** Dados do vídeo de um pin do Pinterest. */
        internal data class PinterestData(
            val videoUrl: String,
            val height: Int,
            val mimeType: String,
            val title: String?,
            val thumbnailUrl: String?,
            val durationSeconds: Long
        )

        /**
         * Parse da página do pin. Ordem: 1) meta tags `og:video` /
         * `og:video:secure_url`; 2) o JSON `videoList` embutido na página
         * (url/width/height/duration/thumbnail por qualidade); 3) o JSON
         * `video_list` (formato atual da página, desde ~dez/2026:
         * `"video_list":{"V_720P":{"url": "...mp4", ...}}`); 4) o array
         * `videoUrls`. Null = nenhuma URL de vídeo encontrada.
         */
        internal fun parsePinterestHtml(html: String): PinterestData? {
            val title = metaContent(html, "og:title")?.let { cleanPinterestTitle(it) }
                ?: titleTagContent(html)?.let { cleanPinterestTitle(it) }
            val ogImage = metaContent(html, "og:image")
            val ogVideo = metaContent(html, "og:video:secure_url")
                ?: metaContent(html, "og:video")
            if (ogVideo != null) {
                return PinterestData(
                    videoUrl = ogVideo,
                    height = 0, // altura desconhecida sem baixar
                    mimeType = "video/mp4",
                    title = title,
                    thumbnailUrl = ogImage,
                    durationSeconds = 0
                )
            }
            parsePinterestVideoList(html)?.let { data ->
                return data.copy(
                    title = data.title ?: title,
                    thumbnailUrl = data.thumbnailUrl ?: ogImage
                )
            }
            parsePinterestVideoListSnake(html)?.let { data ->
                return data.copy(
                    title = data.title ?: title,
                    thumbnailUrl = data.thumbnailUrl ?: ogImage
                )
            }
            parsePinterestVideoUrls(html)?.let { data ->
                return data.copy(
                    title = data.title ?: title,
                    thumbnailUrl = data.thumbnailUrl ?: ogImage
                )
            }
            return null
        }

        /** Título do pin: a parte antes de " | " (o resto são interesses relacionados). */
        internal fun cleanPinterestTitle(raw: String): String =
            raw.substringBefore(" | ").trim().takeIf { it.isNotBlank() } ?: raw.trim()

        private fun titleTagContent(html: String): String? {
            val match = Regex("<title>([^<]*)</title>", RegexOption.IGNORE_CASE).find(html)
                ?: return null
            return htmlUnescape(match.groupValues[1].trim()).takeIf { it.isNotBlank() }
        }

        /**
         * O JSON `"videoList":{"v720P":{"url": "...mp4", "width": 720,
         * "height": 900, "duration": 25900, "thumbnail": "..."}, ...}`.
         * Prefere o mp4 progressivo de maior altura; sem mp4, a playlist
         * HLS (baixada depois via FFmpeg, como no VimeoExtractor).
         */
        internal fun parsePinterestVideoList(html: String): PinterestData? {
            val videoList = jsonObjectAfter(html, "videoList") ?: return null
            val detailRegex =
                Regex("\"v[A-Za-z0-9_]+\"\\s*:\\s*\\{\\s*\"__typename\"\\s*:\\s*\"VideoDetail\"[^}]*\\}")
            var bestMp4: PinterestData? = null
            var bestHls: PinterestData? = null
            for (match in detailRegex.findAll(videoList)) {
                val detail = match.value
                val videoUrl = jsonStringAfter(detail, "url")?.takeIf { it.isNotBlank() } ?: continue
                val height = jsonLongAfter(detail, "height")?.toInt() ?: 0
                val durationMs = jsonLongAfter(detail, "duration") ?: 0L
                val thumbnail = jsonStringAfter(detail, "thumbnail")?.takeIf { it.isNotBlank() }
                val data = PinterestData(
                    videoUrl = videoUrl,
                    height = height.takeIf { it in 1..2160 } ?: 0,
                    mimeType = if (videoUrl.endsWith(".m3u8")) "application/x-mpegURL" else "video/mp4",
                    title = null,
                    thumbnailUrl = thumbnail,
                    durationSeconds = (durationMs / 1000).coerceAtLeast(0)
                )
                if (videoUrl.endsWith(".mp4")) {
                    if (bestMp4 == null || data.height > bestMp4.height) bestMp4 = data
                } else if (videoUrl.endsWith(".m3u8")) {
                    if (bestHls == null || data.height > bestHls.height) bestHls = data
                }
            }
            return bestMp4 ?: bestHls
        }

        /**
         * O JSON `"video_list"` (formato ATUAL da página do pin, verificado
         * em 2026-12-06): `"video_list":{"V_720P":{"url": "...mp4",
         * "width": 720, "height": 900, "duration": 25900,
         * "thumbnail": "..."}, "V_HLSV4":{"url": "...m3u8", ...}}`.
         * O formato antigo (`videoList` com `__typename: VideoDetail`)
         * não aparece mais na página — por isso o parse dele ficou para
         * trás. Prefere o mp4 progressivo de maior altura; sem mp4, a
         * playlist HLS (baixada depois via FFmpeg, como no VimeoExtractor).
         */
        internal fun parsePinterestVideoListSnake(html: String): PinterestData? {
            val videoList = jsonObjectAfter(html, "video_list") ?: return null
            var bestMp4: PinterestData? = null
            var bestHls: PinterestData? = null
            for (entry in splitTopLevelObjects(videoList)) {
                val videoUrl = jsonStringAfter(entry, "url")?.takeIf { it.isNotBlank() } ?: continue
                val height = jsonLongAfter(entry, "height")?.toInt() ?: 0
                val durationMs = jsonLongAfter(entry, "duration") ?: 0L
                val thumbnail = jsonStringAfter(entry, "thumbnail")?.takeIf { it.isNotBlank() }
                val data = PinterestData(
                    videoUrl = videoUrl,
                    height = height.takeIf { it in 1..2160 } ?: 0,
                    mimeType = if (videoUrl.endsWith(".m3u8")) "application/x-mpegURL" else "video/mp4",
                    title = null,
                    thumbnailUrl = thumbnail,
                    durationSeconds = (durationMs / 1000).coerceAtLeast(0)
                )
                if (videoUrl.endsWith(".mp4")) {
                    if (bestMp4 == null || data.height > bestMp4.height) bestMp4 = data
                } else if (videoUrl.endsWith(".m3u8")) {
                    if (bestHls == null || data.height > bestHls.height) bestHls = data
                }
            }
            return bestMp4 ?: bestHls
        }

        /** O array `"videoUrls":["...m3u8", ".../720p/....mp4", ...]`. */
        internal fun parsePinterestVideoUrls(html: String): PinterestData? {
            val array = jsonArrayAfter(html, "videoUrls") ?: return null
            val urls = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(array)
                .map { unescapeJsonString(it.groupValues[1]) }
                .filter { it.startsWith("http") }
                .toList()
            var bestMp4: PinterestData? = null
            var bestHls: PinterestData? = null
            for (videoUrl in urls) {
                val height = Regex("/(\\d+)p/").find(videoUrl)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?.takeIf { it in 1..2160 } ?: 0
                val data = PinterestData(
                    videoUrl = videoUrl,
                    height = height,
                    mimeType = if (videoUrl.endsWith(".m3u8")) "application/x-mpegURL" else "video/mp4",
                    title = null,
                    thumbnailUrl = null,
                    durationSeconds = 0
                )
                if (videoUrl.endsWith(".mp4")) {
                    if (bestMp4 == null || data.height > bestMp4.height) bestMp4 = data
                } else if (videoUrl.endsWith(".m3u8")) {
                    if (bestHls == null) bestHls = data
                }
            }
            return bestMp4 ?: bestHls
        }

        /** Dados do vídeo de uma página do Facebook. */
        internal data class FacebookData(
            val videoUrl: String,
            val title: String?,
            val thumbnailUrl: String?
        )

        /**
         * Parse da página do Facebook: `"playable_url_quality_hd"` (HD),
         * senão `"playable_url"` (SD), senão `og:video`. As URLs vêm com
         * escapes JSON (`\/`, `\uXXXX`) — o unescape é feito aqui.
         * Null = nenhum URL de vídeo na página.
         */
        internal fun parseFacebookHtml(html: String): FacebookData? {
            val hd = jsonStringAfter(html, "playable_url_quality_hd")?.takeIf { it.isNotBlank() }
            val sd = jsonStringAfter(html, "playable_url")?.takeIf { it.isNotBlank() }
            val og = metaContent(html, "og:video:secure_url") ?: metaContent(html, "og:video")
            val videoUrl = hd ?: sd ?: og ?: return null
            val title = metaContent(html, "og:title")
                ?.substringBefore(" | ")?.trim()?.takeIf { it.isNotBlank() }
            val thumbnail = metaContent(html, "og:image")
            return FacebookData(videoUrl = videoUrl, title = title, thumbnailUrl = thumbnail)
        }

        // ------------------------------------------- helpers de JSON/HTML ---

        /** Conteúdo de `<meta property="..." content="...">` (qualquer ordem dos atributos). */
        internal fun metaContent(html: String, property: String): String? {
            val prop = Regex.escape(property)
            val propertyFirst =
                Regex("<meta[^>]*property=[\"']$prop[\"'][^>]*content=[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
            propertyFirst.find(html)?.let { return htmlUnescape(it.groupValues[1]) }
            val contentFirst =
                Regex("<meta[^>]*content=[\"']([^\"']*)[\"'][^>]*property=[\"']$prop[\"']", RegexOption.IGNORE_CASE)
            contentFirst.find(html)?.let { return htmlUnescape(it.groupValues[1]) }
            return null
        }

        /** `"key": "..."` (com escapes JSON) ou null. */
        internal fun jsonStringAfter(text: String, key: String): String? {
            val regex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
            val match = regex.find(text) ?: return null
            return unescapeJsonString(match.groupValues[1])
        }

        /** `"key": 123` ou null. */
        internal fun jsonLongAfter(text: String, key: String): Long? {
            val regex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)")
            return regex.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()
        }

        /** O objeto `"key": {...}` (com as chaves, balanceado) ou null. */
        internal fun jsonObjectAfter(text: String, key: String): String? =
            jsonValueAfter(text, key, '{', '}')

        /** O array `"key": [...]` (com os colchetes, balanceado) ou null. */
        internal fun jsonArrayAfter(text: String, key: String): String? =
            jsonValueAfter(text, key, '[', ']')

        private fun jsonValueAfter(text: String, key: String, open: Char, close: Char): String? {
            val keyMatch = Regex("\"${Regex.escape(key)}\"\\s*:").find(text) ?: return null
            var i = keyMatch.range.last + 1
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length || text[i] != open) return null
            return balancedSubstring(text, i, open, close)
        }

        /** Substring do [open] em [start] até o [close] correspondente (ignora chaves dentro de strings). */
        internal fun balancedSubstring(text: String, start: Int, open: Char, close: Char): String? {
            var depth = 0
            var inString = false
            var escaped = false
            var i = start
            while (i < text.length) {
                val c = text[i]
                if (inString) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') inString = false
                } else {
                    when (c) {
                        '"' -> inString = true
                        open -> depth++
                        close -> {
                            depth--
                            if (depth == 0) return text.substring(start, i + 1)
                        }
                    }
                }
                i++
            }
            return null
        }

        /** Os objetos `{...}` de primeiro nível dentro do array (inclui os colchetes). */
        internal fun splitTopLevelObjects(arrayText: String): List<String> {
            val result = mutableListOf<String>()
            var i = 0
            while (i < arrayText.length) {
                if (arrayText[i] == '{') {
                    val obj = balancedSubstring(arrayText, i, '{', '}') ?: break
                    result.add(obj)
                    i += obj.length
                } else {
                    i++
                }
            }
            return result
        }

        /** Desfaz os escapes de uma string JSON (`\/`, `\"`, `\\`, `\n`, `\uXXXX`...). */
        internal fun unescapeJsonString(raw: String): String {
            if (!raw.contains('\\')) return raw
            val out = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                if (c != '\\' || i + 1 >= raw.length) {
                    out.append(c)
                    i++
                    continue
                }
                when (val n = raw[i + 1]) {
                    'n' -> {
                        out.append('\n')
                        i += 2
                    }
                    'r' -> {
                        out.append('\r')
                        i += 2
                    }
                    't' -> {
                        out.append('\t')
                        i += 2
                    }
                    'b' -> {
                        out.append('\b')
                        i += 2
                    }
                    'f' -> {
                        out.append('\u000C')
                        i += 2
                    }
                    '/' -> {
                        out.append('/')
                        i += 2
                    }
                    '\\' -> {
                        out.append('\\')
                        i += 2
                    }
                    '"' -> {
                        out.append('"')
                        i += 2
                    }
                    'u' -> {
                        val hex = if (i + 5 < raw.length) raw.substring(i + 2, i + 6) else ""
                        val code = hex.toIntOrNull(16)
                        if (code != null) {
                            out.append(code.toChar())
                            i += 6
                        } else {
                            out.append(c)
                            i++
                        }
                    }
                    else -> {
                        out.append(n)
                        i += 2
                    }
                }
            }
            return out.toString()
        }

        /** Desfaz as entidades HTML mais comuns em atributos (`&amp;`, `&quot;`, `&#39;`...). */
        internal fun htmlUnescape(raw: String): String {
            var text = raw
            text = text.replace(Regex("&#(\\d+);")) {
                it.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: it.value
            }
            text = text.replace(Regex("&#x([0-9a-fA-F]+);")) {
                it.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: it.value
            }
            text = text.replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
                .replace("&lt;", "<").replace("&gt;", ">")
            // &amp; por último, para não desfazer duas vezes (`&amp;lt;` → `&lt;`, não `<`).
            return text.replace("&amp;", "&")
        }
    }
}
