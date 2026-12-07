package com.universaldownloader.core

import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import com.universaldownloader.core.download.DownloadDao
import com.universaldownloader.core.download.DownloadDatabase
import com.universaldownloader.core.download.Downloader
import com.universaldownloader.core.download.FfmpegProcessor
import com.universaldownloader.core.download.YtDlpDownloader
import com.universaldownloader.core.extractors.DirectExtractor
import com.universaldownloader.core.extractors.DirectSocialExtractor
import com.universaldownloader.core.extractors.ExtractorRegistryImpl
import com.universaldownloader.core.extractors.NewPipeDownloader
import com.universaldownloader.core.extractors.SocialExtractor
import com.universaldownloader.core.extractors.VimeoExtractor
import com.universaldownloader.core.extractors.YouTubeExtractor
import com.universaldownloader.core.extractors.YtDlpEngine
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** DataStore Preferences do app (pasta de saída escolhida pelo usuário). */
private val Context.dataStore by preferencesDataStore(name = "universal_downloader_prefs")

/**
 * Ponto único de construção do motor do app.
 *
 * [create] devolve sempre o mesmo [DownloadRepository] (singleton por
 * processo). O [DownloadWorker] usa [engine] para obter os mesmos
 * componentes (DAO, OkHttp, FFmpeg) sem precisar de injeção de dependência.
 */
object RepositoryProvider {

    /** Componentes internos compartilhados entre repositório e worker. */
    data class EngineComponents(
        val dao: DownloadDao,
        val httpClient: OkHttpClient,
        val downloader: Downloader,
        val ffmpegProcessor: FfmpegProcessor,
        val registry: ExtractorRegistry,
        /** Motor yt-dlp (estado Ready/Disabled) — o worker decide a rota. */
        val ytDlpEngine: YtDlpEngine,
        /** Download via yt-dlp + aria2c (rota preferida quando Ready). */
        val ytDlpDownloader: YtDlpDownloader
    )

    @Volatile
    private var repository: DownloadRepository? = null

    @Volatile
    private var engineComponents: EngineComponents? = null

    fun create(context: Context): DownloadRepository {
        return repository ?: synchronized(this) {
            repository ?: build(context.applicationContext).also { repository = it }
        }
    }

    /** Mesmos componentes do [create], para uso do [com.universaldownloader.core.download.DownloadWorker]. */
    fun engine(context: Context): EngineComponents {
        create(context)
        return engineComponents
            ?: throw IllegalStateException("RepositoryProvider não inicializado.")
    }

    private fun build(appContext: Context): DownloadRepository {
        val httpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        NewPipeDownloader.configure(httpClient)

        val database = Room.databaseBuilder(
            appContext,
            DownloadDatabase::class.java,
            "universal-downloader.db"
        )
            .addMigrations(DownloadDatabase.MIGRATION_1_2)
            .build()
        val dao = database.downloadDao()

        // v1.0.8 — yt-dlp PRIMEIRO para todas as plataformas (como o Seal:
        // URL verbatim → yt-dlp → JSON como fonte de formatos). Os
        // extratores próprios viram FALLBACK, na ordem: NewPipe (YouTube),
        // Vimeo, direto social (X/Pinterest/Facebook) e link direto.
        val registry = ExtractorRegistryImpl(
            listOf(
                SocialExtractor(appContext, httpClient),
                YouTubeExtractor(),
                VimeoExtractor(httpClient),
                DirectSocialExtractor(httpClient),
                DirectExtractor(httpClient)
            )
        )

        val engine = YtDlpEngine.get(appContext)

        val components = EngineComponents(
            dao = dao,
            httpClient = httpClient,
            downloader = Downloader(httpClient),
            ffmpegProcessor = FfmpegProcessor(),
            registry = registry,
            ytDlpEngine = engine,
            ytDlpDownloader = YtDlpDownloader(engine)
        )
        engineComponents = components

        return RepositoryImpl(
            context = appContext,
            registry = registry,
            dao = dao,
            dataStore = appContext.dataStore,
            ytDlpEngine = engine
        )
    }
}
