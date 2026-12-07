package com.universaldownloader.core.extractors

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Resolve links de compartilhamento para a URL real do post antes de extrair.
 *
 * Links como `facebook.com/share/r/<id>` e `fb.watch/<id>` são atalhos: o
 * conteúdo real mora noutra URL (ex.: `facebook.com/watch/?v=...` ou
 * `/reel/...`), e o extrator (yt-dlp) nem sempre resolve o atalho sozinho.
 * Aqui seguimos os redirecionamentos HTTP com o OkHttp (que já segue 301/302
 * por padrão) e devolvemos a URL final.
 *
 * Regras de segurança/honestidade:
 * - Só resolve atalhos conhecidos de compartilhamento; qualquer outro link
 *   passa intacto.
 * - Se a resolução falhar (sem rede, bloqueio, etc.), devolve a URL original
 *   — nunca falha a análise por causa da resolução.
 * - Se a URL final for uma página de login, devolve-a mesmo assim: o
 *   extrator vai detectar que o conteúdo exige login e a UI oferece o fluxo
 *   de login. Não há contorno de login nem de DRM aqui.
 */
class ShareLinkResolver(private val httpClient: OkHttpClient) {

    /** True para atalhos de compartilhamento que redirecionam para o post real. */
    fun isShareLink(url: String): Boolean {
        val parsed = runCatching { java.net.URL(url) }.getOrNull() ?: return false
        val host = parsed.host.lowercase()
        val isFacebookShare = (host == "facebook.com" || host.endsWith(".facebook.com")) &&
            parsed.path.startsWith("/share")
        val isFbWatch = host == "fb.watch" || host.endsWith(".fb.watch")
        return isFacebookShare || isFbWatch
    }

    /** Devolve a URL real do post, ou a URL original se não for atalho / se falhar. */
    suspend fun resolve(url: String): String {
        if (!isShareLink(url)) return url
        return resolveRedirects(url)
    }

    /**
     * Segue os redirecionamentos HTTP e devolve a URL final.
     * Não lê o corpo da resposta (só os cabeçalhos importam) e nunca
     * lança exceção: em qualquer falha, devolve a URL de entrada.
     */
    suspend fun resolveRedirects(url: String): String = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
                )
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                val finalUrl = response.request.url.toString()
                if (finalUrl.isNotBlank() && finalUrl != url) {
                    logInfo("Link de compartilhamento resolvido: $url -> $finalUrl")
                    finalUrl
                } else {
                    url
                }
            }
        } catch (e: Exception) {
            logWarn("Falha ao resolver redirecionamento de $url: ${e.message}")
            url
        }
    }

    /**
     * Logs protegidos: em testes JVM o `android.util.Log` é stub e lança
     * RuntimeException — o runCatching mantém o resolver testável fora do Android.
     */
    private fun logInfo(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private fun logWarn(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    companion object {
        private const val TAG = "ShareLinkResolver"
    }
}
