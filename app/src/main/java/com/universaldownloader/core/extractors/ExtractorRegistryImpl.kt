package com.universaldownloader.core.extractors

import com.universaldownloader.core.ExtractorRegistry
import com.universaldownloader.core.VideoExtractor
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform

/**
 * Tenta os adaptadores na ordem e devolve o primeiro SUCESSO.
 *
 * Cadeia de fallback: quando um adaptador que SUPORTA a URL falha com
 * `canFallback=true` (ex.: a extração direta do X/Pinterest/Facebook não
 * achou o vídeo, mas o yt-dlp ainda pode conseguir), o próximo adaptador
 * que também suporte a URL é tentado. Uma falha com `canFallback=false`
 * é definitiva para aquele adaptador (ex.: o conteúdo exige login, que o
 * yt-dlp sem cookies também não passaria) — nesse caso o erro é devolvido
 * sem tentar os demais.
 *
 * Se todos os adaptadores que suportam a URL falharem com canFallback,
 * devolve a ÚLTIMA falha — exceto se alguma falha tiver needsLogin, que
 * é informação mais útil que "tente o próximo": nesse caso devolve a
 * PRIMEIRA falha com needsLogin. E exceto uma falha de motor
 * indisponível (`engineUnavailable=true`, ex.: o yt-dlp morreu no
 * aparelho): ela NUNCA sobrescreve uma falha anterior com mais
 * informação — o erro honesto do extrator direto (Facebook/X/Pinterest)
 * é devolvido em vez de "yt-dlp indisponível". A falha do motor só é
 * devolvida quando não há nenhuma outra falha na cadeia (ex.:
 * TikTok/Instagram, que só têm o yt-dlp).
 *
 * Ordem (v1.0.8, montada no RepositoryProvider): yt-dlp
 * ([SocialExtractor], PRIMÁRIO para QUALQUER link http(s) desde a emenda
 * da v1.0.10 — sem lista de sites; sites sem extrator próprio passam pelo
 * extrator genérico do yt-dlp) → NewPipe (YouTube) → Vimeo → Direto social
 * (X/Pinterest/Facebook) → Direto (.mp4/.m3u8). Como o yt-dlp vem
 * primeiro, a falha dele (menos DRM) é "leve" e os extratores próprios
 * tentam em seguida.
 */
class ExtractorRegistryImpl(
    private val extractors: List<VideoExtractor>
) : ExtractorRegistry {

    override suspend fun extract(url: String): ExtractionResult {
        val trimmed = url.trim()
        if (trimmed.isBlank()) {
            return ExtractionResult.Failure("Cole um link para analisar.")
        }
        var lastFallbackFailure: ExtractionResult.Failure? = null
        var firstLoginFailure: ExtractionResult.Failure? = null
        for (extractor in extractors) {
            if (!extractor.supports(trimmed)) continue
            when (val result = extractor.extract(trimmed)) {
                is ExtractionResult.Success -> return result
                is ExtractionResult.Failure -> {
                    if (result.needsLogin && firstLoginFailure == null) {
                        firstLoginFailure = result
                    }
                    if (result.canFallback) {
                        // Falha de motor indisponível (yt-dlp morto no
                        // aparelho) nunca sobrescreve uma falha anterior
                        // com mais informação: o erro honesto do extrator
                        // direto é mais útil que "yt-dlp indisponível".
                        // Sem falha anterior, ela é guardada e devolvida
                        // no fim (ex.: TikTok/Instagram, só têm o yt-dlp).
                        if (!result.engineUnavailable || lastFallbackFailure == null) {
                            lastFallbackFailure = result
                        }
                    } else {
                        // Falha definitiva: login é mais útil que este erro.
                        return firstLoginFailure ?: result
                    }
                }
            }
        }
        return firstLoginFailure
            ?: lastFallbackFailure
            // v1.0.10 (amendment): no adapter took the input. SocialExtractor
            // (yt-dlp) accepts ANY http(s) link, so this only happens when
            // the input is not a web link — never "site not supported".
            ?: ExtractionResult.Failure(
                if (GenericExtractorFallback.isWebUrl(trimmed)) GenericExtractorFallback.EXTRACTION_FAILED_MESSAGE
                else GenericExtractorFallback.NOT_A_LINK_MESSAGE,
                platform = Platform.UNKNOWN
            )
    }
}
