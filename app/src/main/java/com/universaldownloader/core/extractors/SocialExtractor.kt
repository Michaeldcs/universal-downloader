package com.universaldownloader.core.extractors

import android.content.Context
import com.universaldownloader.core.VideoExtractor
import com.universaldownloader.core.model.AudioFormat
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform
import com.universaldownloader.core.model.QualityPolicy
import com.universaldownloader.core.model.VideoFormat
import com.universaldownloader.core.model.VideoInfo
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * v1.0.8 — yt-dlp como caminho PRIMÁRIO de extração para TODAS as
 * plataformas (YouTube incl. Shorts, X, Pinterest incl. pin.it, Facebook,
 * Instagram, TikTok, Vimeo), como o Seal 1.13.1: a URL colada vai
 * VERBATIM para o yt-dlp e o JSON dele é a única fonte de formatos. Os
 * extratores próprios (NewPipe, DirectSocialExtractor, Vimeo) ficam
 * DEPOIS deste na cadeia, só como fallback — por isso toda falha daqui
 * (menos DRM) tem `canFallback=true`.
 *
 * Análise (receita do Seal): `--no-playlist -R 1 --socket-timeout 5`
 * (a biblioteca acrescenta o `--dump-json`). Se falhar: (1) tenta de novo
 * com o atalho resolvido (fb.watch, facebook.com/share, pin.it) quando a
 * URL final é diferente; (2) se o erro indica instalação quebrada, repara
 * o motor ([YtDlpEngine.repair]); (3) senão, atualiza o yt-dlp
 * ([YtDlpEngine.updateNow]) e tenta uma última vez.
 *
 * O texto abaixo é o histórico das versões anteriores.
 *
 * TikTok, Instagram, Facebook e X via yt-dlp (biblioteca youtubedl-android).
 *
 * Como o yt-dlp funciona aqui:
 * - A inicialização é feita UMA ÚNICA VEZ pelo [YtDlpEngine] (disparada
 *   na abertura do app). Este extrator NUNCA chama `YoutubeDL.init()`
 *   diretamente — chamar init em dois lugares ao mesmo tempo era o bug que
 *   fazia a análise falhar com "extrator ainda não terminou de se
 *   preparar" (ver YtDlpEngine). Aqui só AGUARDAMOS o motor ficar pronto
 *   (até 60s) antes de extrair; se ele falhar de verdade, o motor fica
 *   DESABILITADO e este extrator devolve NA HORA uma falha com
 *   `canFallback=true` + `engineUnavailable=true` (nunca espera 60s,
 *   nunca é definitiva) — assim o registro devolve o erro honesto do
 *   extrator direto (Facebook/X/Pinterest) em vez do erro do yt-dlp.
 * - [YoutubeDL.updateYoutubeDL] é o que realmente BAIXA a versão mais recente
 *   do yt-dlp do GitHub (precisa de internet). Chamamos a atualização
 *   automaticamente quando a extração falha por binário desatualizado/ausente
 *   e tentamos de novo uma vez.
 * - Links de compartilhamento (`facebook.com/share/...`, `fb.watch`) são
 *   resolvidos para a URL real do post ([ShareLinkResolver]) antes de
 *   extrair — o yt-dlp nem sempre resolve o atalho sozinho.
 * - Sempre ANÔNIMO (v1.0.10): nunca cookies, sessão, login ou credencial.
 *   Conteúdos privados/com restrição de idade retornam Failure com
 *   needsLogin=true só para a mensagem clara ("o app só baixa vídeos
 *   públicos"). NÃO há contorno de login, de DRM nem de bloqueio.
 *
 * Regras de mapeamento (iguais às do YouTube):
 * - Só oferece alturas que a fonte tem, limitadas a 720/1080/1440/2160
 *   (com fallback para a maior altura disponível se nenhuma delas existir).
 * - Formatos sem URL direta ou só com manifesto são descartados.
 * - O bitrate de áudio oferecido é o real da fonte (nunca acima dele).
 */
class SocialExtractor(
    context: Context,
    httpClient: OkHttpClient,
    private val engine: YtDlpEngine = YtDlpEngine.get(context),
    /** v1.0.9: chamada de metadados do yt-dlp (injetável nos testes JVM). */
    private val infoBlock: (YoutubeDLRequest) -> com.yausername.youtubedl_android.mapper.VideoInfo =
        { request -> YoutubeDL.getInfo(request) },
    /** v1.0.10: pause between YouTube clients after a bot-check (0 in tests). */
    private val botCheckRetryDelayMs: Long = YouTubeBotCheck.RETRY_DELAY_MS
) : VideoExtractor {

    private val appContext = context.applicationContext
    private val shareLinkResolver = ShareLinkResolver(httpClient)

    /**
     * v1.0.10 (amendment) — UNIVERSAL: any http(s) link reaches yt-dlp. There
     * is no site allowlist in front of it any more (v1.0.9 accepted only
     * TikTok/Instagram/Facebook/X/YouTube/Pinterest/Vimeo hosts, so every
     * other site got the old "platform not supported" error without even
     * trying). For a site without a dedicated yt-dlp extractor, yt-dlp uses
     * its GENERIC extractor; see [GenericExtractorFallback].
     */
    override fun supports(url: String): Boolean = GenericExtractorFallback.isWebUrl(url)

    override suspend fun extract(url: String): ExtractionResult = withContext(Dispatchers.IO) {
        val platform = platformOf(url)
        // Motor morto: retorna IMEDIATAMENTE, sem resolver o link nem
        // esperar (nunca 60s). A falha é "leve" (canFallback=true) e
        // marcada como engineUnavailable, para o registro devolver o
        // erro honesto do extrator direto em vez deste.
        if (engine.state.value is YtDlpEngine.State.Disabled) {
            return@withContext engineUnavailableFailure(platform)
        }
        try {
            // 1) Aguarda o yt-dlp ficar pronto (até 60s) em vez de falhar
            //    com "tente novamente" quando a inicialização ainda não
            //    terminou.
            when (val ready = engine.awaitReady()) {
                is YtDlpEngine.State.Disabled -> return@withContext engineUnavailableFailure(platform)
                is YtDlpEngine.State.Failed -> return@withContext ExtractionResult.Failure(
                    ready.error,
                    platform = platform,
                    // A inicialização ainda pode concluir em segundo
                    // plano: vale tentar de novo e outro adaptador pode
                    // tentar depois — nunca é uma falha definitiva.
                    canRetry = true,
                    canFallback = true
                )
                else -> Unit
            }
            // 2) URL VERBATIM (v1.0.8, como o Seal) + recuperações.
            val (usedUrl, info) = getInfoWithRecovery(url.trim())
            mapInfo(usedUrl, info, platform)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: YoutubeDLException) {
            if (YouTubeBotCheck.isYouTubeUrl(url) && YouTubeBotCheck.isBotCheck(errorText(e))) {
                // v1.0.10: every anonymous client of this round was
                // bot-checked. Count the round (the next retry starts with
                // another client) and, after MAX_ROUNDS, stop offering
                // retry with an honest message — never "requires login".
                YouTubeBotCheck.recordBotCheckRound(url)
                YouTubeBotCheck.failure(url, platform)
            } else {
                mapYoutubeDlError(e, platform)
            }
        } catch (e: Exception) {
            ExtractionResult.Failure(
                "Não foi possível analisar este link pelo yt-dlp" +
                    (e.message?.takeIf { it.isNotBlank() }?.let { ": ${it.take(160)}" } ?: "."),
                platform = platform,
                canRetry = true,
                canFallback = true
            )
        }
    }

    /**
     * v1.0.8 — análise com recuperação, nesta ordem:
     * 1. URL colada, sem tocar nela;
     * 2. atalho resolvido (fb.watch, facebook.com/share, pin.it), se a URL
     *    final for diferente;
     * 3. reparo do motor, se o erro indicar instalação quebrada;
     *    senão atualização do yt-dlp — e uma última tentativa.
     * Devolve a URL que funcionou + o JSON do yt-dlp.
     */
    private suspend fun getInfoWithRecovery(
        url: String
    ): Pair<String, com.yausername.youtubedl_android.mapper.VideoInfo> {
        var lastError: YoutubeDLException
        try {
            return url to fetchInfo(url)
        } catch (e: YoutubeDLException) {
            lastError = e
        }
        var target = url
        if (shareLinkResolver.isShareLink(url)) {
            val resolved = shareLinkResolver.resolve(url)
            if (resolved != url) {
                target = resolved
                try {
                    return resolved to fetchInfo(resolved)
                } catch (e: YoutubeDLException) {
                    lastError = e
                }
            }
        }
        // v1.0.10 (amendment): a site the app has no dedicated support for,
        // where yt-dlp's own SITE extractor failed: one more attempt with
        // yt-dlp's GENERIC extractor before giving up (bounded, anonymous).
        if (GenericExtractorFallback.shouldForceGeneric(
                target, platformOf(target) != Platform.UNKNOWN, errorText(lastError)
            )
        ) {
            try {
                val info = engine.withEngine {
                    infoBlock(buildAnonymousInfoRequest(target, null, forceGeneric = true))
                }
                GenericExtractorFallback.rememberForced(target)
                if (target != url) GenericExtractorFallback.rememberForced(url)
                return target to info
            } catch (e: YoutubeDLException) {
                lastError = e
            }
        }
        if (isDefinitiveError(lastError)) throw lastError
        val recovered = if (YtDlpEngine.looksLikeBrokenInstall(errorText(lastError))) {
            engine.repair() is YtDlpEngine.State.Ready
        } else {
            val status = engine.updateNow()
            status == YoutubeDL.UpdateStatus.DONE
        }
        if (!recovered) throw lastError
        return target to fetchInfo(target)
    }

    /**
     * yt-dlp metadata. v1.0.10 — YouTube client order from
     * [YouTubeBotCheck.attemptsFor]: yt-dlp's OWN default clients first (no
     * `--extractor-args`, exactly like Seal), then only PO-token-free
     * clients (`tv` → `visionos` → `tv_downgraded`), rotated on
     * every new analysis of the same URL so "Tentar novamente" never
     * repeats the identical request. A bot-check only moves to the next
     * client; any other error is thrown at once. The client that worked is
     * remembered so the download starts with it.
     */
    private suspend fun fetchInfo(url: String): com.yausername.youtubedl_android.mapper.VideoInfo {
        if (!YouTubeBotCheck.isYouTubeUrl(url)) {
            return engine.withEngine { infoBlock(buildInfoRequest(url, null)) }
        }
        var botCheck: YoutubeDLException? = null
        for ((index, clients) in YouTubeBotCheck.attemptsFor(url).withIndex()) {
            if (index > 0) kotlinx.coroutines.delay(botCheckRetryDelayMs)
            try {
                val info = engine.withEngine { infoBlock(buildInfoRequest(url, clients)) }
                YouTubeBotCheck.remember(url, clients)
                return info
            } catch (e: YoutubeDLException) {
                if (!YouTubeBotCheck.isBotCheck(errorText(e))) throw e
                botCheck = e
            }
        }
        throw botCheck ?: YoutubeDLException(YouTubeBotCheck.BOT_CHECK_MESSAGE)
    }

    /** Erros em que atualizar/reparar não muda nada (login, privado, removido, DRM). */
    private fun isDefinitiveError(e: YoutubeDLException): Boolean {
        if (YouTubeBotCheck.isBotCheck(errorText(e))) return false
        val lower = errorText(e).lowercase()
        return lower.contains("drm") || lower.contains("private") ||
            lower.contains("login required") || lower.contains("removed") ||
            lower.contains("deleted") || lower.contains("does not exist")
    }

    private fun errorText(e: Throwable): String =
        (e.message ?: "") + " " + (e.cause?.message ?: "")

    private fun platformOf(url: String): Platform {
        val host = runCatching { java.net.URL(url).host.lowercase() }.getOrNull() ?: return Platform.UNKNOWN
        return when {
            host.contains("tiktok") -> Platform.TIKTOK
            host.contains("instagram") -> Platform.INSTAGRAM
            host.contains("facebook") || host.contains("fb.watch") -> Platform.FACEBOOK
            host.contains("x.com") || host.contains("twitter") -> Platform.X
            host.contains("youtube") || host.contains("youtu.be") -> Platform.YOUTUBE
            host.contains("pinterest") || host.contains("pin.it") -> Platform.PINTEREST
            host.contains("vimeo") -> Platform.VIMEO
            else -> Platform.UNKNOWN
        }
    }

    /**
     * Requisição de metadados — receita do Seal 1.13.1 (relatório v2,
     * §2.1): `--no-playlist -R 1 --socket-timeout 5`. A biblioteca
     * acrescenta `--dump-json`, `--no-cache-dir` e `--ffmpeg-location`.
     * Sem cookies e sem login (regra do app).
     */
    private fun buildInfoRequest(url: String, playerClients: String?): YoutubeDLRequest =
        buildAnonymousInfoRequest(url, playerClients)

    private fun mapInfo(
        url: String,
        info: com.yausername.youtubedl_android.mapper.VideoInfo,
        platform: Platform
    ): ExtractionResult {
        val formats = info.formats.orEmpty()
        if (formats.isEmpty() && info.url.isNullOrBlank()) {
            return noMediaFailure(platform, "O conteúdo pode ser privado ou estar protegido.")
        }

        var videoFormats = mapVideoFormats(formats)
        var audioFormats = mapAudioFormats(formats)

        if (videoFormats.isEmpty() && audioFormats.isEmpty()) {
            // v1.0.10 (amendment): yt-dlp's GENERIC extractor often returns
            // formats without height/codecs/bitrate (a plain <video> or
            // og:video file), or only a top-level `url`. v1.0.9 dropped them
            // all and refused the link. Now they are offered as "Melhor".
            val raw = formats.map { it.toYtFormat() }.ifEmpty {
                listOf(YtFormat(formatId = info.formatId, url = info.url, ext = info.ext,
                    vcodec = null, acodec = null, height = info.height, abr = 0,
                    sizeBytes = null, fps = 0))
            }
            val (genericVideo, genericAudio) = mapGenericFormatsPure(raw)
            videoFormats = genericVideo
            audioFormats = genericAudio
        }

        if (videoFormats.isEmpty() && audioFormats.isEmpty()) {
            // yt-dlp devolveu metadados mas nenhum stream direto utilizável.
            return noMediaFailure(platform, "O conteúdo pode ser privado ou estar protegido por DRM.")
        }

        return ExtractionResult.Success(
            VideoInfo(
                url = url,
                title = info.title?.takeIf { it.isNotBlank() }
                    ?: info.fulltitle?.takeIf { it.isNotBlank() }
                    ?: "Vídeo",
                author = info.uploader ?: "",
                durationSeconds = info.duration.toLong().coerceAtLeast(0),
                thumbnailUrl = info.thumbnail,
                platform = platform,
                videoFormats = videoFormats,
                audioFormats = audioFormats
            )
        )
    }

    /**
     * No downloadable media in yt-dlp's answer. `canFallback=true`
     * (v1.0.10 amendment): the next adapter (e.g. a direct file link) may
     * still find it. Unknown sites get the honest "extraction failed" text.
     */
    private fun noMediaFailure(platform: Platform, hint: String): ExtractionResult.Failure =
        ExtractionResult.Failure(
            if (platform == Platform.UNKNOWN) GenericExtractorFallback.EXTRACTION_FAILED_MESSAGE
            else "Não foi encontrado nenhum formato baixável para este link. $hint",
            platform = platform,
            canFallback = true
        )

    private fun mapVideoFormats(formats: List<com.yausername.youtubedl_android.mapper.VideoFormat>): List<VideoFormat> =
        mapVideoFormatsPure(formats.map { it.toYtFormat() })

    private fun mapAudioFormats(formats: List<com.yausername.youtubedl_android.mapper.VideoFormat>): List<AudioFormat> =
        mapAudioFormatsPure(formats.map { it.toYtFormat() })

    private fun com.yausername.youtubedl_android.mapper.VideoFormat.toYtFormat() = YtFormat(
        formatId = formatId,
        url = url,
        ext = ext,
        vcodec = vcodec,
        acodec = acodec,
        height = height,
        abr = abr,
        sizeBytes = fileSize.takeIf { it > 0 } ?: fileSizeApproximate.takeIf { it > 0 },
        fps = fps
    )

    private fun mapYoutubeDlError(e: YoutubeDLException, platform: Platform): ExtractionResult {
        val raw = errorText(e)
        val lower = raw.lowercase()
        // v1.0.8: o yt-dlp é o PRIMEIRO da cadeia — toda falha (menos DRM)
        // deixa os extratores de fallback tentarem (canFallback=true).
        val detail = realErrorLine(raw)?.let { " (yt-dlp: $it)" } ?: ""
        return when {
            lower.contains("drm") || lower.contains("encrypted") ->
                ExtractionResult.Failure(
                    "Este conteúdo está protegido por DRM e não pode ser baixado.",
                    platform = platform
                )
            // v1.0.9: bot-check ANTES de qualquer regra de login — a
            // mensagem dele tem "Sign in" e "cookies", mas o vídeo é
            // público: falha transitória, nunca needsLogin.
            YouTubeBotCheck.isBotCheck(raw) ->
                ExtractionResult.Failure(
                    YouTubeBotCheck.BOT_CHECK_MESSAGE,
                    platform = platform,
                    canRetry = true,
                    canFallback = true
                )
            YouTubeBotCheck.isRealLoginRestriction(raw) || lower.contains("private") ||
                // Outras plataformas: "log in"/"cookies" no erro = login real.
                (platform != Platform.YOUTUBE && (lower.contains("login") ||
                    lower.contains("log in") || lower.contains("sign in") || lower.contains("cookies"))) ->
                ExtractionResult.Failure(
                    "Este conteúdo é privado, tem restrição de idade ou é exclusivo de " +
                        "membros — o app só baixa vídeos públicos (não usa login nem cookies).$detail",
                    needsLogin = true,
                    platform = platform,
                    canFallback = true
                )
            // v1.0.10 (amendment): an unknown site whose yt-dlp extraction
            // (site + generic) found nothing — say extraction FAILED, never
            // "site not supported". Other adapters may still try.
            platform == Platform.UNKNOWN && !lower.contains("instance not initialized") &&
                !lower.contains("failed to initialize") && !lower.contains("not available") &&
                !lower.contains("removed") && !lower.contains("deleted") ->
                ExtractionResult.Failure(
                    // yt-dlp's own "Unsupported URL" only means its generic
                    // extractor found no media: not shown, so the text never
                    // implies the SITE is unsupported.
                    GenericExtractorFallback.EXTRACTION_FAILED_MESSAGE +
                        (if (lower.contains("unsupported")) "" else detail),
                    platform = platform,
                    canRetry = true,
                    canFallback = true
                )
            lower.contains("unsupported url") || lower.contains("no video formats") ->
                ExtractionResult.Failure(
                    "Este link não é reconhecido como um vídeo por esta plataforma.$detail",
                    platform = platform,
                    canFallback = true
                )
            lower.contains("not available") || lower.contains("removed") ||
                lower.contains("deleted") || lower.contains("404") ->
                ExtractionResult.Failure(
                    "Este conteúdo foi removido ou não está mais disponível.$detail",
                    platform = platform,
                    canFallback = true
                )
            lower.contains("instance not initialized") || lower.contains("failed to initialize") ->
                // Rede de segurança: o awaitReady() acima já deveria ter
                // garantido a inicialização (ou devolvido Disabled na
                // hora). Se chegou aqui, o motor morreu no meio do
                // caminho: falha leve e marcada como engineUnavailable,
                // para o registro devolver o erro honesto do extrator
                // direto em vez deste.
                engineUnavailableFailure(platform)
            else ->
                ExtractionResult.Failure(
                    "Não foi possível analisar este link.$detail",
                    platform = platform,
                    canRetry = true,
                    canFallback = true
                )
        }
    }

    /**
     * Falha "leve" de motor indisponível: mensagem curta, `canFallback=true`
     * (outro adaptador pode tentar — e o registro prefere a falha dele) e
     * `engineUnavailable=true` (o registro nunca deixa esta falha
     * sobrescrever uma falha anterior com mais informação). Nunca
     * definitiva, nunca com "Tentar novamente" do yt-dlp.
     */
    private fun engineUnavailableFailure(platform: Platform): ExtractionResult.Failure =
        ExtractionResult.Failure(
            ENGINE_UNAVAILABLE_MESSAGE,
            platform = platform,
            canFallback = true,
            engineUnavailable = true
        )

    companion object {
        /** Mensagem curta de motor desabilitado (mostrada só quando não há outra falha na cadeia). */
        const val ENGINE_UNAVAILABLE_MESSAGE = "yt-dlp indisponível neste aparelho."

        /**
         * v1.0.10 — the metadata request, Seal-like and ANONYMOUS:
         * `<url verbatim> --no-playlist -R 1 --socket-timeout 5`, plus
         * `--extractor-args youtube:player_client=…` ONLY on a YouTube
         * fallback attempt (never on the first, default-client attempt).
         * The library adds `--dump-json`, `--no-cache-dir`,
         * `--js-runtimes quickjs:…` and `--ffmpeg-location`.
         * Never: `--cookies`, `--cookies-from-browser`, `--username`,
         * `--password`, `--user-agent`, `--add-header`, `--no-check-certificate`,
         * `player_skip`, PO tokens or visitor data. `--no-warnings` was
         * dropped (Seal does not pass it, and the warnings carry the real
         * reason of a failure into the error text).
         */
        internal fun buildAnonymousInfoRequest(
            url: String,
            playerClients: String?,
            /** v1.0.10 (amendment): `--force-generic-extractor` (unknown-site retry only). */
            forceGeneric: Boolean = false
        ): YoutubeDLRequest =
            YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("-R", 1)
                addOption("--socket-timeout", "5")
                if (forceGeneric) addOption(GenericExtractorFallback.FORCE_GENERIC_OPTION)
                playerClients?.takeIf { it.isNotBlank() }?.let {
                    addOption("--extractor-args", YouTubeBotCheck.extractorArgs(it))
                }
            }

        /** Formato do JSON do yt-dlp, só com o que o app usa (testável em JVM). */
        internal data class YtFormat(
            val formatId: String?,
            val url: String?,
            val ext: String?,
            val vcodec: String?,
            val acodec: String?,
            val height: Int,
            val abr: Int,
            val sizeBytes: Long?,
            val fps: Int
        )

        /** Primeira linha "ERROR: ..." do yt-dlp (curta), para a mensagem final. */
        internal fun realErrorLine(raw: String): String? =
            raw.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("ERROR:") }
                ?.removePrefix("ERROR:")?.trim()
                ?.take(140)
                ?.takeIf { it.isNotBlank() }

        private fun isHls(url: String): Boolean {
            val path = url.lowercase().substringBefore("?")
            return path.contains(".m3u8") || path.contains("hls_playlist") || path.contains("/manifest/hls")
        }

        /**
         * Vídeos do JSON do yt-dlp → formatos oferecidos (v1.0.8):
         * - um por altura; na mesma altura prefere progressivo/HTTP a HLS
         *   (o download é do yt-dlp, mas o fallback OkHttp não baixa HLS),
         *   depois MP4, depois o maior;
         * - carrega o `format_id` (para `-f <ids>` quando o usuário escolhe);
         * - piso 720p / teto 2160p ([QualityPolicy]).
         */
        internal fun mapVideoFormatsPure(formats: List<YtFormat>): List<VideoFormat> {
            val byHeight = linkedMapOf<Int, VideoFormat>()
            for (format in formats) {
                val formatUrl = format.url?.takeIf { it.isNotBlank() } ?: continue
                val vcodec = format.vcodec ?: "none"
                if (vcodec == "none") continue // só áudio
                val height = format.height
                if (height <= 0) continue
                val mime = when (format.ext?.lowercase()) {
                    "webm" -> "video/webm"
                    "mov" -> "video/quicktime"
                    else -> "video/mp4"
                }
                val size = format.sizeBytes
                val mapped = VideoFormat(
                    qualityLabel = "${height}p",
                    height = height,
                    url = formatUrl,
                    mimeType = mime,
                    sizeBytes = size,
                    videoOnly = (format.acodec ?: "none") == "none",
                    fps = format.fps.takeIf { it > 0 },
                    formatId = format.formatId?.takeIf { it.isNotBlank() }
                )
                val existing = byHeight[height]
                val hls = isHls(formatUrl)
                val existingHls = existing?.url?.let { isHls(it) } == true
                if (existing == null ||
                    (existingHls && !hls) ||
                    (!existingHls && !hls && mime == "video/mp4" && existing.mimeType != "video/mp4") ||
                    (existingHls == hls && mime == existing.mimeType && (size ?: 0L) > (existing.sizeBytes ?: 0L))
                ) {
                    byHeight[height] = mapped
                }
            }
            return QualityPolicy.offer(byHeight.values.toList())
        }

        /** Áudios puros do JSON do yt-dlp (bitrate real da fonte, nunca acima). */
        internal fun mapAudioFormatsPure(formats: List<YtFormat>): List<AudioFormat> {
            val byBitrate = linkedMapOf<Int, AudioFormat>()
            for (format in formats) {
                val formatUrl = format.url?.takeIf { it.isNotBlank() } ?: continue
                val acodec = format.acodec ?: "none"
                val vcodec = format.vcodec ?: "none"
                if (acodec == "none" || vcodec != "none") continue // só áudio puro
                val kbps = format.abr.takeIf { it > 0 } ?: continue
                val mime = when (format.ext?.lowercase()) {
                    "webm", "opus" -> "audio/webm"
                    "mp3" -> "audio/mpeg"
                    else -> "audio/mp4"
                }
                val size = format.sizeBytes
                val mapped = AudioFormat(
                    bitrateKbps = kbps,
                    url = formatUrl,
                    mimeType = mime,
                    sizeBytes = size,
                    formatId = format.formatId?.takeIf { it.isNotBlank() }
                )
                val existing = byBitrate[kbps]
                if (existing == null ||
                    (mime == "audio/mp4" && existing.mimeType != "audio/mp4") ||
                    (mime == existing.mimeType && (size ?: 0L) > (existing.sizeBytes ?: 0L))
                ) {
                    byBitrate[kbps] = mapped
                }
            }
            return byBitrate.values.sortedBy { it.bitrateKbps }
        }

        /** Label for a stream whose height yt-dlp could not tell (generic extractor). */
        const val GENERIC_BEST_LABEL = "Melhor"

        private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "opus", "ogg", "oga", "wav", "flac", "weba")

        /**
         * v1.0.10 (amendment) — formats from yt-dlp's GENERIC extractor,
         * used only when [mapVideoFormatsPure]/[mapAudioFormatsPure] found
         * nothing. Generic results often have no `vcodec`/`acodec` (unknown,
         * not "none"), no height and no bitrate:
         * - codecs both "none" (storyboard/mhtml) → skipped;
         * - `vcodec == "none"`, or unknown codecs + audio extension + no
         *   height → AUDIO; unknown bitrate is offered as 128 kbps only
         *   (never claims more than we know);
         * - everything else → VIDEO: "<h>p" when the height is known (then the
         *   720p floor / 2160p cap of [QualityPolicy] apply), otherwise ONE
         *   "Melhor" option (best available; the download uses the `-S`
         *   sorter with the 2160p cap and no height check).
         * Non-HLS and MP4 are preferred among equals. Never invents a height.
         */
        internal fun mapGenericFormatsPure(formats: List<YtFormat>): Pair<List<VideoFormat>, List<AudioFormat>> {
            val video = mutableListOf<VideoFormat>()
            val audio = mutableListOf<AudioFormat>()
            for (format in formats) {
                val formatUrl = format.url?.takeIf { it.isNotBlank() } ?: continue
                val ext = format.ext?.lowercase()
                if (ext == "mhtml") continue
                if (format.vcodec == "none" && format.acodec == "none") continue
                val unknownCodecs = format.vcodec == null && format.acodec == null
                val isAudio = format.vcodec == "none" ||
                    (unknownCodecs && format.height <= 0 && ext in AUDIO_EXTS)
                if (isAudio) {
                    audio += AudioFormat(
                        bitrateKbps = format.abr.takeIf { it > 0 } ?: 128,
                        url = formatUrl,
                        mimeType = when (ext) {
                            "mp3" -> "audio/mpeg"
                            "webm", "weba", "opus" -> "audio/webm"
                            else -> "audio/mp4"
                        },
                        sizeBytes = format.sizeBytes,
                        formatId = format.formatId?.takeIf { it.isNotBlank() }
                    )
                } else {
                    val height = format.height.coerceAtLeast(0)
                    video += VideoFormat(
                        qualityLabel = if (height > 0) "${height}p" else GENERIC_BEST_LABEL,
                        height = height,
                        url = formatUrl,
                        mimeType = when (ext) {
                            "webm" -> "video/webm"
                            "mov" -> "video/quicktime"
                            else -> "video/mp4"
                        },
                        sizeBytes = format.sizeBytes,
                        // Unknown codecs: assume muxed (a plain web video has audio).
                        videoOnly = format.acodec == "none",
                        fps = format.fps.takeIf { it > 0 },
                        formatId = format.formatId?.takeIf { it.isNotBlank() }
                    )
                }
            }
            val rank = compareBy<VideoFormat>({ isHls(it.url) }, { it.mimeType != "video/mp4" },
                { -(it.sizeBytes ?: 0L) })
            val known = video.filter { it.height > 0 }
            val offeredVideo = if (known.isNotEmpty()) {
                QualityPolicy.offer(known.groupBy { it.height }.values.map { it.sortedWith(rank).first() })
            } else {
                video.sortedWith(rank).take(1)
            }
            val offeredAudio = audio.groupBy { it.bitrateKbps }.values
                .map { group -> group.minWith(compareBy({ isHls(it.url) }, { it.mimeType != "audio/mp4" })) }
                .sortedBy { it.bitrateKbps }
            return offeredVideo to offeredAudio
        }
    }
}
