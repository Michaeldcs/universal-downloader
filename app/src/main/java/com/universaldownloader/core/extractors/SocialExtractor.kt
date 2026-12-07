package com.universaldownloader.core.extractors

import android.content.Context
import com.universaldownloader.core.VideoExtractor
import com.universaldownloader.core.model.AudioFormat
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform
import com.universaldownloader.core.model.VideoFormat
import com.universaldownloader.core.model.VideoInfo
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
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
 * - Sem cookies de login: conteúdos privados ou que exigem conta retornam
 *   Failure com needsLogin=true. NÃO há contorno de login, de DRM nem de
 *   bloqueio da plataforma — o erro é devolvido em PT-BR e a UI oferece
 *   abrir o navegador integrado para login e tentar de novo.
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
    private val engine: YtDlpEngine = YtDlpEngine.get(context)
) : VideoExtractor {

    private val appContext = context.applicationContext
    private val shareLinkResolver = ShareLinkResolver(httpClient)

    override fun supports(url: String): Boolean {
        val host = runCatching { java.net.URL(url).host.lowercase() }.getOrNull() ?: return false
        return host == "tiktok.com" || host.endsWith(".tiktok.com") ||
            host == "instagram.com" || host.endsWith(".instagram.com") ||
            host == "facebook.com" || host.endsWith(".facebook.com") ||
            host == "fb.watch" || host.endsWith(".fb.watch") ||
            host == "x.com" || host.endsWith(".x.com") ||
            host == "twitter.com" || host.endsWith(".twitter.com") ||
            // v1.0.7 — fallback do yt-dlp: YouTube quando o NewPipe falha
            // (ex.: Shorts que o extrator não resolve) e Pinterest quando
            // o parse direto não acha o vídeo no pin.
            host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtu.be" || host == "youtube-nocookie.com" ||
            host.endsWith(".youtube-nocookie.com") ||
            host == "pinterest.com" || host.endsWith(".pinterest.com") ||
            host == "pin.it" || host.endsWith(".pin.it")
    }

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
            // 1) Atalho de compartilhamento (facebook.com/share/..., fb.watch):
            //    resolve para a URL real do post antes de extrair. Se a
            //    resolução falhar, segue com a URL original (nunca falha a
            //    análise por causa disso).
            val resolvedUrl = shareLinkResolver.resolve(url)
            // 2) Aguarda o yt-dlp ficar pronto (até 60s) em vez de falhar
            //    com "tente novamente" quando a inicialização ainda não
            //    terminou. v1.0.7: YouTube e Pinterest também passam por
            //    aqui como fallback (NewPipe/parse direto falhou).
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
            val info = getInfoWithRetry(resolvedUrl)
            mapInfo(resolvedUrl, info, platform)
        } catch (e: YoutubeDLException) {
            mapYoutubeDlError(e, platform)
        } catch (e: Exception) {
            ExtractionResult.Failure(
                "Não foi possível analisar este link. " +
                    "Verifique o link e a sua conexão e tente novamente.",
                platform = platform,
                canRetry = true
            )
        }
    }

    private fun platformOf(url: String): Platform {
        val host = runCatching { java.net.URL(url).host.lowercase() }.getOrNull() ?: return Platform.UNKNOWN
        return when {
            host.contains("tiktok") -> Platform.TIKTOK
            host.contains("instagram") -> Platform.INSTAGRAM
            host.contains("facebook") || host.contains("fb.watch") -> Platform.FACEBOOK
            host.contains("x.com") || host.contains("twitter") -> Platform.X
            host.contains("youtube") || host.contains("youtu.be") -> Platform.YOUTUBE
            host.contains("pinterest") || host.contains("pin.it") -> Platform.PINTEREST
            else -> Platform.UNKNOWN
        }
    }

    /**
     * Extrai as informações; se falhar, tenta atualizar o binário yt-dlp
     * (download do GitHub) e tenta mais uma vez.
     */
    private fun getInfoWithRetry(url: String): com.yausername.youtubedl_android.mapper.VideoInfo {
        return try {
            YoutubeDL.getInfo(buildInfoRequest(url))
        } catch (e: YoutubeDLException) {
            val updated = runCatching {
                YoutubeDL.updateYoutubeDL(appContext, YoutubeDL.UpdateChannel.STABLE)
            }.getOrNull()
            if (updated == YoutubeDL.UpdateStatus.DONE || updated == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) {
                YoutubeDL.getInfo(buildInfoRequest(url))
            } else {
                throw e
            }
        }
    }

    /**
     * Requisição de metadados (v1.0.3, receita do Seal, adaptada):
     * - `-R 2`: até 2 tentativas por fragmento/extração — as redes
     *   móveis derrubam a primeira tentativa com frequência.
     * - `-4`: força IPv4 (o Seal força; evita falhas de IPv6).
     * - `--socket-timeout 15`: falha rápido em vez de pendurar a análise
     *   por 30s num servidor que não responde (era 30).
     */
    private fun buildInfoRequest(url: String): YoutubeDLRequest =
        YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--socket-timeout", "15")
            addOption("-R", 2)
            addOption("-4")
        }

    private fun mapInfo(
        url: String,
        info: com.yausername.youtubedl_android.mapper.VideoInfo,
        platform: Platform
    ): ExtractionResult {
        val formats = info.formats.orEmpty()
        if (formats.isEmpty() && info.url.isNullOrBlank()) {
            return ExtractionResult.Failure(
                "Não foi encontrado nenhum formato baixável para este link. " +
                    "O conteúdo pode ser privado ou estar protegido.",
                platform = platform
            )
        }

        val videoFormats = mapVideoFormats(formats)
        val audioFormats = mapAudioFormats(formats)

        if (videoFormats.isEmpty() && audioFormats.isEmpty()) {
            // yt-dlp devolveu metadados mas nenhum stream direto utilizável.
            return ExtractionResult.Failure(
                "Não foi encontrado nenhum formato baixável para este link. " +
                    "O conteúdo pode ser privado ou estar protegido por DRM.",
                platform = platform
            )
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

    private fun mapVideoFormats(formats: List<com.yausername.youtubedl_android.mapper.VideoFormat>): List<VideoFormat> {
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
            val size = format.fileSize.takeIf { it > 0 }
                ?: format.fileSizeApproximate.takeIf { it > 0 }
            val mapped = VideoFormat(
                qualityLabel = "${height}p",
                height = height,
                url = formatUrl,
                mimeType = mime,
                sizeBytes = size,
                videoOnly = (format.acodec ?: "none") == "none",
                fps = format.fps.takeIf { it > 0 }
            )
            val existing = byHeight[height]
            // v1.0.7 — o yt-dlp devolve HLS (.m3u8) com ext "mp4" (ex.: X):
            // o MP4 progressivo baixa direto por OkHttp; o HLS precisa do
            // FFmpeg e falha mais. Prefere progressivo na mesma altura; HLS
            // só fica quando não há progressivo naquela altura.
            val isHls = formatUrl.contains(".m3u8")
            val existingIsHls = existing?.url?.contains(".m3u8") == true
            if (existing == null ||
                (existingIsHls && !isHls) ||
                (!existingIsHls && !isHls && mime == "video/mp4" && existing.mimeType != "video/mp4") ||
                (existingIsHls == isHls && mime == existing.mimeType && (size ?: 0L) > (existing.sizeBytes ?: 0L))
            ) {
                byHeight[height] = mapped
            }
        }
        // v1.0.5: qualquer altura a partir de 720p (720/1080/1440/2160/4320).
        val minHd = 720
        val offered = byHeight.values.filter { it.height >= minHd }
        return if (offered.isNotEmpty()) {
            offered.sortedBy { it.height }
        } else {
            byHeight.values.maxByOrNull { it.height }?.let { listOf(it) } ?: emptyList()
        }
    }

    private fun mapAudioFormats(formats: List<com.yausername.youtubedl_android.mapper.VideoFormat>): List<AudioFormat> {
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
            val size = format.fileSize.takeIf { it > 0 }
                ?: format.fileSizeApproximate.takeIf { it > 0 }
            val mapped = AudioFormat(bitrateKbps = kbps, url = formatUrl, mimeType = mime, sizeBytes = size)
            val existing = byBitrate[kbps]
            if (existing == null || (size ?: 0L) > (existing.sizeBytes ?: 0L)) {
                byBitrate[kbps] = mapped
            }
        }
        return byBitrate.values.sortedBy { it.bitrateKbps }
    }

    private fun mapYoutubeDlError(e: YoutubeDLException, platform: Platform): ExtractionResult {
        val raw = (e.message ?: "") + " " + (e.cause?.message ?: "")
        val lower = raw.lowercase()
        return when {
            lower.contains("login") || lower.contains("log in") || lower.contains("sign in") ||
                lower.contains("cookies") || lower.contains("private") ||
                lower.contains("login required") || lower.contains("requires authentication") ->
                ExtractionResult.Failure(
                    "Este conteúdo pode exigir que você conecte sua conta " +
                        "para acessar. O app ainda não suporta login nessa plataforma.",
                    needsLogin = true,
                    platform = platform
                )
            lower.contains("unsupported url") || lower.contains("no video formats") ->
                ExtractionResult.Failure(
                    "Este link não é reconhecido como um vídeo por esta plataforma.",
                    platform = platform
                )
            lower.contains("drm") || lower.contains("encrypted") ->
                ExtractionResult.Failure(
                    "Este conteúdo está protegido por DRM e não pode ser baixado.",
                    platform = platform
                )
            lower.contains("not available") || lower.contains("removed") ||
                lower.contains("deleted") || lower.contains("404") ->
                ExtractionResult.Failure(
                    "Este conteúdo foi removido ou não está mais disponível.",
                    platform = platform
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
                    "Não foi possível analisar este link. " +
                        "A plataforma pode ter bloqueado o acesso ou o link pode estar indisponível.",
                    platform = platform,
                    canRetry = true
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
    }
}
