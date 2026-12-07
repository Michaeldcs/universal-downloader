package com.universaldownloader.browser

/**
 * v1.0.9 — regras do botão voltar e do picture-in-picture (PiP) do
 * navegador interno. O critério é SÓ a URL da página atual (host e
 * caminho) — nada de injetar JavaScript para "detectar" vídeo.
 *
 * Funções puras, testadas em JVM.
 */
object BrowserPipPolicy {

    /** O que o botão voltar do sistema faz no navegador. */
    enum class BackAction {
        /** Volta uma página no histórico da WebView. */
        GO_BACK,

        /** Vira pop-up flutuante (PiP) e o vídeo continua tocando. */
        ENTER_PIP,

        /** Fecha o navegador (overlay) / volta para a aba Início. */
        CLOSE
    }

    /** Plataformas de vídeo (pedido do usuário: YouTube, Instagram, TikTok, Facebook, X, Vimeo). */
    private val VIDEO_HOSTS = listOf(
        "youtube.com", "youtu.be", "youtube-nocookie.com",
        "instagram.com",
        "tiktok.com",
        "facebook.com", "fb.watch",
        "x.com", "twitter.com",
        "vimeo.com"
    )

    private fun hostOf(url: String?): String? =
        url?.let { runCatching { java.net.URL(it.trim()).host.lowercase() }.getOrNull() }

    /** A página atual é de uma plataforma de vídeo (pelo host)? */
    fun isVideoPlatformHost(url: String?): Boolean {
        val host = hostOf(url) ?: return false
        return VIDEO_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /**
     * A URL é a página de UM vídeo (watch/shorts/reel/status…)? Usado só
     * para decidir se o voltar vira PiP mesmo havendo histórico — é o caso
     * "apertou voltar sem querer com o vídeo tocando".
     */
    fun isVideoPage(url: String?): Boolean {
        if (!isVideoPlatformHost(url)) return false
        val host = hostOf(url) ?: return false
        val path = runCatching { java.net.URL(url!!.trim()).path.lowercase() }.getOrDefault("")
        val query = runCatching { java.net.URL(url!!.trim()).query?.lowercase() }.getOrNull() ?: ""
        return when {
            host == "youtu.be" || host == "fb.watch" -> path.length > 1
            host.contains("youtube") -> path.startsWith("/watch") && query.contains("v=") ||
                path.startsWith("/shorts/") || path.startsWith("/live/") || path.startsWith("/embed/")
            host.contains("instagram") -> path.startsWith("/reel/") || path.startsWith("/reels/") ||
                path.startsWith("/p/") || path.startsWith("/tv/")
            host.contains("tiktok") -> path.contains("/video/")
            host.contains("facebook") -> path.startsWith("/watch") || path.contains("/videos/") ||
                path.startsWith("/reel/") || path.startsWith("/share/v/") || path.startsWith("/share/r/")
            host == "x.com" || host.endsWith(".x.com") || host.contains("twitter") -> path.contains("/status/")
            host.contains("vimeo") -> Regex("^/(\\d+)").containsMatchIn(path)
            else -> false
        }
    }

    /**
     * Decide o botão voltar (nunca "engole" o voltar):
     * 1. página de UM vídeo + PiP disponível → [BackAction.ENTER_PIP]
     *    (o vídeo continua tocando no pop-up);
     * 2. há histórico → [BackAction.GO_BACK];
     * 3. sem histórico, host de plataforma de vídeo + PiP → [BackAction.ENTER_PIP]
     *    (em vez de fechar);
     * 4. senão → [BackAction.CLOSE] (ex.: google.com fecha, sem PiP).
     */
    fun decideBack(url: String?, canGoBack: Boolean, pipAvailable: Boolean): BackAction = when {
        pipAvailable && isVideoPage(url) -> BackAction.ENTER_PIP
        canGoBack -> BackAction.GO_BACK
        pipAvailable && isVideoPlatformHost(url) -> BackAction.ENTER_PIP
        else -> BackAction.CLOSE
    }

    /**
     * Entrar em PiP sozinho ao apertar Home (setAutoEnterEnabled /
     * onUserLeaveHint): só com o navegador VISÍVEL numa plataforma de vídeo.
     */
    fun shouldAutoEnter(browserVisible: Boolean, url: String?, pipAvailable: Boolean): Boolean =
        browserVisible && pipAvailable && isVideoPlatformHost(url)
}
