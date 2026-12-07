package com.universaldownloader.core.extractors

import com.universaldownloader.core.VideoExtractor
import com.universaldownloader.core.model.AudioFormat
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

    /**
     * v1.0.5 — Facebook reescrito. O que impedia QUALQUER link de baixar:
     * 1. Pedido com User-Agent de CELULAR: o Facebook manda para o
     *    m.facebook.com, cuja página não tem as chaves de vídeo; e sem os
     *    cabeçalhos de navegação (Accept/Sec-Fetch-*) ele responde 400 ou
     *    página vazia. Agora: User-Agent de Chrome desktop + cabeçalhos de
     *    navegação completos ([facebookHeaders]).
     * 2. As chaves mudaram: hoje o vídeo vem em `browser_native_hd_url` /
     *    `browser_native_sd_url`, em `progressive_urls` e no manifesto DASH
     *    (`manifest_xml`/`dash_manifest`, com 720p/1080p separados). Só
     *    `playable_url` (formato antigo) era procurado.
     * 3. Quando não achava nada, devolvia "precisa de login" com
     *    canFallback=false — o yt-dlp NUNCA era tentado. Agora a falha deixa
     *    o yt-dlp tentar (canFallback=true).
     * 4. Links facebook.com/share/... às vezes caem na página de login com
     *    `?next=<url real>`: a URL real é recuperada do `next`.
     */
    private fun extractFacebook(url: String): ExtractionResult {
        val target = normalizeFacebookUrl(url)
        val page = fetchPage(target, headers = facebookHeaders())
            ?: return ExtractionResult.Failure(
                "Não foi possível acessar o Facebook. " +
                    "Verifique a sua conexão e tente novamente.",
                platform = Platform.FACEBOOK,
                canFallback = true,
                canRetry = true
            )
        // Caiu no login com ?next=<post>: tenta a URL real direto.
        val nextUrl = facebookLoginNext(page.finalUrl)
        val effective = if (nextUrl != null && nextUrl != target) {
            fetchPage(normalizeFacebookUrl(nextUrl), headers = facebookHeaders()) ?: page
        } else {
            page
        }
        if (effective.code !in 200..299) {
            return ExtractionResult.Failure(
                "O Facebook respondeu com erro HTTP ${effective.code} ao abrir este vídeo.",
                platform = Platform.FACEBOOK,
                canFallback = true,
                canRetry = true
            )
        }
        var body = effective.body ?: ""
        var finalUrl = effective.finalUrl
        var data = parseFacebookHtml(body, facebookVideoId(finalUrl) ?: facebookVideoId(target))
        // Página intermediária (ex.: /share/ sem redirecionar): segue o
        // og:url / canonical, que aponta para o post real.
        if (data == null) {
            val canonical = metaContent(body, "og:url") ?: canonicalLink(body)
            if (canonical != null && canonical != finalUrl && isFacebookUrl(canonical)) {
                fetchPage(normalizeFacebookUrl(canonical), headers = facebookHeaders())
                    ?.takeIf { it.code in 200..299 }
                    ?.let { second ->
                        body = second.body ?: ""
                        finalUrl = second.finalUrl
                        data = parseFacebookHtml(body, facebookVideoId(finalUrl) ?: facebookVideoId(canonical))
                    }
            }
        }
        val parsed = data
        if (parsed == null) {
            val onLogin = finalUrl.contains("/login") || finalUrl.contains("checkpoint")
            return ExtractionResult.Failure(
                if (onLogin) {
                    "O Facebook pediu login para mostrar este vídeo. Ele pode ser privado " +
                        "ou de um grupo fechado — o app só baixa vídeos públicos, sem login."
                } else {
                    "Não encontrei o vídeo nesta página do Facebook. Confira se o link é de " +
                        "um vídeo/reel público e tente novamente."
                },
                needsLogin = onLogin,
                platform = Platform.FACEBOOK,
                // O yt-dlp ainda pode conseguir: nunca é falha definitiva aqui.
                canFallback = true,
                canRetry = true
            )
        }
        return ExtractionResult.Success(
            VideoInfo(
                url = finalUrl.takeIf { isFacebookUrl(it) && !it.contains("/login") } ?: target,
                title = parsed.title ?: "Vídeo do Facebook",
                author = "",
                durationSeconds = parsed.durationSeconds,
                thumbnailUrl = parsed.thumbnailUrl,
                platform = Platform.FACEBOOK,
                videoFormats = parsed.formats,
                audioFormats = parsed.audioFormats
            )
        )
    }

    private fun isFacebookUrl(url: String): Boolean {
        val host = runCatching { URL(url).host.lowercase() }.getOrNull() ?: return false
        return host == "facebook.com" || host.endsWith(".facebook.com") ||
            host == "fb.watch" || host.endsWith(".fb.watch")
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
    private fun fetchPage(
        url: String,
        maxBytes: Long = MAX_HTML_BYTES,
        headers: Map<String, String> = mapOf("User-Agent" to USER_AGENT)
    ): PageFetch? {
        val builder = Request.Builder().url(url).get()
        for ((name, value) in headers) builder.header(name, value)
        val request = builder.build()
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
        /** Chrome desktop — o Facebook só entrega o JSON do vídeo na versão desktop. */
        internal const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
        // v1.0.5: a página de vídeo do Facebook passa de 4 MB (o JSON do
        // vídeo pode vir depois do corte) — teto maior só para o Facebook.
        private const val MAX_HTML_BYTES = 8L * 1024 * 1024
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
            // 5) v1.0.7 — varredura direta por arquivo de vídeo do CDN.
            parsePinterestDirectVideoUrls(html)?.let { data ->
                return data.copy(
                    title = data.title ?: title,
                    thumbnailUrl = data.thumbnailUrl ?: ogImage
                )
            }
            return null
        }

        /**
         * Último recurso: varredura direta por URLs de arquivo de vídeo do
         * CDN do Pinterest (`v.pinimg.com` / `i.pinimg.com/videos`) no HTML
         * — quando a página não traz mais os JSONs `videoList`/`video_list`
         * (o Pinterest muda o formato com frequência). Pega o MP4 de maior
         * altura declarada na URL (`/720p/`, `/1280x720/`).
         */
        internal fun parsePinterestDirectVideoUrls(html: String): PinterestData? {
            val flat = html.replace("\\/", "/")
            val regex = Regex("https://(?:v\\d*|i)\\.pinimg\\.com/[^\"'\\s\\\\]+\\.mp4")
            var best: PinterestData? = null
            for (match in regex.findAll(flat)) {
                val videoUrl = match.value
                val height = Regex("/(\\d+)p/").find(videoUrl)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Regex("/(\\d+)x(\\d+)/").find(videoUrl)
                        ?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: 0
                val data = PinterestData(
                    videoUrl = videoUrl,
                    height = height.takeIf { it in 1..2160 } ?: 0,
                    mimeType = "video/mp4",
                    title = null,
                    thumbnailUrl = null,
                    durationSeconds = 0
                )
                if (best == null || data.height > best.height) best = data
            }
            return best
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
            /** Melhor URL progressiva (com áudio) — ou o melhor vídeo DASH se não houver. */
            val videoUrl: String,
            val title: String?,
            val thumbnailUrl: String?,
            /** Formatos oferecidos na tela (720p+ quando a fonte tem). */
            val formats: List<VideoFormat> = emptyList(),
            /** Áudios do manifesto DASH (para mesclar com o vídeo-only). */
            val audioFormats: List<AudioFormat> = emptyList(),
            val durationSeconds: Long = 0
        )

        /** Cabeçalhos de um Chrome desktop navegando (sem eles o Facebook dá 400/página vazia). */
        internal fun facebookHeaders(): Map<String, String> = linkedMapOf(
            "User-Agent" to DESKTOP_USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9,pt-BR;q=0.8",
            "Sec-Fetch-Dest" to "document",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "none",
            "Sec-Fetch-User" to "?1",
            "Upgrade-Insecure-Requests" to "1",
            "Sec-Ch-Ua-Mobile" to "?0",
            "Sec-Ch-Ua-Platform" to "\"Windows\""
        )

        /** m./mbasic./web./touch.facebook.com -> www.facebook.com (a versão com o JSON do vídeo). */
        internal fun normalizeFacebookUrl(url: String): String {
            val parsed = runCatching { URL(url) }.getOrNull() ?: return url
            val host = parsed.host.lowercase()
            val mobileHosts = setOf("m.facebook.com", "mbasic.facebook.com", "web.facebook.com", "touch.facebook.com", "mobile.facebook.com")
            if (host !in mobileHosts && host != "facebook.com") return url
            return url.replaceFirst(Regex("(?i)^https?://[^/]+"), "https://www.facebook.com")
        }

        /** Página de login com `?next=<url>`: devolve a URL real do post (ou null). */
        internal fun facebookLoginNext(url: String): String? {
            if (!url.contains("/login")) return null
            val raw = Regex("[?&]next=([^&#]+)").find(url)?.groupValues?.getOrNull(1) ?: return null
            val decoded = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrNull() ?: return null
            return decoded.takeIf { it.startsWith("http") && !it.contains("/login") }
        }

        /** ID do vídeo em /videos/<id>, /reel/<id>, watch?v=<id>, video.php?v=<id>, story_fbid=<id>. */
        internal fun facebookVideoId(url: String): String? {
            val patterns = listOf(
                Regex("/videos/(?:[^/?#]+/)?(\\d{6,})"),
                Regex("/reels?/(\\d{6,})"),
                Regex("[?&](?:v|video_id|story_fbid)=(\\d{6,})"),
                Regex("/watch/?\\?v=(\\d{6,})")
            )
            for (pattern in patterns) {
                pattern.find(url)?.groupValues?.getOrNull(1)?.let { return it }
            }
            return null
        }

        /** `<link rel="canonical" href="...">`. */
        internal fun canonicalLink(html: String): String? {
            val match = Regex("<link[^>]*rel=[\"']canonical[\"'][^>]*href=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(html)
                ?: Regex("<link[^>]*href=[\"']([^\"']+)[\"'][^>]*rel=[\"']canonical[\"']", RegexOption.IGNORE_CASE).find(html)
            return match?.groupValues?.getOrNull(1)?.let { htmlUnescape(it) }
        }

        /**
         * Parse da página do Facebook (v1.0.5). Fontes, em ordem:
         * - manifesto DASH (`manifest_xml` / `dash_manifest`): vídeo-only
         *   com altura real (720p, 1080p...) + áudio — dá as qualidades altas;
         * - progressivos com áudio: `browser_native_hd_url`,
         *   `playable_url_quality_hd`, `progressive_urls` (HD) e os SD
         *   (`browser_native_sd_url`, `playable_url`);
         * - `og:video` como último recurso.
         * Quando [videoId] é conhecido, procura primeiro perto do objeto
         * desse vídeo (a página traz também vídeos relacionados).
         * Null = nenhuma URL de vídeo na página.
         */
        internal fun parseFacebookHtml(html: String, videoId: String? = null): FacebookData? {
            val scope = videoId?.let { facebookVideoScope(html, it) }
            return (scope?.let { parseFacebookScope(it, html) }) ?: parseFacebookScope(html, html)
        }

        /** Trecho da página ao redor do objeto do vídeo [videoId] (ou null). */
        private fun facebookVideoScope(html: String, videoId: String): String? {
            val keys = listOf("\"video_id\":\"$videoId\"", "\"videoId\":\"$videoId\"", "\"id\":\"$videoId\"")
            val index = keys.map { html.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: return null
            val start = (index - 60_000).coerceAtLeast(0)
            val end = (index + 400_000).coerceAtMost(html.length)
            return html.substring(start, end)
        }

        private fun parseFacebookScope(text: String, fullHtml: String): FacebookData? {
            val hd = firstNonBlank(
                jsonStringAfter(text, "browser_native_hd_url"),
                jsonStringAfter(text, "playable_url_quality_hd"),
                facebookProgressiveByQuality(text, "HD")
            )
            val sd = firstNonBlank(
                jsonStringAfter(text, "browser_native_sd_url"),
                jsonStringAfter(text, "playable_url"),
                facebookProgressiveByQuality(text, "SD")
            )
            val (dashVideos, dashAudios) = parseFacebookDash(text)
            val og = metaContent(fullHtml, "og:video:secure_url") ?: metaContent(fullHtml, "og:video")
            val progressiveBest = hd ?: sd ?: og
            val bestDash = dashVideos.maxByOrNull { it.height }
            val videoUrl = progressiveBest ?: bestDash?.url ?: return null

            val formats = mutableListOf<VideoFormat>()
            if (dashVideos.isNotEmpty() && dashAudios.isNotEmpty()) {
                // Qualidades reais do DASH (vídeo-only, mescladas com o áudio).
                val hdDash = dashVideos.filter { it.height >= 720 }
                formats += if (hdDash.isNotEmpty()) hdDash else listOfNotNull(bestDash)
                // O progressivo HD entra como opção "HD" (já com áudio) só se
                // o DASH não tiver nada a partir de 720p.
                if (hdDash.isEmpty() && hd != null) {
                    formats += progressiveFormat("HD", hd)
                }
            } else {
                if (hd != null) formats += progressiveFormat("HD", hd)
                if (sd != null && hd == null) formats += progressiveFormat("SD", sd)
                if (formats.isEmpty() && og != null) formats += progressiveFormat("Original", og)
            }
            if (formats.isEmpty()) formats += progressiveFormat("Original", videoUrl)

            val title = metaContent(fullHtml, "og:title")
                ?.substringBefore(" | ")?.trim()?.takeIf { it.isNotBlank() }
            val thumbnail = metaContent(fullHtml, "og:image")
            val durationMs = jsonLongAfter(text, "playable_duration_in_ms")
            val durationSec = durationMs?.let { it / 1000 }
                ?: jsonLongAfter(text, "length_in_second")
                ?: 0L
            return FacebookData(
                videoUrl = videoUrl,
                title = title,
                thumbnailUrl = thumbnail,
                formats = formats.distinctBy { it.qualityLabel }.sortedByDescending { it.height },
                audioFormats = dashAudios,
                durationSeconds = durationSec.coerceAtLeast(0)
            )
        }

        private fun progressiveFormat(label: String, url: String): VideoFormat {
            val height = facebookHeightFromUrl(url)
            return VideoFormat(
                qualityLabel = if (height != null && height > 0) "${height}p" else label,
                height = height ?: 0,
                url = url,
                mimeType = "video/mp4",
                sizeBytes = null,
                videoOnly = false
            )
        }

        /**
         * Altura de um vídeo progressivo do Facebook lida do parâmetro `efg`
         * (JSON em base64 com a "vencode_tag", ex.: `..._720p`). Null quando
         * não dá para saber — nunca inventa.
         */
        internal fun facebookHeightFromUrl(url: String): Int? {
            val efg = Regex("[?&]efg=([^&]+)").find(url)?.groupValues?.getOrNull(1) ?: return null
            val decoded = runCatching {
                val raw = java.net.URLDecoder.decode(efg, "UTF-8")
                String(java.util.Base64.getDecoder().decode(raw.padEnd((raw.length + 3) / 4 * 4, '=')), Charsets.UTF_8)
            }.getOrNull() ?: return null
            return Regex("(\\d{3,4})p\\b").find(decoded)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.takeIf { it in 144..4320 }
        }

        /** `progressive_urls`: `{"progressive_url":"...","metadata":{"quality":"HD"}}`. */
        private fun facebookProgressiveByQuality(text: String, quality: String): String? {
            val array = jsonArrayAfter(text, "progressive_urls") ?: return null
            for (obj in splitTopLevelObjects(array)) {
                val q = jsonStringAfter(obj, "quality") ?: continue
                if (!q.equals(quality, ignoreCase = true)) continue
                jsonStringAfter(obj, "progressive_url")?.takeIf { it.isNotBlank() }?.let { return it }
            }
            return null
        }

        /**
         * Manifesto DASH do Facebook (XML escapado dentro do JSON). Cada
         * `<Representation>` tem mimeType, height/width ou bandwidth e o
         * `<BaseURL>` (com `&amp;`). Devolve (vídeos-only, áudios).
         */
        internal fun parseFacebookDash(text: String): Pair<List<VideoFormat>, List<AudioFormat>> {
            val xml = firstNonBlank(
                jsonStringAfter(text, "manifest_xml"),
                jsonStringAfter(text, "dash_manifest"),
                jsonStringAfter(text, "dash_manifest_xml_string")
            ) ?: return emptyList<VideoFormat>() to emptyList<AudioFormat>()
            val videos = linkedMapOf<Int, Pair<VideoFormat, Long>>()
            val audios = mutableListOf<AudioFormat>()
            val repRegex = Regex("<Representation\\b([^>]*)>(.*?)</Representation>", RegexOption.DOT_MATCHES_ALL)
            for (match in repRegex.findAll(xml)) {
                val attrs = match.groupValues[1]
                val inner = match.groupValues[2]
                val baseUrl = Regex("<BaseURL>(.*?)</BaseURL>", RegexOption.DOT_MATCHES_ALL)
                    .find(inner)?.groupValues?.getOrNull(1)?.trim()?.let { htmlUnescape(it) }
                    ?.takeIf { it.startsWith("http") } ?: continue
                val mime = xmlAttr(attrs, "mimeType") ?: ""
                val bandwidth = xmlAttr(attrs, "bandwidth")?.toLongOrNull() ?: 0L
                if (mime.startsWith("audio")) {
                    val kbps = (bandwidth / 1000).toInt().coerceAtLeast(1)
                    audios += AudioFormat(bitrateKbps = kbps, url = baseUrl, mimeType = "audio/mp4", sizeBytes = null)
                } else if (mime.startsWith("video")) {
                    val width = xmlAttr(attrs, "width")?.toIntOrNull() ?: 0
                    val heightAttr = xmlAttr(attrs, "height")?.toIntOrNull() ?: 0
                    val labelHeight = xmlAttr(attrs, "FBQualityLabel")
                        ?.let { Regex("(\\d{3,4})p").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
                    // Rótulo pelo lado menor (vídeo vertical 1080x1920 = 1080p).
                    val height = labelHeight ?: listOf(width, heightAttr).filter { it > 0 }.minOrNull() ?: continue
                    val format = VideoFormat(
                        qualityLabel = "${height}p",
                        height = height,
                        url = baseUrl,
                        mimeType = "video/mp4",
                        sizeBytes = null,
                        videoOnly = true
                    )
                    val existing = videos[height]
                    if (existing == null || bandwidth > existing.second) videos[height] = format to bandwidth
                }
            }
            return videos.values.map { it.first }.sortedBy { it.height } to
                audios.sortedBy { it.bitrateKbps }
        }

        private fun xmlAttr(attrs: String, name: String): String? =
            Regex("\\b${Regex.escape(name)}=\"([^\"]*)\"").find(attrs)?.groupValues?.getOrNull(1)

        private fun firstNonBlank(vararg values: String?): String? =
            values.firstOrNull { !it.isNullOrBlank() }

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
