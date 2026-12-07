package com.universaldownloader.core.extractors

import com.universaldownloader.core.VideoExtractor
import com.universaldownloader.core.model.AudioFormat
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform
import com.universaldownloader.core.model.VideoFormat
import com.universaldownloader.core.model.VideoInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * Extração real do YouTube via NewPipe Extractor.
 *
 * Regras:
 * - Só oferece as alturas que a fonte realmente tem, limitadas a
 *   720/1080/1440/2160. Se o vídeo não tiver nenhuma dessas (ex.: só 480p),
 *   oferece a maior altura disponível abaixo de 720p para não devolver
 *   zero formatos de um vídeo que existe.
 * - Streams DASH sem áudio entram com videoOnly=true e precisam ser
 *   mesclados com o melhor áudio ([com.universaldownloader.core.download.FfmpegProcessor]).
 * - Nunca inventa formato, nunca contorna DRM e nunca finge que vídeo
 *   privado/removido/com restrição de idade é baixável.
 */
class YouTubeExtractor : VideoExtractor {

    override fun supports(url: String): Boolean {
        val host = runCatching { java.net.URL(url).host.lowercase() }.getOrNull() ?: return false
        return host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtu.be" || host == "youtube-nocookie.com" ||
            host.endsWith(".youtube-nocookie.com")
    }

    override suspend fun extract(url: String): ExtractionResult = withContext(Dispatchers.IO) {
        try {
            NewPipeDownloader.ensureInitialized()
            val service = NewPipe.getServiceByUrl(url)
            if (service.serviceInfo.name != "YouTube") {
                return@withContext ExtractionResult.Failure(
                    "Este link não é um vídeo do YouTube.",
                    platform = Platform.YOUTUBE
                )
            }
            // Até 3 tentativas: o YouTube às vezes devolve a página
            // "confirme que você não é um robô" para requisições sem login
            // e a falha é POR REQUISIÇÃO — uma nova tentativa logo depois
            // costuma receber a página normal (verificado no teste real).
            val info = fetchStreamInfo(service, url)

            if (info.streamType == StreamType.LIVE_STREAM) {
                return@withContext ExtractionResult.Failure(
                    "Transmissões ao vivo não podem ser baixadas.",
                    platform = Platform.YOUTUBE
                )
            }
            if (info.streamType == StreamType.AUDIO_STREAM) {
                // Áudio do YouTube Music etc.: trata como vídeo sem streams de vídeo.
            }

            val videoFormats = limitToHd(
                mapVideoStreams(info.videoStreams, videoOnly = false) +
                    mapVideoStreams(info.videoOnlyStreams, videoOnly = true)
            )
            val audioFormats = mapAudioStreams(info)

            if (videoFormats.isEmpty() && audioFormats.isEmpty()) {
                return@withContext ExtractionResult.Failure(
                    "Não foi encontrado nenhum formato baixável para este vídeo. " +
                        "Ele pode estar protegido por DRM ou indisponível.",
                    platform = Platform.YOUTUBE,
                    // v1.0.7 — o yt-dlp ainda pode achar formatos que o
                    // NewPipe não viu; deixa o registro tentar o próximo.
                    canFallback = true
                )
            }

            val thumbnail = info.thumbnails
                .maxByOrNull { it.height }
                ?.url
                ?: info.thumbnails.firstOrNull()?.url

            ExtractionResult.Success(
                VideoInfo(
                    url = url,
                    title = info.name?.takeIf { it.isNotBlank() } ?: "Vídeo do YouTube",
                    author = info.uploaderName ?: "",
                    durationSeconds = info.duration.coerceAtLeast(0),
                    thumbnailUrl = thumbnail,
                    platform = Platform.YOUTUBE,
                    videoFormats = videoFormats,
                    audioFormats = audioFormats
                )
            )
        } catch (e: AgeRestrictedContentException) {
            ExtractionResult.Failure(
                "Este vídeo tem restrição de idade. Conecte sua conta do YouTube " +
                    "para verificar a idade e tentar novamente.",
                needsLogin = true,
                platform = Platform.YOUTUBE
            )
        } catch (e: PrivateContentException) {
            ExtractionResult.Failure(
                "Este vídeo é privado e não pode ser baixado.",
                platform = Platform.YOUTUBE
            )
        } catch (e: GeographicRestrictionException) {
            ExtractionResult.Failure(
                "Este vídeo não está disponível na sua região.",
                platform = Platform.YOUTUBE
            )
        } catch (e: PaidContentException) {
            ExtractionResult.Failure(
                "Este é um conteúdo pago e não pode ser baixado.",
                platform = Platform.YOUTUBE
            )
        } catch (e: ContentNotAvailableException) {
            // v1.0.9: a SignInConfirmNotBotException da NewPipe é subclasse
            // de ContentNotAvailableException — o bot-check aparecia como
            // "removido". É vídeo público: falha transitória.
            if (isBotCheckException(e)) {
                ExtractionResult.Failure(
                    YouTubeBotCheck.BOT_CHECK_MESSAGE,
                    platform = Platform.YOUTUBE,
                    canRetry = true,
                    canFallback = true
                )
            } else {
                ExtractionResult.Failure(
                    "Este vídeo foi removido ou não está mais disponível.",
                    platform = Platform.YOUTUBE
                )
            }
        } catch (e: Exception) {
            // v1.0.9: bot-check da NewPipe (SignInConfirmNotBotException,
            // "confirme que você não é um robô") — vídeo PÚBLICO, falha
            // transitória: mesma mensagem do yt-dlp, nunca "exige login".
            if (isBotCheckException(e)) {
                return@withContext ExtractionResult.Failure(
                    YouTubeBotCheck.BOT_CHECK_MESSAGE,
                    platform = Platform.YOUTUBE,
                    canRetry = true,
                    canFallback = true
                )
            }
            // runCatching: nos testes JVM o android.util.Log é stub e
            // lança RuntimeException — sem o guarda, o erro REAL da
            // extração seria mascarado pelo stub. No aparelho o Log
            // nunca lança; o comportamento lá não muda.
            runCatching {
                android.util.Log.e(
                    "YouTubeExtractor",
                    "Falha ao extrair $url: ${e.javaClass.simpleName}: ${e.message}", e
                )
            }.onFailure {
                // Nos testes JVM o Log é stub: joga a exceção real no
                // stdout para não mascarar a causa.
                println("YouTubeExtractor: falha ao extrair $url: ${e.javaClass.simpleName}: ${e.message}")
            }
            ExtractionResult.Failure(
                "Não foi possível analisar este link do YouTube. " +
                    "Verifique o link e a sua conexão e tente novamente. " +
                    // v1.0.7 — a classe da exceção vai no texto para o
                    // diagnóstico (o usuário manda o print); e o yt-dlp
                    // ainda pode resolver o link quando o NewPipe falha.
                    "(${e.javaClass.simpleName})",
                platform = Platform.YOUTUBE,
                canRetry = true,
                canFallback = true
            )
        }
    }

    /**
     * Busca o [StreamInfo] com até 3 tentativas (1s entre elas) para erros
     * genéricos/transitórios. Erros definitivos (privado, removido, idade,
     * região, pago) são relançados na hora e NUNCA repetidos.
     */
    private suspend fun fetchStreamInfo(service: StreamingService, url: String): StreamInfo {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                return StreamInfo.getInfo(service, url)
            } catch (e: AgeRestrictedContentException) {
                throw e
            } catch (e: PrivateContentException) {
                throw e
            } catch (e: GeographicRestrictionException) {
                throw e
            } catch (e: PaidContentException) {
                throw e
            } catch (e: ContentNotAvailableException) {
                // v1.0.9: bot-check (subclasse) é por requisição — tenta de novo.
                if (!isBotCheckException(e)) throw e
                lastError = e
                if (attempt < 2) delay(1000)
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) delay(1000)
            }
        }
        throw lastError!!
    }

    /** Mapeia streams de vídeo, deduplicando por altura (fica o de maior bitrate). */
    private fun mapVideoStreams(streams: List<VideoStream>, videoOnly: Boolean): List<VideoFormat> {
        // altura -> (formato, bitrate médio em bits/s, para desempate)
        val byHeight = linkedMapOf<Int, Pair<VideoFormat, Int>>()
        for (stream in streams) {
            // v1.0.5: só URLs baixáveis direto. Na NewPipe 0.26+/0.27 alguns
            // clientes devolvem streams por MANIFESTO (DASH/HLS) — o
            // "content" aí é o texto/URL do manifesto, não o vídeo. HLS
            // muxado (com áudio) ainda serve: o worker baixa via FFmpeg.
            if (!stream.isUrl) continue
            val method = stream.deliveryMethod
            val usable = method == DeliveryMethod.PROGRESSIVE_HTTP ||
                (method == DeliveryMethod.HLS && !videoOnly)
            if (!usable) continue
            val contentUrl = stream.content ?: continue
            val height = parseHeight(stream.resolution) ?: continue
            if (height <= 0) continue
            val mime = stream.format?.mimeType ?: "video/mp4"
            val format = VideoFormat(
                qualityLabel = "${height}p",
                height = height,
                url = contentUrl,
                mimeType = mime,
                sizeBytes = null, // o NewPipe não informa o tamanho do stream
                videoOnly = videoOnly,
                fps = null // fps não é exposto de forma confiável pelo VideoStream em 0.25.2
            )
            val existing = byHeight[height]
            // Prefere MP4; entre iguais, fica o de maior bitrate.
            // Na 0.25.2 VideoStream NÃO tem averageBitrate (só AudioStream
            // tem); o equivalente aqui é bitrate (getBitrate(), bits/s).
            if (existing == null ||
                (mime == "video/mp4" && existing.first.mimeType != "video/mp4") ||
                (mime == existing.first.mimeType && stream.bitrate > existing.second)
            ) {
                byHeight[height] = format to stream.bitrate
            }
        }
        return byHeight.values.map { it.first }.sortedBy { it.height }
    }

    /**
     * v1.0.5: aplica o mínimo de 720p sobre TODOS os formatos juntos
     * (progressivos + vídeo-only). Antes o filtro era por grupo: como o
     * progressivo só existe em 360p, ele sempre entrava como "fallback" e
     * o 360p aparecia na lista mesmo com 720p/1080p/4K disponíveis.
     * Só quando a fonte realmente não tem nada a partir de 720p é que a
     * maior altura existente é oferecida (nunca inventa qualidade).
     */
    private fun limitToHd(formats: List<VideoFormat>): List<VideoFormat> =
        // v1.0.8: piso 720p e teto 2160p na política única do app.
        com.universaldownloader.core.model.QualityPolicy.offer(formats)

    private fun mapAudioStreams(info: StreamInfo): List<AudioFormat> {
        val byBitrate = linkedMapOf<Int, AudioFormat>()
        for (stream in info.audioStreams) {
            if (!stream.isUrl || stream.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) continue
            val contentUrl = stream.content ?: continue
            // averageBitrate vem em bits/s; converte para kbps.
            val kbps = (stream.averageBitrate / 1000).coerceAtLeast(1)
            val mime = stream.format?.mimeType ?: "audio/mp4"
            val format = AudioFormat(
                bitrateKbps = kbps,
                url = contentUrl,
                mimeType = mime,
                sizeBytes = null
            )
            val existing = byBitrate[kbps]
            if (existing == null || (mime == "audio/mp4" && existing.mimeType != "audio/mp4")) {
                byBitrate[kbps] = format
            }
        }
        return byBitrate.values.sortedBy { it.bitrateKbps }
    }

    /** "1080p60" / "720p" -> 1080 / 720. */
    private fun parseHeight(resolution: String?): Int? {
        if (resolution.isNullOrBlank()) return null
        return Regex("(\\d+)p").find(resolution)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    /** A exceção (ou alguma causa) é o bot-check do YouTube? Pelo nome da classe e pela mensagem. */
    private fun isBotCheckException(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.take(6).any { t ->
            YouTubeBotCheck.isBotCheck(t.javaClass.simpleName) || YouTubeBotCheck.isBotCheck(t.message)
        }
}
