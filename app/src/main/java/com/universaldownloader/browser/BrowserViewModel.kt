package com.universaldownloader.browser

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Estado do navegador integrado. É apenas estado de UI — a WebView em si vive no
 * [BrowserScreen] (AndroidView) e reporta os eventos para cá. O ViewModel nunca
 * toca na WebView, em cookies ou em credenciais.
 */
data class BrowserUiState(
    val currentUrl: String = "",
    val pageTitle: String? = null,
    val progress: Int = 0, // 0..100
    val isLoading: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false
)

class BrowserViewModel(initialUrl: String) : ViewModel() {

    private val _uiState = MutableStateFlow(BrowserUiState(currentUrl = initialUrl))
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    /** URL digitada na barra de endereço (ainda não carregada). */
    private val _addressBarText = MutableStateFlow(initialUrl)
    val addressBarText: StateFlow<String> = _addressBarText.asStateFlow()

    fun onAddressBarTextChange(text: String) {
        _addressBarText.value = text
    }

    /** Normaliza o que o usuário digitou: adiciona https:// quando falta o esquema. */
    fun resolveAddressBarUrl(): String {
        val text = _addressBarText.value.trim()
        if (text.isEmpty()) return _uiState.value.currentUrl
        return when {
            text.startsWith("http://", ignoreCase = true) ||
                text.startsWith("https://", ignoreCase = true) -> text
            else -> "https://$text"
        }
    }

    fun onPageStarted(url: String) {
        _uiState.value = _uiState.value.copy(
            currentUrl = url,
            isLoading = true
        )
        _addressBarText.value = url
    }

    /** v1.0.9: URL mudou sem recarregar a página (navegação SPA / pushState). */
    fun onUrlChanged(url: String) {
        if (url == _uiState.value.currentUrl) return
        _uiState.value = _uiState.value.copy(currentUrl = url)
        _addressBarText.value = url
    }

    fun onProgressChanged(progress: Int) {
        _uiState.value = _uiState.value.copy(
            progress = progress,
            isLoading = progress < 100
        )
    }

    fun onPageFinished(url: String, title: String?) {
        _uiState.value = _uiState.value.copy(
            currentUrl = url,
            pageTitle = title,
            progress = 100,
            isLoading = false
        )
        _addressBarText.value = url
    }

    fun onTitleChanged(title: String?) {
        _uiState.value = _uiState.value.copy(pageTitle = title)
    }

    fun onNavigationStateChanged(canGoBack: Boolean, canGoForward: Boolean) {
        _uiState.value = _uiState.value.copy(
            canGoBack = canGoBack,
            canGoForward = canGoForward
        )
    }
}
