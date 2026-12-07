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
 * - Se a URL final for uma página de login, devolve a URL ORIGINAL: o
 *   extrator detecta que o conteúdo exige login e mostra a mensagem clara
 *   (o app não tem contas). Não há contorno de login nem de DRM aqui.
 */
class ShareLinkResolver(private val httpClient: OkHttpClient) {

    /** True para atalhos de compartilhamento que redirecionam para o post real. */
    fun isShareLink(url: String): Boolean {
        val parsed = runCatching { java.net.URL(url) }.getOrNull() ?: return false
        val host = parsed.host.lowercase()
        val isFacebookShare = (host == "facebook.com" || host.endsWith(".facebook.com")) &&
            parsed.path.startsWith("/share")
        val isFbWatch = host == "fb.watch" || host.endsWith(".fb.watch")
        // v1.0.8: o link curto do Pinterest (pin.it/xxxx) também é um
        // atalho que redireciona para o pin real.
        val isPinIt = host == "pin.it" || host.endsWith(".pin.it")
        return isFacebookShare || isFbWatch || isPinIt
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
            // v1.0.5: cabeçalhos de Chrome DESKTOP (com o UA de celular o
            // Facebook redirecionava para m.facebook.com ou para o login).
            val builder = Request.Builder().url(url).get()
            for ((name, value) in DirectSocialExtractor.facebookHeaders()) builder.header(name, value)
            httpClient.newCall(builder.build()).execute().use { response ->
                var finalUrl = response.request.url.toString()
                // Caiu no login com ?next=<post real>: usa o post real.
                DirectSocialExtractor.facebookLoginNext(finalUrl)?.let { finalUrl = it }
                finalUrl = DirectSocialExtractor.normalizeFacebookUrl(finalUrl)
                finalUrl = normalizePinterestUrl(finalUrl)
                if (finalUrl.contains("/login") || finalUrl.contains("checkpoint")) {
                    // Login sem o post real: mantém o link original (o
                    // extrator e o yt-dlp ainda tentam com ele).
                    logWarn("Link de compartilhamento caiu no login: $url")
                    return@use url
                }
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

        /**
         * v1.0.8: `pin.it` cai em `pinterest.com/pin/<id>/sent/?invite_code=…`
         * — reduz para a URL canônica `https://www.pinterest.com/pin/<id>/`,
         * que o yt-dlp e o extrator direto reconhecem. Outras URLs: intactas.
         */
        internal fun normalizePinterestUrl(url: String): String {
            val host = runCatching { java.net.URL(url).host.lowercase() }.getOrNull() ?: return url
            if (!host.contains("pinterest.")) return url
            val id = Regex("/pin/(?:[\\w-]+--)?(\\d+)").find(url)?.groupValues?.getOrNull(1) ?: return url
            return "https://www.pinterest.com/pin/$id/"
        }
    }
}
