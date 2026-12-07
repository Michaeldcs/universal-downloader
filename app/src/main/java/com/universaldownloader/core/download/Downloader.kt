package com.universaldownloader.core.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * Download real por streaming com OkHttp.
 *
 * - Grava em arquivo temporário e só move para o destino final quando
 *   termina (o worker decide o destino).
 * - Progresso por bytes baixados, com total quando o servidor informa
 *   Content-Length (quando não informa, o total é null e o progresso
 *   é reportado em bytes).
 * - PAUSE: o cancelamento da coroutine cancela o Call do OkHttp e o arquivo
 *   parcial é mantido. Na retomada, enviamos `Range: bytes=<já baixado>-`;
 *   se o servidor responder 206, continuamos de onde parou; se responder
 *   200 (sem suporte a Range), apagamos o parcial e recomeçamos do zero —
 *   e avisamos isso em [DownloadOutcome.restartedFromScratch].
 * - CANCEL: quem chama apaga o arquivo parcial ([deletePartial]).
 * - Headers de navegador real em TODA requisição (ver [BROWSER_USER_AGENT]):
 *   sem eles o OkHttp se identifica como "okhttp/4.12.0" e o
 *   googlevideo.com responde 403 ou estrangula o download.
 * - Range SEMPRE (mesmo do zero, `bytes=0-`): é como um player pede o
 *   vídeo, e o googlevideo trata requisição com Range como reprodução
 *   de verdade. Servidor que não suporta Range responde 200 e o
 *   download segue normal (ver tratamento de 200/206 abaixo).
 * - WATCHDOG DE STALL ([stallTimeoutSeconds]): o readTimeout do OkHttp
 *   (120s) só dispara quando NENHUM byte chega por 120s — e é zerado a
 *   cada byte que chega, então um gotejamento lento nunca falha e o
 *   download fica parado em "0 B" para sempre. O watchdog mede o tempo
 *   desde o ÚLTIMO byte recebido (ou desde o início, antes dos headers)
 *   e, se passar de [stallTimeoutSeconds] sem nenhum byte, cancela a
 *   chamada e lança [IOException] com mensagem clara em PT-BR — o
 *   worker transforma isso em FAILED com o motivo real e dispara o
 *   fallback DASH, em vez de deixar o item parado em "Baixando agora".
 *
 * Nunca inventa tamanho nem progresso: sem Content-Length, não há %.
 *
 * @param stallTimeoutSeconds segundos sem receber nenhum byte antes de
 *   abortar como travado (padrão [DEFAULT_STALL_TIMEOUT_SECONDS]).
 */
class Downloader(
    private val client: OkHttpClient,
    private val stallTimeoutSeconds: Long = DEFAULT_STALL_TIMEOUT_SECONDS
) {

    data class DownloadOutcome(
        /** Bytes baixados nesta chamada (somados ao que já existia, se retomado). */
        val bytesDownloaded: Long,
        /** Tamanho total, quando conhecido (null = servidor não informou). */
        val totalBytes: Long?,
        /** True quando o servidor não aceitou Range e o download recomeçou do zero. */
        val restartedFromScratch: Boolean
    )

    /**
     * Baixa [url] para [destFile]. Se [destFile] já existir com conteúdo,
     * tenta retomar a partir do tamanho atual.
     *
     * @param onProgress progresso (bytes baixados, total quando conhecido).
     *   É `suspend` porque quem chama reporta o progresso num
     *   [ProgressReporter] suspenso.
     */
    suspend fun download(
        url: String,
        destFile: File,
        onProgress: suspend (downloaded: Long, total: Long?) -> Unit
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        require(url.startsWith("http://") || url.startsWith("https://")) {
            "URL de download inválida: $url"
        }
        destFile.parentFile?.mkdirs()

        val existingBytes = if (destFile.exists()) destFile.length() else 0L
        val requestBuilder = Request.Builder().url(url)
            // Headers de navegador real em TODA requisição: sem User-Agent
            // o OkHttp se identifica como "okhttp/4.12.0" e o googlevideo.com
            // responde 403 ou estrangula o download.
            .header("User-Agent", BROWSER_USER_AGENT)
            .header("Accept", ACCEPT_HEADER)
            .header("Accept-Language", ACCEPT_LANGUAGE_HEADER)
            // Range SEMPRE (mesmo do zero): players pedem o vídeo assim.
            .header("Range", "bytes=$existingBytes-")

        val call = client.newCall(requestBuilder.build())
        // Job NÃO tem invokeOnCancellation (só CancellableContinuation
        // tem) e invokeOnCompletion(onCancelling = true) é API interna do
        // kotlinx.coroutines. O equivalente público: invokeOnCompletion,
        // cancelando a chamada só quando a causa é cancelamento.
        coroutineContext.job.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }

        // Watchdog de stall: mede o tempo desde o último byte recebido
        // (ou desde o início, antes dos headers chegarem). Passou de
        // [stallTimeoutSeconds] sem nenhum byte: marca o flag e cancela
        // a chamada — a leitura bloqueada acorda com IOException e o
        // catch abaixo converte no erro claro em PT-BR. O flag distingue
        // o cancelamento do watchdog do cancelamento do usuário (pausa):
        // na pausa a coroutine é cancelada e [ensureActive] lança
        // CancellationException antes de qualquer conversão.
        val lastByteAtNanos = AtomicLong(System.nanoTime())
        val stalled = AtomicBoolean(false)
        val headersReceived = AtomicBoolean(false)

        coroutineScope {
            val watchdog = launch {
                while (isActive) {
                    delay(WATCHDOG_CHECK_INTERVAL_MS)
                    if (System.nanoTime() - lastByteAtNanos.get() > stallTimeoutSeconds * 1_000_000_000L) {
                        stalled.set(true)
                        call.cancel()
                        break
                    }
                }
            }
            try {
                downloadWithCall(call, url, destFile, existingBytes, onProgress, lastByteAtNanos, headersReceived, stalled)
            } finally {
                watchdog.cancel()
            }
        }
    }

    private suspend fun downloadWithCall(
        call: okhttp3.Call,
        url: String,
        destFile: File,
        existingBytes: Long,
        onProgress: suspend (downloaded: Long, total: Long?) -> Unit,
        lastByteAtNanos: AtomicLong,
        headersReceived: AtomicBoolean,
        stalled: AtomicBoolean
    ): DownloadOutcome {
        val response = try {
            call.execute()
        } catch (e: IOException) {
            coroutineContext.ensureActive() // cancelamento vira CancellationException, não erro
            throw stallOrNetworkError(e, stalled, headersReceived, downloadedSoFar = 0L, totalSoFar = null)
        }

        return response.use { res ->
            headersReceived.set(true)
            lastByteAtNanos.set(System.nanoTime())
            when {
                res.code == 416 -> {
                    // Range além do fim: o arquivo já está completo.
                    return DownloadOutcome(existingBytes, existingBytes, restartedFromScratch = false)
                }
                !res.isSuccessful -> {
                    throw IOException("Servidor respondeu HTTP ${res.code} ao baixar o arquivo.")
                }
            }

            val resumed = res.code == 206 && existingBytes > 0
            if (!resumed && existingBytes > 0) {
                // Servidor ignorou o Range: recomeça do zero.
                destFile.delete()
            }

            val contentLength = res.body?.contentLength()?.takeIf { it >= 0 }
            val totalBytes: Long? = if (resumed && contentLength != null) {
                existingBytes + contentLength
            } else {
                contentLength
            }

            val body = res.body ?: throw IOException("Resposta vazia do servidor.")
            val append = resumed
            var downloaded = if (append) existingBytes else 0L
            onProgress(downloaded, totalBytes)

            try {
                body.byteStream().use { input ->
                    FileOutputStream(destFile, append).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            lastByteAtNanos.set(System.nanoTime())
                            onProgress(downloaded, totalBytes)
                        }
                        output.flush()
                    }
                }
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                throw stallOrNetworkError(e, stalled, headersReceived, downloaded, totalBytes)
            }
            DownloadOutcome(
                bytesDownloaded = downloaded,
                totalBytes = totalBytes,
                restartedFromScratch = existingBytes > 0 && !resumed
            )
        }
    }

    /**
     * Converte uma falha de rede no erro que o usuário vai ver (FAILED
     * com a mensagem real): stall do watchdog vira a mensagem clara em
     * PT-BR; interrupção no meio do corpo informa quantos bytes já
     * tinham chegado; o resto mantém o motivo original.
     */
    private fun stallOrNetworkError(
        cause: IOException,
        stalled: AtomicBoolean,
        headersReceived: AtomicBoolean,
        downloadedSoFar: Long,
        totalSoFar: Long?
    ): IOException {
        if (stalled.get()) {
            val totalText = totalSoFar?.let { " de $it" } ?: ""
            return if (!headersReceived.get()) {
                IOException(
                    "Download travado: o servidor não respondeu em ${stallTimeoutSeconds}s. " +
                        "Verifique a sua conexão e tente novamente."
                )
            } else if (downloadedSoFar <= 0L) {
                IOException(
                    "Download travado: o servidor não enviou nenhum dado em ${stallTimeoutSeconds}s. " +
                        "Verifique a sua conexão e tente novamente."
                )
            } else {
                IOException(
                    "Download travado: o servidor parou de enviar dados por ${stallTimeoutSeconds}s " +
                        "($downloadedSoFar bytes$totalText baixados). " +
                        "Verifique a sua conexão e tente novamente."
                )
            }
        }
        return if (downloadedSoFar > 0L) {
            IOException(
                "Download interrompido após $downloadedSoFar bytes: ${cause.message}",
                cause
            )
        } else {
            IOException("Falha de rede ao baixar: ${cause.message}", cause)
        }
    }

    /** Apaga o arquivo parcial (usado no cancelamento). */
    fun deletePartial(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }

    companion object {
        private const val DEFAULT_BUFFER_SIZE = 32 * 1024

        /** Segundos sem receber nenhum byte antes de abortar como travado. */
        const val DEFAULT_STALL_TIMEOUT_SECONDS = 30L

        /** Intervalo de checagem do watchdog (não é o timeout em si). */
        private const val WATCHDOG_CHECK_INTERVAL_MS = 1000L

        /** User-Agent de navegador real, enviado em TODA requisição de download. */
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
        private const val ACCEPT_HEADER = "*/*"
        private const val ACCEPT_LANGUAGE_HEADER = "pt-BR,pt;q=0.9,en;q=0.8"
    }
}
