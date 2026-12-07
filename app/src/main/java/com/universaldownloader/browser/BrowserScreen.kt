package com.universaldownloader.browser

import android.annotation.SuppressLint
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.viewmodel.compose.viewModel
import com.universaldownloader.ui.glass.GlassIconButton
import com.universaldownloader.ui.glass.GlassSurface
import com.universaldownloader.ui.theme.AccentSoft
import com.universaldownloader.ui.theme.TextPrimary
import com.universaldownloader.ui.theme.TextSecondary

/**
 * Navegador integrado (WebView) — v1.0.10: ANÔNIMO.
 *
 * O app não tem conexão de conta nenhuma. Este navegador não oferece login,
 * não guarda sessão e não usa estado de login: não há botão "Já fiz login",
 * não há overlay de login e nada daqui chega ao yt-dlp ou ao download.
 * [AnonymousBrowserSession] apaga cookies e armazenamento web ao abrir e ao
 * fechar (como uma aba anônima) e recusa cookies de terceiros.
 *
 * v1.0.9 (mantido): botão voltar do sistema ([BackHandler] → histórico da
 * WebView, PiP numa página de vídeo, ou fechar — [BrowserPipPolicy]); mídia
 * pausada quando o navegador fica oculto ou o app vai para o fundo e
 * picture-in-picture via [BrowserMediaController]. Sem injetar JavaScript
 * (o critério do PiP é a URL atual); nada de interceptar requisições — o
 * WebViewClient/WebChromeClient só observam progresso, título e URL.
 * Sem contorno de DRM.
 *
 * Visual Liquid Glass: barra de ferramentas em botões circulares de vidro e
 * barra de endereço em vidro fosco.
 *
 * @param initialUrl URL inicial (google.com).
 * @param onClose volta para a aba Início.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    initialUrl: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** v1.0.9: elo com a Activity (ciclo de vida da mídia + PiP). */
    mediaController: BrowserMediaController? = null,
    /** v1.0.9: este navegador é o que está visível (recebe o voltar, toca mídia). */
    isActive: Boolean = true,
    viewModel: BrowserViewModel = viewModel(key = "browser-anonymous") {
        BrowserViewModel(initialUrl)
    }
) {
    val uiState by viewModel.uiState.collectAsState()
    val addressBarText by viewModel.addressBarText.collectAsState()
    val context = LocalContext.current

    // A WebView é criada uma única vez e sobrevive a recomposições. É destruída
    // quando o Composable sai da composição (onDispose -> destroy()).
    val webView = remember {
        // v1.0.10: começa sempre sem sessão (anônimo).
        AnonymousBrowserSession.wipe()
        WebView(context).apply {
            AnonymousBrowserSession.prepare(this)
            settings.javaScriptEnabled = true // players de vídeo exigem JS
            settings.domStorageEnabled = true // sites modernos usam local/session storage
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null) viewModel.onPageStarted(url)
                }

                // v1.0.9: YouTube/Instagram/TikTok/X navegam por pushState
                // (SPA) sem onPageStarted — sem isto a URL atual ficava velha
                // e o voltar/PiP decidiam pela página errada. Só observa a URL.
                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    if (view != null && url != null) {
                        viewModel.onUrlChanged(url)
                        viewModel.onNavigationStateChanged(view.canGoBack(), view.canGoForward())
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (view != null && url != null) {
                        viewModel.onPageFinished(url, view.title)
                        viewModel.onNavigationStateChanged(view.canGoBack(), view.canGoForward())
                    }
                }

                // Nenhum shouldInterceptRequest / shouldOverrideUrlLoading customizado:
                // a navegação segue o comportamento padrão do WebView, sempre na
                // página oficial. Não há redirecionamento para fora nem captura.
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    super.onProgressChanged(view, newProgress)
                    viewModel.onProgressChanged(newProgress)
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    super.onReceivedTitle(view, title)
                    viewModel.onTitleChanged(title)
                }
            }
            loadUrl(initialUrl)
        }
    }

    // ------------------------------------------------ v1.0.9: mídia + PiP
    val inPip = mediaController?.inPip?.value == true

    // Registro da WebView na Activity (pausa no fundo, PiP).
    DisposableEffect(webView) {
        mediaController?.register(webView)
        onDispose {
            mediaController?.unregister(webView)
            // v1.0.10: nenhuma sessão sobrevive ao navegador (anônimo).
            AnonymousBrowserSession.wipe()
        }
    }

    // Navegador oculto (outra aba / overlay por cima) não toca mídia.
    LaunchedEffect(isActive) {
        if (isActive) webView.onResume() else webView.onPause()
    }

    // Diz à Activity qual navegador está visível e em que URL (auto-PiP).
    LaunchedEffect(isActive, uiState.currentUrl) {
        if (isActive) {
            mediaController?.setActive(webView, uiState.currentUrl) {
                // Fechar o pop-up (X): para o vídeo e fecha o navegador.
                runCatching { webView.onPause() }
                runCatching { webView.stopLoading() }
                runCatching { webView.loadUrl(initialUrl) }
                onClose()
            }
        } else {
            mediaController?.clearActive(webView)
        }
    }

    // Botão voltar do sistema: histórico → PiP (página de vídeo) → fechar.
    // Nunca engole o voltar.
    BackHandler(enabled = isActive && !inPip) {
        val action = BrowserPipPolicy.decideBack(
            url = webView.url ?: uiState.currentUrl,
            canGoBack = webView.canGoBack(),
            pipAvailable = mediaController?.pipAvailable?.invoke() == true
        )
        when (action) {
            BrowserPipPolicy.BackAction.GO_BACK -> webView.goBack()
            BrowserPipPolicy.BackAction.ENTER_PIP -> {
                if (mediaController?.requestPip() != true) {
                    if (webView.canGoBack()) webView.goBack() else onClose()
                }
            }
            BrowserPipPolicy.BackAction.CLOSE -> onClose()
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
      // Em PiP só a página (o vídeo) aparece — sem barras nem rodapé.
      if (!inPip) {
        // --- Barra superior: fechar, voltar, avançar, atualizar (vidro) ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            GlassIconButton(icon = Icons.Default.Close, contentDescription = "Fechar navegador", onClick = onClose)
            GlassIconButton(
                icon = Icons.Default.ArrowBack,
                contentDescription = "Voltar",
                enabled = uiState.canGoBack,
                onClick = { webView.goBack() }
            )
            GlassIconButton(
                icon = Icons.Default.ArrowForward,
                contentDescription = "Avançar",
                enabled = uiState.canGoForward,
                onClick = { webView.goForward() }
            )
            GlassIconButton(icon = Icons.Default.Refresh, contentDescription = "Atualizar página", onClick = { webView.reload() })
        }

        // --- Barra de endereço editável (vidro fosco) ---
        GlassSurface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            shape = RoundedCornerShape(18.dp),
            frosted = true,
            tint = Color.White.copy(alpha = 0.07f)
        ) {
            OutlinedTextField(
                value = addressBarText,
                onValueChange = { viewModel.onAddressBarTextChange(it) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(
                    onGo = { webView.loadUrl(viewModel.resolveAddressBarUrl()) }
                ),
                placeholder = { Text("Endereço", color = TextSecondary) },
                shape = RoundedCornerShape(18.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    cursorColor = AccentSoft
                )
            )
        }

        // --- Título da página + indicador de carregamento ---
        if (uiState.isLoading) {
            LinearProgressIndicator(
                progress = { uiState.progress / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                color = AccentSoft,
                trackColor = Color.White.copy(alpha = 0.08f)
            )
        }
        uiState.pageTitle?.let { title ->
            Text(
                text = title,
                color = TextSecondary,
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

      }

        // --- WebView (cantos superiores arredondados; em PiP, tela toda) ---
        AndroidView(
            factory = { webView },
            modifier = if (inPip) {
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
            } else {
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(top = 4.dp)
                    .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
            },
            onRelease = { it.destroy() }
        )
    }
}
