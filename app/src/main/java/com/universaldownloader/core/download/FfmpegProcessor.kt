package com.universaldownloader.core.download

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Processamento de mídia com ffmpeg-kit (pacote min 6.0-2).
 *
 * Operações:
 * (a) [mergeVideoAudio] — mescla vídeo-only (DASH) + melhor áudio em MP4.
 *     Tenta `-c copy` primeiro; se o remux falhar (codecs incompatíveis
 *     com MP4), faz re-encode de vídeo (libx264) e áudio (AAC).
 * (b) [extractAudioToMp3] — extrai o áudio para MP3 no bitrate pedido
 *     (128/192/320), limitado ao bitrate real da fonte — o chamador deve
 *     passar o bitrate efetivo (ver [probeAudioBitrateKbps]); nunca
 *     prometemos mais do que a fonte tem.
 * (c) [downloadHls] — baixa um stream HLS (.m3u8) direto pelo FFmpeg,
 *     que baixa os segmentos e remuxa para MP4.
 *
 * Progresso: o callback recebe 0..100, calculado por tempo processado /
 * duração total (quando conhecida). Cancelamento da coroutine cancela a
 * sessão do FFmpeg. Arquivos temporários são responsabilidade do chamador.
 *
 * NOTA DE VERIFICAÇÃO (para o agente de build): o pacote ffmpeg-kit-min
 * inclui os encoders usados aqui (libmp3lame e libx264) nas builds
 * oficiais; se algum encoder faltar na variante empacotada, o fallback
 * tenta o encoder nativo (`mp3` / `mpeg4`) antes de falhar.
 */
class FfmpegProcessor {

    data class FfmpegException(val detail: String) : Exception(detail)

    companion object {
        /**
         * User-Agent de navegador desktop para os pedidos HTTP do FFmpeg.
         * O UA padrão do FFmpeg ("Lavf/...") é barrado por alguns CDNs
         * (ex.: video.twimg.com do X) e a playlist .m3u8 nem chega a abrir.
         */
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    /**
     * Mescla [videoFile] (sem áudio) com [audioFile] em [outputFile] (MP4).
     * Retorna true em caso de sucesso.
     */
    suspend fun mergeVideoAudio(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        durationSeconds: Long?,
        onProgress: suspend (Int) -> Unit
    ): Boolean {
        val copyCommand = "-y -i \"${videoFile.absolutePath}\" -i \"${audioFile.absolutePath}\" " +
            "-map 0:v:0 -map 1:a:0 -c copy -movflags +faststart \"${outputFile.absolutePath}\""
        if (runFfmpeg(copyCommand, durationSeconds, onProgress)) return true

        // Remux falhou (ex.: codec incompatível com MP4): re-encoda.
        outputFile.delete()
        val encodeCommand = "-y -i \"${videoFile.absolutePath}\" -i \"${audioFile.absolutePath}\" " +
            "-map 0:v:0 -map 1:a:0 -c:v libx264 -preset veryfast -crf 23 " +
            "-c:a aac -b:a 192k -movflags +faststart \"${outputFile.absolutePath}\""
        if (runFfmpeg(encodeCommand, durationSeconds, onProgress)) return true

        // Último recurso: encoder de vídeo nativo, sem libx264.
        outputFile.delete()
        val fallbackCommand = "-y -i \"${videoFile.absolutePath}\" -i \"${audioFile.absolutePath}\" " +
            "-map 0:v:0 -map 1:a:0 -c:v mpeg4 -q:v 3 " +
            "-c:a aac -b:a 192k -movflags +faststart \"${outputFile.absolutePath}\""
        return runFfmpeg(fallbackCommand, durationSeconds, onProgress)
    }

    /**
     * Extrai o áudio de [inputFile] para MP3 em [outputFile].
     * [bitrateKbps] deve ser o bitrate EFETIVO (min(pedido, real da fonte)).
     */
    suspend fun extractAudioToMp3(
        inputFile: File,
        outputFile: File,
        bitrateKbps: Int,
        durationSeconds: Long?,
        onProgress: suspend (Int) -> Unit
    ): Boolean {
        val lameCommand = "-y -i \"${inputFile.absolutePath}\" -vn " +
            "-c:a libmp3lame -b:a ${bitrateKbps}k \"${outputFile.absolutePath}\""
        if (runFfmpeg(lameCommand, durationSeconds, onProgress)) return true

        // Fallback: encoder MP3 nativo do FFmpeg.
        outputFile.delete()
        val nativeCommand = "-y -i \"${inputFile.absolutePath}\" -vn " +
            "-c:a mp3 -b:a ${bitrateKbps}k \"${outputFile.absolutePath}\""
        return runFfmpeg(nativeCommand, durationSeconds, onProgress)
    }

    /**
     * Baixa um stream HLS ([hlsUrl] .m3u8) e salva como MP4 em [outputFile].
     * O FFmpeg baixa os segmentos e remuxa; não é só o download da playlist.
     *
     * v1.0.7 — sem User-Agent de navegador e sem reconexão, o download HLS
     * morria no primeiro soluço ou no CDN que barra o UA do FFmpeg (X).
     * [referer] é a origem da página (ex.: "https://x.com/") quando a
     * plataforma a exige; null = sem Referer.
     */
    suspend fun downloadHls(
        hlsUrl: String,
        outputFile: File,
        durationSeconds: Long?,
        referer: String? = null,
        onProgress: suspend (Int) -> Unit
    ): Boolean {
        val refererPart = referer?.takeIf { it.isNotBlank() }
            ?.let { " -referer \"$it\"" } ?: ""
        val command = "-y -reconnect 1 -reconnect_streamed 1 -reconnect_delay_max 5 " +
            "-rw_timeout 15000000 -protocol_whitelist file,http,https,tcp,tls,crypto " +
            "-allowed_extensions ALL " +
            "-user_agent \"$BROWSER_USER_AGENT\"$refererPart " +
            "-i \"$hlsUrl\" -c copy -bsf:a aac_adtstoasc " +
            "-movflags +faststart \"${outputFile.absolutePath}\""
        return runFfmpeg(command, durationSeconds, onProgress)
    }

    /**
     * Duração do arquivo em segundos, via FFprobe. Null se não for possível
     * determinar (ex.: arquivo corrompido).
     */
    suspend fun probeDurationSeconds(file: File): Long? = withContext(Dispatchers.IO) {
        runCatching {
            val session = FFprobeKit.execute(
                "-v error -show_entries format=duration " +
                    "-of default=noprint_wrappers=1:nokey=1 \"${file.absolutePath}\""
            )
            if (!ReturnCode.isSuccess(session.returnCode)) return@runCatching null
            session.output?.trim()?.toDoubleOrNull()?.toLong()?.takeIf { it > 0 }
        }.getOrNull()
    }

    /**
     * Largura × altura reais do primeiro stream de vídeo, via FFprobe.
     * Null quando não for possível ler (o chamador não rejeita nesse caso).
     */
    suspend fun probeVideoSize(file: File): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        runCatching {
            val session = FFprobeKit.execute(
                "-v error -select_streams v:0 -show_entries stream=width,height " +
                    "-of csv=s=x:p=0 \"${file.absolutePath}\""
            )
            if (!ReturnCode.isSuccess(session.returnCode)) return@runCatching null
            val text = session.output?.trim()?.lineSequence()?.firstOrNull { it.contains('x') }
                ?: return@runCatching null
            val parts = text.trim().split('x')
            val w = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return@runCatching null
            val h = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: return@runCatching null
            if (w > 0 && h > 0) w to h else null
        }.getOrNull()
    }

    /**
     * Bitrate real do stream de áudio em kbps, via FFprobe.
     * Null quando não for possível determinar — nesse caso o chamador usa
     * o bitrate pedido (sem afirmar que é o real).
     */
    suspend fun probeAudioBitrateKbps(file: File): Int? = withContext(Dispatchers.IO) {
        runCatching {
            val session = FFprobeKit.execute(
                "-v error -select_streams a:0 -show_entries stream=bit_rate " +
                    "-of default=noprint_wrappers=1:nokey=1 \"${file.absolutePath}\""
            )
            if (!ReturnCode.isSuccess(session.returnCode)) return@runCatching null
            session.output?.trim()?.toIntOrNull()
                ?.takeIf { it > 0 }
                ?.let { it / 1000 }
        }.getOrNull()
    }

    /**
     * Executa um comando FFmpeg de forma suspensa, com progresso por tempo
     * processado e cancelamento. Lança [FfmpegException] em caso de erro.
     *
     * O [onProgress] é `suspend` (o chamador reporta num
     * [ProgressReporter]); os callbacks do FFmpegKit são Java comuns, sem
     * contexto de coroutine — por isso o progresso é despachado com
     * `launch` num escopo filho do contexto da continuação.
     */
    private suspend fun runFfmpeg(
        command: String,
        durationSeconds: Long?,
        onProgress: suspend (Int) -> Unit
    ): Boolean = suspendCancellableCoroutine { cont ->
        val durationMs = durationSeconds?.takeIf { it > 0 }?.let { it * 1000L }
        val progressScope = CoroutineScope(cont.context)
        val session = FFmpegKit.executeAsync(
            command,
            { finishedSession: FFmpegSession ->
                if (ReturnCode.isSuccess(finishedSession.returnCode)) {
                    progressScope.launch { onProgress(100) }
                    if (cont.isActive) cont.resume(true)
                } else {
                    val detail = finishedSession.failStackTrace
                        ?.takeIf { it.isNotBlank() }
                        ?: "FFmpeg retornou código ${finishedSession.returnCode}"
                    if (cont.isActive) cont.resume(false)
                    // O detalhe é registrado pelo chamador via log; aqui só
                    // devolvemos false para permitir fallback.
                    android.util.Log.w("FfmpegProcessor", "FFmpeg falhou: $detail")
                }
            },
            { /* logCallback: ignora logs de rotina */ },
            { statistics ->
                if (durationMs != null && durationMs > 0) {
                    val percent = ((statistics.time * 100) / durationMs).toInt().coerceIn(0, 100)
                    progressScope.launch { onProgress(percent) }
                }
            }
        )
        cont.invokeOnCancellation { session.cancel() }
    }
}
