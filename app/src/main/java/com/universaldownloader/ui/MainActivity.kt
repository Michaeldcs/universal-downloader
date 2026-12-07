package com.universaldownloader.ui

import android.Manifest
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.universaldownloader.browser.BrowserMediaController
import com.universaldownloader.browser.BrowserPipPolicy
import com.universaldownloader.browser.BrowserScreen
import com.universaldownloader.core.DownloadRepository
import com.universaldownloader.core.RepositoryProvider
import com.universaldownloader.ui.glass.AmbientBackground
import com.universaldownloader.ui.glass.LiquidGlassNavBar
import com.universaldownloader.ui.theme.UniversalDownloaderTheme
import kotlinx.coroutines.launch

/**
 * Activity única do app. Cria o repositório (motor) via [RepositoryProvider],
 * instancia o [MainViewModel], recebe links compartilhados (ACTION_SEND),
 * verifica o clipboard ao retomar e hospeda a navegação Liquid Glass:
 * um [HorizontalPager] com as 2 abas de [AppDestination] (Início /
 * Navegador) e uma cápsula flutuante com a bolha única de vidro que segue
 * o swipe.
 *
 * v1.0.10: a aba "Contas", o overlay de login e todo estado de "conta
 * conectada" foram REMOVIDOS. O app não tem conexão de conta nenhuma: os
 * downloads são sempre anônimos (colar o link e baixar), e o Navegador é
 * só um navegador anônimo.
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
        // v1.0.11: quick download from the notification while the app is in
        // the background (watcher on Android 8–9, entry notification on 10+).
        if (!inPip && !isChangingConfigurations) {
            runCatching { com.universaldownloader.quick.QuickDownloadNotifier.onAppBackground(this) }
            // v1.1.0: a ready app update may install now that the app is off screen.
            runCatching { com.universaldownloader.update.AppUpdater.onAppBackground(this) }
        }
    }

    override fun onStart() {
        super.onStart()
        browserController.resumeActive()
        // v1.0.11: the app is visible — its own clipboard banner takes over.
        runCatching { com.universaldownloader.quick.QuickDownloadNotifier.onAppForeground(this) }
        com.universaldownloader.update.AppUpdater.onAppForeground()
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

@Composable
private fun MainNavHost(
    viewModel: MainViewModel,
    repository: DownloadRepository,
    browserController: BrowserMediaController
) {
    // Pager das 2 abas (v1.0.10: sem "Contas"). beyondViewportPageCount = 1
    // mantém a vizinha composta — o WebView do Navegador não é destruído
    // ao trocar de aba.
    val pagerState = rememberPagerState(
        initialPage = AppDestination.HOME.page,
        pageCount = { AppDestination.count }
    )
    val scope = rememberCoroutineScope()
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
            when (AppDestination.fromPage(page)) {
                AppDestination.HOME -> HomeScreen(
                    viewModel = viewModel,
                    repository = repository
                )
                AppDestination.BROWSER -> BrowserScreen(
                    initialUrl = "https://www.google.com",
                    onClose = {
                        scope.launch { pagerState.animateScrollToPage(AppDestination.HOME.page) }
                    },
                    mediaController = browserController,
                    // Visível = aba Navegador na tela.
                    isActive = pagerState.currentPage == AppDestination.BROWSER.page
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
