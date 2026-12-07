package com.universaldownloader.browser

import android.webkit.WebView
import androidx.compose.runtime.mutableStateOf

/**
 * v1.0.9 — elo entre a Activity e a WebView do navegador (aba Navegador;
 * v1.0.10: o overlay de login foi removido), para:
 * - **ciclo de vida:** pausar a mídia das WebViews quando o app vai para
 *   o fundo (onStop) e retomar a visível na volta (onStart) — o áudio não
 *   continua com o app minimizado. Exceção: em picture-in-picture nada é
 *   pausado;
 * - **PiP:** saber qual navegador está visível e em que URL (para o
 *   `setAutoEnterEnabled` e o voltar), pedir à Activity para entrar em PiP
 *   e fechar o vídeo + o navegador quando o usuário fecha o pop-up (X).
 *
 * Não lê cookies, não injeta JavaScript, não intercepta nada: só chama
 * `onPause()/onResume()/pauseTimers()/resumeTimers()/loadUrl()` da WebView.
 * Instância única por Activity (criada na MainActivity).
 */
class BrowserMediaController {

    /** Navegador visível agora: a WebView, a URL atual e como pará-lo e fechá-lo. */
    data class ActiveBrowser(
        val webView: WebView,
        val url: String?,
        val stopAndClose: () -> Unit
    )

    private val webViews = LinkedHashSet<WebView>()
    private var timersPaused = false

    /** true enquanto a Activity está em picture-in-picture (estado do Compose). */
    val inPip = mutableStateOf(false)

    var active: ActiveBrowser? = null
        private set

    /** A Activity atualiza os parâmetros de PiP (auto-enter) quando isto muda. */
    var onActiveChanged: (() -> Unit)? = null

    /** A Activity entra em PiP; devolve false se não deu (sem suporte/negado). */
    var pipRequester: (() -> Boolean)? = null

    /** A Activity diz se o aparelho suporta PiP. */
    var pipAvailable: () -> Boolean = { false }

    fun register(webView: WebView) {
        webViews += webView
        if (timersPaused) {
            runCatching { webView.resumeTimers() }
            timersPaused = false
        }
    }

    fun unregister(webView: WebView) {
        webViews -= webView
        if (active?.webView === webView) {
            active = null
            onActiveChanged?.invoke()
        }
    }

    fun setActive(webView: WebView, url: String?, stopAndClose: () -> Unit) {
        val previous = active
        active = ActiveBrowser(webView, url, stopAndClose)
        if (previous == null || previous.webView !== webView || previous.url != url) onActiveChanged?.invoke()
    }

    fun clearActive(webView: WebView) {
        if (active?.webView === webView) {
            active = null
            onActiveChanged?.invoke()
        }
    }

    fun requestPip(): Boolean = runCatching { pipRequester?.invoke() == true }.getOrDefault(false)

    /** App foi para o fundo (fora de PiP): pausa a mídia e os timers JS de todas as WebViews. */
    fun pauseAll() {
        if (inPip.value) return
        webViews.forEach { runCatching { it.onPause() } }
        webViews.firstOrNull()?.let { runCatching { it.pauseTimers() }; timersPaused = true }
    }

    /** App voltou: retoma os timers e só a WebView visível (as ocultas seguem pausadas). */
    fun resumeActive() {
        if (timersPaused) {
            webViews.firstOrNull()?.let { runCatching { it.resumeTimers() } }
            timersPaused = false
        }
        active?.webView?.let { runCatching { it.onResume() } }
    }

    /** O usuário fechou o pop-up de PiP (X): para o vídeo e fecha o navegador. */
    fun closeAfterPip() {
        inPip.value = false
        active?.let { runCatching { it.stopAndClose() } }
    }
}
