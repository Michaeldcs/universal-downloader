package com.universaldownloader.core

import android.app.Application
import com.universaldownloader.core.extractors.YtDlpEngine

/**
 * Application do Universal Downloader.
 *
 * Inicializações:
 *
 * 1. **yt-dlp (youtubedl-android)** — inicialização ANSIOSA e de VOO
 *    ÚNICO via [YtDlpEngine]: [YtDlpEngine.start] é chamado aqui, na
 *    abertura do app. O motor garante que o `YoutubeDL.init()` real roda
 *    uma só vez por processo (antes ele era chamado em dois lugares ao
 *    mesmo tempo e a corrida corrompia a inicialização — ver YtDlpEngine).
 *    A análise de link AGUARDA a preparação concluir (até 60s) em vez
 *    de falhar com "tente novamente". Se a inicialização falhar de
 *    verdade, o motor fica DESABILITADO pelo resto do processo (sem
 *    retentativa automática, sem banner de erro) e o app segue
 *    funcionando pelos caminhos diretos + NewPipe.
 *
 * 2. **NewPipe Extractor** — inicialização preguiçosa: o
 *    [com.universaldownloader.core.extractors.NewPipeDownloader] chama
 *    `NewPipe.init` uma única vez, na primeira extração do YouTube.
 *    Não depende do yt-dlp — link do YouTube analisa mesmo com o
 *    yt-dlp despreparado. Não há nada a inicializar aqui.
 *
 * 3. **FFmpegKit** — não precisa de inicialização: a biblioteca nativa é
 *    carregada na primeira chamada ao FFmpeg. Nada a fazer aqui.
 */
class DownloaderApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        YtDlpEngine.get(this).start()
        // v1.1.0: APK self-update from the GitHub releases (daily check, gated).
        runCatching { com.universaldownloader.update.AppUpdater.onAppCreate(this) }
    }
}
