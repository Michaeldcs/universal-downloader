package com.universaldownloader.browser

import android.annotation.SuppressLint
import android.webkit.CookieManager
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
import androidx.compose.runtime.Composable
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
import com.universaldownloader.core.model.Platform
import com.universaldownloader.ui.glass.GlassIconButton
import com.universaldownloader.ui.glass.GlassSurface
import com.universaldownloader.ui.glass.PillButton
import com.universaldownloader.ui.theme.AccentSoft
import com.universaldownloader.ui.theme.TextPrimary
import com.universaldownloader.ui.theme.TextSecondary

/**
 * Navegador integrado (WebView) para login nas plataformas.
 *
 * SEGURANÇA — o que este navegador faz e o que ele NÃO faz:
 *  - Faz: abre a página OFICIAL de login da plataforma e deixa o usuário digitar
 *    a senha dele lá, na página da própria plataforma, como faria no Chrome.
 *  - NÃO faz: não pede senha dentro do app; não copia, lê ou exporta cookies,
 *    tokens ou credenciais para nenhum serviço externo; não injeta JavaScript;
 *    não intercepta requisições nem respostas. O WebViewClient/WebChromeClient
 *    abaixo só observam progresso, título e URL — para a barra de endereço e o
 *    indicador de carregamento.
 *  - A sessão de login vive apenas no CookieManager do WebView do sistema, como
 *    em qualquer navegador. O app guarda, no [ConnectedAccountsStore], somente o
 *    fato "usuário disse que conectou" (booleano + data).
 *  - Estar conectado aqui NÃO garante permissão de download: o extrator valida
 *    o acesso a cada conteúdo e continua devolvendo "exige login" quando preciso.
 *  - Sem contorno de DRM.
 *
 * Como o app sabe que o login terminou: ele NÃO tenta detectar sozinho (isso
 * exigiria ler cookies ou injetar JS). Quando terminar o login na página, o
 * usuário toca em "Já fiz login" — aí o [onLoginFinished] marca a plataforma
 * como conectada. Se ele fechar sem tocar no botão, nada é marcado.
 *
 * Visual Liquid Glass: barra de ferramentas em botões circulares de vidro,
 * barra de endereço em vidro fosco, pílula branca para confirmar o login.
 * A WebView em si é a página da plataforma — não dá para "envidraçar".
 *
 * @param initialUrl URL inicial (página oficial de login da plataforma, ou google.com).
 * @param platform plataforma que o usuário está conectando (null = navegação livre).
 * @param onLoginFinished chamado quando o usuário confirma que concluiu o login.
 * @param onClose volta para a tela anterior (callback do NavHost / chamador).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    initialUrl: String,
    platform: Platform?,
    onLoginFinished: (Platform) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: BrowserViewModel = viewModel { BrowserViewModel(initialUrl) }
) {
    val uiState by viewModel.uiState.collectAsState()
    val addressBarText by viewModel.addressBarText.collectAsState()
    val context = LocalContext.current

    // A WebView é criada uma única vez e sobrevive a recomposições. É destruída
    // quando o Composable sai da composição (onDispose -> destroy()).
    val webView = remember {
        WebView(context).apply {
            settings.javaScriptEnabled = true // muitas páginas de login exigem JS
            settings.domStorageEnabled = true // login moderno usa local/session storage
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null) viewModel.onPageStarted(url)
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

    Column(modifier = modifier.fillMaxSize()) {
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

        // --- WebView (cantos superiores arredondados) ---
        AndroidView(
            factory = { webView },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(top = 4.dp)
                .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)),
            onRelease = { it.destroy() }
        )

        // --- Rodapé: confirmação manual de login ---
        if (platform != null) {
            Text(
                text = "Faça login na página oficial do ${platform.displayName}. " +
                    "O app nunca pede sua senha — digite-a somente aqui, na página da plataforma. " +
                    "Quando terminar, toque no botão abaixo.",
                color = TextSecondary,
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
            )
            PillButton(
                text = "Já fiz login — conectar ${platform.displayName}",
                onClick = {
                    // Garante que os cookies da sessão sejam persistidos pelo WebView.
                    CookieManager.getInstance().flush()
                    onLoginFinished(platform)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, bottom = 16.dp)
            )
        }
    }
}
