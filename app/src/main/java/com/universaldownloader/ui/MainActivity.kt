package com.universaldownloader.ui

import android.Manifest
import android.app.Application
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.util.Rational
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.universaldownloader.browser.AccountsScreen
import com.universaldownloader.browser.AccountsViewModel
import com.universaldownloader.browser.BrowserMediaController
import com.universaldownloader.browser.BrowserPipPolicy
import com.universaldownloader.browser.BrowserScreen
import com.universaldownloader.core.DownloadRepository
import com.universaldownloader.core.RepositoryProvider
import com.universaldownloader.core.model.Platform
import com.universaldownloader.ui.glass.AmbientBackground
import com.universaldownloader.ui.glass.LiquidGlassNavBar
import com.universaldownloader.ui.theme.UniversalDownloaderTheme
import kotlinx.coroutines.launch

/**
 * Activity única do app. Cria o repositório (motor) via [RepositoryProvider],
 * instancia o [MainViewModel], recebe links compartilhados (ACTION_SEND),
 * verifica o clipboard ao retomar e hospeda a navegação Liquid Glass:
 * um [HorizontalPager] com as 3 abas (Início / Navegador / Contas) e uma
 * cápsula flutuante com a bolha única de vidro que segue o swipe.
 *
 * O navegador de login (com URL + plataforma) abre como overlay em tela
 * cheia por cima do pager, com o mesmo comportamento de antes: ao confirmar
 * o login, marca a plataforma como conectada, tenta de novo a análise que
 * falhou por exigir login e volta para a aba certa.
 */
class MainActivity : ComponentActivity() {

    private lateinit var viewModel: MainViewModel

    /**
     * v1.0.9: elo com as WebViews do navegador — pausa a mídia no fundo,
     * sabe qual navegador está visível e em que URL (PiP).
     */
    private val browserController = BrowserMediaController()

    /** Android 13+: pede a permissão de notificação (progresso do download). */
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* sem ação: é opcional */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        val repository = RepositoryProvider.create(applicationContext)
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return MainViewModel(repository) as T
            }
        }
        viewModel = ViewModelProvider(this, factory)[MainViewModel::class.java]
        browserController.pipAvailable = { pipSupported() }
        browserController.pipRequester = { enterPip() }
        browserController.onActiveChanged = { updatePipParams() }
        handleSharedIntent(intent)
        setContent {
            UniversalDownloaderTheme {
                MainNavHost(
                    viewModel = viewModel,
                    repository = repository,
                    browserController = browserController
                )
            }
        }
    }

    // ------------------------------------------- v1.0.9: picture-in-picture

    /** O aparelho suporta PiP (API 26+ e o recurso do sistema). */
    private fun pipSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    /** Auto-PiP (botão Home): só com o navegador visível numa plataforma de vídeo. */
    private fun shouldAutoEnterPip(): Boolean {
        val active = browserController.active
        return BrowserPipPolicy.shouldAutoEnter(
            browserVisible = active != null,
            url = active?.url ?: runCatching { active?.webView?.url }.getOrNull(),
            pipAvailable = pipSupported()
        )
    }

    private fun buildPipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            // Sem JS não dá para saber o tamanho do vídeo: 16:9, o padrão
            // das plataformas (o sistema ainda deixa o usuário redimensionar).
            .setAspectRatio(Rational(16, 9))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(shouldAutoEnterPip())
        }
        return builder.build()
    }

    /** Entra em PiP (voltar numa página de vídeo). False se não deu. */
    private fun enterPip(): Boolean {
        if (!pipSupported()) return false
        return runCatching { enterPictureInPictureMode(buildPipParams()) }.getOrDefault(false)
    }

    /**
     * Android 12+: mantém o `setAutoEnterEnabled` em dia — ligado só
     * enquanto o navegador está visível numa página de plataforma de vídeo.
     */
    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !pipSupported()) return
        runCatching { setPictureInPictureParams(buildPipParams()) }
    }

    /** Android 8–11: botão Home com o navegador numa página de vídeo → PiP. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && shouldAutoEnterPip()) enterPip()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        browserController.inPip.value = isInPictureInPictureMode
        if (!isInPictureInPictureMode && lifecycle.currentState == Lifecycle.State.CREATED) {
            // Saiu do PiP com a Activity PARADA = o usuário fechou o pop-up
            // (X): para o vídeo e fecha o navegador. Tocar no pop-up
            // (expandir) volta com a Activity iniciada — o navegador segue.
            browserController.closeAfterPip()
        }
    }

    /**
     * v1.0.9: o app foi para o fundo — pausa a mídia das WebViews (o áudio
     * não continua com o app minimizado). Em PiP NÃO pausa: o vídeo segue
     * no pop-up.
     */
    override fun onStop() {
        super.onStop()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) browserController.pauseAll()
    }

    override fun onStart() {
        super.onStart()
        browserController.resumeActive()
    }

    /**
     * v1.0.5: sem a permissão de notificação (Android 13+) o progresso do
     * download fica invisível fora do app. O download funciona mesmo se o
     * usuário negar — a permissão só controla a notificação.
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) runCatching { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    override fun onResume() {
        super.onResume()
        // Verifica o clipboard toda vez que o app volta ao primeiro plano.
        viewModel.checkClipboard()
        // v1.0.8: atualização silenciosa do yt-dlp (no máximo 1x/24h,
        // canal STABLE) também na volta ao primeiro plano — não só na
        // abertura do processo, que pode ficar vivo por dias.
        runCatching { com.universaldownloader.core.extractors.YtDlpEngine.get(this).maybeUpdate() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSharedIntent(intent)
    }

    /**
     * Link compartilhado de outro app (ex.: "Compartilhar" no YouTube):
     * preenche o campo e já analisa o link.
     */
    private fun handleSharedIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        if (intent.type != "text/plain") return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val url = Regex("https?://\\S+").find(text)?.value ?: text.trim()
        if (url.isBlank()) return
        viewModel.onUrlChange(url)
        viewModel.analyze()
    }
}

/** Navegador de login aberto por cima do pager (plataforma + URL oficial). */
private data class LoginBrowser(val platform: Platform, val url: String)

@Composable
private fun MainNavHost(
    viewModel: MainViewModel,
    repository: DownloadRepository,
    browserController: BrowserMediaController
) {
    // Pager das 3 abas. beyondViewportPageCount = 1 mantém as vizinhas
    // compostas — o WebView do Navegador não é destruído ao trocar de aba.
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 3 })
    val scope = rememberCoroutineScope()
    // Um único AccountsViewModel (escopo da Activity) para marcar a plataforma
    // como conectada quando o login termina no navegador.
    val accountsViewModel: AccountsViewModel = viewModel(
        factory = AccountsViewModel.Factory(
            LocalContext.current.applicationContext as Application
        )
    )
    var loginBrowser by remember { mutableStateOf<LoginBrowser?>(null) }
    // v1.0.9: em picture-in-picture só o vídeo aparece (sem a cápsula).
    val inPip = browserController.inPip.value

    Box(modifier = Modifier.fillMaxSize()) {
        AmbientBackground(modifier = Modifier.fillMaxSize())

        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = if (inPip) 0.dp else 104.dp),
            beyondViewportPageCount = 1,
            userScrollEnabled = !inPip
        ) { page ->
            when (page) {
                0 -> HomeScreen(
                    viewModel = viewModel,
                    repository = repository,
                    onNavigateToAccounts = {
                        scope.launch { pagerState.animateScrollToPage(2) }
                    }
                )
                1 -> BrowserScreen(
                    initialUrl = "https://www.google.com",
                    platform = null,
                    onLoginFinished = {},
                    onClose = { scope.launch { pagerState.animateScrollToPage(0) } },
                    mediaController = browserController,
                    // Visível = aba Navegador na tela e sem overlay por cima.
                    isActive = loginBrowser == null && pagerState.currentPage == 1
                )
                else -> AccountsScreen(
                    onOpenBrowser = { platform, loginUrl ->
                        loginBrowser = LoginBrowser(platform, loginUrl)
                    },
                    onBack = { scope.launch { pagerState.animateScrollToPage(0) } },
                    viewModel = accountsViewModel
                )
            }
        }

        // Overlay de login: navegador em tela cheia por cima do pager.
        loginBrowser?.let { browser ->
            Box(modifier = Modifier.fillMaxSize()) {
                AmbientBackground(modifier = Modifier.fillMaxSize())
                BrowserScreen(
                    initialUrl = browser.url,
                    platform = browser.platform,
                    onLoginFinished = { loggedPlatform ->
                        accountsViewModel.markConnected(loggedPlatform)
                        // Se a última análise falhou por exigir login nessa
                        // plataforma, tenta de novo AUTOMATICAMENTE e volta
                        // para a Início, onde a análise recomeça sozinha.
                        val retried = viewModel.onLoginCompleted(loggedPlatform)
                        loginBrowser = null
                        scope.launch {
                            pagerState.animateScrollToPage(if (retried) 0 else 2)
                        }
                    },
                    onClose = { loginBrowser = null },
                    mediaController = browserController,
                    isActive = true
                )
            }
        }

        // Cápsula flutuante de vidro com a bolha única (oculta em PiP).
        if (!inPip) LiquidGlassNavBar(
            pagerState = pagerState,
            onSelect = { page ->
                scope.launch { pagerState.animateScrollToPage(page) }
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 12.dp)
                .fillMaxWidth()
        )
    }
}
