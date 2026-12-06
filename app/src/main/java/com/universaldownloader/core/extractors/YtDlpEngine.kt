package com.universaldownloader.core.extractors

import android.content.Context
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * Dono único da inicialização do yt-dlp (youtubedl-android).
 *
 * O BUG que isto corrige: antes, a inicialização era disparada em dois
 * lugares ao mesmo tempo — uma thread solta no
 * [com.universaldownloader.core.DownloaderApplication] e outra chamada
 * direta a `YoutubeDL.init()` dentro do SocialExtractor, na hora da
 * extração. O `YoutubeDL.init()` NÃO é sincronizado: duas extrações
 * concorrentes do runtime Python/yt-dlp corrompem a inicialização, e o
 * `getInfo()` seguinte falhava com "instance not initialized" /
 * "failed to initialize". A análise devolvia "O extrator ainda não
 * terminou de se preparar. Aguarde alguns segundos e tente novamente."
 * sem nunca esperar de verdade — e cada nova tentativa podia cair na
 * mesma corrida. Na prática, o usuário não conseguia baixar nada.
 *
 * Como funciona agora:
 * - Inicialização ANSIOSA e de VOO ÚNICO: [start] é chamado no
 *   `Application.onCreate`; um único [Deferred] compartilhado garante
 *   que o `YoutubeDL.init()` real roda uma só vez por processo, não
 *   importa quantos chamadores peçam ao mesmo tempo.
 * - A análise de link NÃO falha quando o extrator ainda está se
 *   preparando: [awaitReady] suspende até a inicialização concluir
 *   (timeout generoso de 60s) e só então a extração prossegue.
 * - Se a inicialização falhar de verdade, o motor fica
 *   PERMANENTEMENTE DESABILITADO ([State.Disabled]) pelo resto do
 *   processo: sem retentativas automáticas, sem banner de erro e sem
 *   espera — o app segue funcionando pelos caminhos que não dependem
 *   do yt-dlp (extração direta de Facebook/X/Pinterest e YouTube via
 *   NewPipe). O [SocialExtractor] checa o estado antes de esperar e
 *   devolve na hora uma falha com `canFallback=true`, para o registro
 *   devolver o erro honesto do extrator direto. Só uma chamada
 *   explícita a [retry] tenta preparar o extrator de novo (não há UI
 *   para isso — é uma válvula de escape programática).
 * - O caminho do YouTube (NewPipe) NÃO passa por aqui: o
 *   [YouTubeExtractor] nunca toca neste motor — um link do YouTube
 *   analisa mesmo com o yt-dlp despreparado.
 *
 * POR QUE o `YoutubeDL.init()` falha em alguns aparelhos (v1.0.1, sem
 * logcat para provar a causa exata — ver o relatório da rodada 2):
 * o `init()` da biblioteca (youtubedl-android 0.15.0, `YoutubeDL.kt`)
 * descompacta o runtime Python (~10 MB, `libpython.zip.so`) e copia o
 * binário yt-dlp (~3 MB, `res/raw/ytdlp`) para
 * `noBackupFilesDir/youtubedl-android/`; qualquer exceção nesses dois
 * passos vira `YoutubeDLException("failed to initialize", causa)` — e
 * a CAUSA REAL (ex.: falta de espaço interno, falha de leitura do
 * zip) é engolida pela mensagem genérica. Por isso [describeInitError]
 * inclui a cadeia de causas na mensagem guardada.
 *
 * v1.0.3 (estudo do Seal 1.13.1, `relatorio-seal-universal-downloader.md`):
 * o Seal usa o MESMO youtubedl-android e o MESMO `YoutubeDL.init()` —
 * mas (a) o binário yt-dlp dele é 2024.09.27 e ele o ATUALIZA em runtime
 * via `YoutubeDL.updateYoutubeDL(STABLE)` (GitHub releases, 1x/24h, em
 * segundo plano), e (b) ele inicializa o aria2c separadamente no
 * `App.onCreate`. Este motor incorpora as duas coisas: após o init dar
 * certo, dispara a atualização pró-ativa do yt-dlp (no máximo 1x/24h,
 * silenciosa, sem bloquear nada) e inicializa o aria2c (melhor esforço
 * — a falha dele não derruba o motor, só é registrada em log). Além
 * disso, o init ganhou REPARO: antes de inicializar, verifica o espaço
 * livre (precisa de ~60 MB para Python + yt-dlp + aria2c; abaixo disso
 * falha na hora com mensagem clara, sem tentar); se o init falhar, apaga
 * `noBackupFilesDir/youtubedl-android` e tenta UMA vez de novo — o
 * `init_ytdlp()` da biblioteca só copia o binário se o arquivo NÃO
 * existir, então uma cópia parcial morta no meio (ex.: falta de espaço)
 * ficava para sempre como binário corrompido que o init "aceitava".
 *
 * @param initBlock o que inicializa o yt-dlp de verdade (por padrão
 *   `YoutubeDL.init(context)`). Injetável para testes JVM, onde não há
 *   Context Android.
 * @param freeSpaceBytes espaço livre (bytes) onde o motor extrai os
 *   binários, ou null se desconhecido. Injetável para testes.
 * @param wipeEngineDir apaga o diretório do motor
 *   (`noBackupFilesDir/youtubedl-android`) para o reparo após falha.
 * @param updateBlock atualiza o binário yt-dlp (GitHub, canal STABLE)
 *   ou null quando não há atualização pró-ativa (testes).
 * @param lastUpdateAttemptMs instante (epoch ms) da última tentativa de
 *   atualização, ou 0 se nunca houve.
 * @param recordUpdateAttempt registra o instante da tentativa de
 *   atualização (antes de tentar — falha de rede não gera retentativa
 *   a cada abertura do app).
 */
class YtDlpEngine(
    private val initBlock: () -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val freeSpaceBytes: () -> Long? = { null },
    private val wipeEngineDir: () -> Unit = {},
    private val updateBlock: (() -> YoutubeDL.UpdateStatus?)? = null,
    private val lastUpdateAttemptMs: () -> Long = { 0L },
    private val recordUpdateAttempt: (Long) -> Unit = {}
) {

    sealed interface State {
        /** Nunca iniciado. */
        data object Idle : State

        /** Inicialização em andamento (primeira execução pode levar segundos). */
        data object Initializing : State

        /** Pronto para extrair. */
        data object Ready : State

        /**
         * A inicialização falhou (transitório, devolvido por [awaitReady]
         * quando estourou o tempo de espera) — [error] é o motivo real.
         * Não é um estado guardado: a inicialização continua em segundo
         * plano e uma nova espera pode concluir depois.
         */
        data class Failed(val error: String) : State

        /**
         * A inicialização falhou de verdade e o motor está DESABILITADO
         * pelo resto do processo: [awaitReady] devolve isto na hora, sem
         * esperar, e [start] não tenta de novo. [error] é o motivo real,
         * em PT-BR. Só [retry] (explícito) tenta preparar de novo.
         */
        data class Disabled(val error: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val mutex = Mutex()
    private var initDeferred: Deferred<Result<Unit>>? = null

    /**
     * Dispara a inicialização em segundo plano (idempotente). Não faz
     * nada quando o motor já está desabilitado — sem retentativa
     * automática de uma falha definitiva.
     */
    fun start() {
        if (state.value is State.Disabled) return
        scope.launch { ensureInitialized() }
    }

    /**
     * Suspende até o yt-dlp ficar pronto.
     * @param timeoutMs tempo máximo de espera (padrão 60s — a primeira
     *   extração do Python/yt-dlp do APK pode levar alguns segundos).
     * @return [State.Ready], [State.Disabled] (na hora, sem esperar) se
     *   a inicialização falhou de verdade, ou [State.Failed] com o
     *   motivo real se a inicialização falhou ou estourou o tempo.
     */
    suspend fun awaitReady(timeoutMs: Long = 60_000): State {
        // Motor morto: não espera nada — o chamador (SocialExtractor)
        // devolve a falha na hora e o registro usa o extrator direto.
        if (state.value is State.Disabled) return state.value
        val deferred = ensureInitialized()
        return try {
            withTimeout(timeoutMs) { deferred.await() }
            state.value
        } catch (e: TimeoutCancellationException) {
            // A inicialização continua em segundo plano; uma nova chamada
            // a awaitReady() aguarda o mesmo Deferred e conclui depois.
            logWarn("awaitReady estourou o timeout de ${timeoutMs}ms; init continua em segundo plano.")
            State.Failed(
                "A preparação do extrator demorou demais (mais de ${timeoutMs / 1000} segundos). " +
                    "Na primeira vez pode levar um pouco — toque em \"Tentar novamente\" em alguns instantes."
            )
        }
    }

    /**
     * Tenta preparar o extrator de novo após uma falha. É a ÚNICA forma
     * de sair de [State.Disabled]: não há retentativa automática nem UI
     * que chame isto — é uma válvula de escape programática. Se a
     * inicialização ainda estiver em andamento (ou já pronta), só
     * aguarda — nunca dispara uma segunda inicialização concorrente.
     */
    suspend fun retry(): State {
        val current = state.value
        if (current is State.Initializing || current is State.Ready) {
            return awaitReady()
        }
        mutex.withLock {
            initDeferred = null
            _state.value = State.Idle
        }
        return awaitReady()
    }

    /** Devolve o Deferred único da inicialização, criando-o se preciso. */
    private suspend fun ensureInitialized(): Deferred<Result<Unit>> {
        initDeferred?.let { return it }
        return mutex.withLock {
            initDeferred ?: scope.async {
                _state.value = State.Initializing
                // v1.0.3: pré-checagem de espaço livre. O init descompacta
                // ~10 MB de Python + ~3 MB de yt-dlp (+ aria2c); abaixo de
                // 60 MB livres ele falha de qualquer jeito — melhor falhar
                // na hora com a mensagem certa do que com o genérico
                // "failed to initialize".
                val free = runCatching { freeSpaceBytes() }.getOrNull()
                val result: Result<Unit> = if (free != null && free < MIN_FREE_SPACE_BYTES) {
                    val mb = free / (1024 * 1024)
                    logWarn("Espaço interno insuficiente para preparar o extrator: ${mb} MB livres.")
                    Result.failure(
                        IllegalStateException(
                            "Espaço interno insuficiente para preparar o extrator " +
                                "($mb MB livres; precisa de ~60 MB)."
                        )
                    )
                } else {
                    // v1.0.3: REPARO após falha. O init_ytdlp() da
                    // biblioteca só copia o binário se o arquivo NÃO
                    // existir: uma cópia parcial (morta por falta de
                    // espaço, por exemplo) fica como binário corrompido
                    // que o init "aceita" — e o unzip do Python no meio
                    // pode deixar o diretório inconsistente. Apagar tudo
                    // e tentar UMA vez de novo resolve os dois casos.
                    val first = runCatching { initBlock() }
                    if (first.isSuccess) {
                        first
                    } else {
                        logWarn("Init falhou; apagando o diretório do motor e tentando de novo.", first.exceptionOrNull())
                        runCatching { wipeEngineDir() }
                        runCatching { initBlock() }
                    }
                }
                _state.value = result.fold(
                    onSuccess = {
                        logInfo("yt-dlp inicializado.")
                        // v1.0.3: atualização pró-ativa do yt-dlp (Seal):
                        // em segundo plano, no máximo 1x/24h, silenciosa.
                        maybeUpdateYtDlp()
                        State.Ready
                    },
                    onFailure = { e ->
                        // Falha DEFINITIVA: o motor fica desabilitado pelo
                        // resto do processo — sem loop de retentativas, sem
                        // banner. O app segue pelos caminhos diretos +
                        // NewPipe (ver o KDoc da classe).
                        logWarn("Falha ao inicializar o yt-dlp; motor desabilitado: ${e.message}", e)
                        State.Disabled(describeInitError(e))
                    }
                )
                result
            }.also { initDeferred = it }
        }
    }

    /**
     * v1.0.3 — atualização pró-ativa do yt-dlp, como o Seal faz:
     * `YoutubeDL.updateYoutubeDL(STABLE)` baixa o binário yt-dlp atual do
     * GitHub (releases) quando o empacotado (2023.03.04) está desatualizado.
     * No máximo 1 tentativa a cada 24h, em segundo plano, com falhas
     * silenciosas (sem rede, GitHub fora, timeout de 10s do download — o
     * app segue com o binário empacotado). O instante da tentativa é
     * registrado ANTES de tentar, para uma falha não gerar retentativa a
     * cada abertura do app. Nunca bloqueia análise nem download.
     */
    private fun maybeUpdateYtDlp() {
        val update = updateBlock ?: return
        val now = System.currentTimeMillis()
        val last = runCatching { lastUpdateAttemptMs() }.getOrDefault(0L)
        if (now - last < UPDATE_INTERVAL_MS) return
        runCatching { recordUpdateAttempt(now) }
        scope.launch {
            val status = runCatching { update() }.getOrNull()
            when (status) {
                YoutubeDL.UpdateStatus.DONE ->
                    logInfo("yt-dlp atualizado para a versão estável mais recente.")
                YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE ->
                    logInfo("yt-dlp já está na versão estável mais recente.")
                else ->
                    logWarn("Atualização pró-ativa do yt-dlp não concluiu (sem rede ou GitHub fora do ar).")
            }
        }
    }

    /**
     * Mensagem do motivo real da falha. A biblioteca engole a causa por
     * trás do genérico "failed to initialize" (ver o KDoc da classe),
     * então a cadeia de causas é incluída aqui — sem ela, o diagnóstico
     * no aparelho é impossível.
     */
    private fun describeInitError(e: Throwable): String {
        val detail = (e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName).trim()
        val causeDetail = generateSequence(e.cause) { it.cause }
            .mapNotNull { it.message?.takeIf { msg -> msg.isNotBlank() }?.trim() }
            .firstOrNull { it != detail }
        val full = if (causeDetail != null) "$detail ($causeDetail)" else detail
        return "Não consegui preparar o extrator (yt-dlp): $full"
    }

    /**
     * Logs protegidos: em testes JVM o `android.util.Log` é stub e lança
     * RuntimeException — o runCatching mantém o motor testável fora do Android.
     */
    private fun logInfo(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private fun logWarn(message: String, e: Throwable? = null) {
        runCatching { Log.w(TAG, message, e) }
    }

    companion object {
        private const val TAG = "YtDlpEngine"

        /**
         * Espaço livre mínimo (bytes) para extrair Python (~10 MB) +
         * yt-dlp (~3 MB) + aria2c. Abaixo disso o init falha de qualquer
         * jeito — a pré-checagem devolve o erro certo em vez do genérico
         * "failed to initialize".
         */
        const val MIN_FREE_SPACE_BYTES = 60L * 1024 * 1024

        /** Intervalo mínimo entre tentativas de atualização do yt-dlp (24h). */
        const val UPDATE_INTERVAL_MS = 24L * 60 * 60 * 1000

        /** SharedPreferences do motor (só o instante da última atualização). */
        private const val PREFS_NAME = "ytdlp_engine_prefs"
        private const val PREF_LAST_UPDATE_ATTEMPT_MS = "last_update_attempt_ms"

        @Volatile
        private var instance: YtDlpEngine? = null

        /** Singleton do processo — a única instância que chama YoutubeDL.init. */
        fun get(context: Context): YtDlpEngine = instance ?: synchronized(this) {
            instance ?: YtDlpEngine(
                initBlock = {
                    val appContext = context.applicationContext
                    YoutubeDL.init(appContext)
                    // v1.0.5: o FFmpeg do youtubedl-android NUNCA era
                    // inicializado. Sem FFmpeg.init() o yt-dlp não consegue
                    // mesclar vídeo + áudio separados (DASH) e, com o seletor
                    // "bv+ba/b", caía para o formato único "b" — no YouTube
                    // é o progressivo 360p. Falha aqui não derruba o motor
                    // (o download ainda funciona pelo caminho direto + o
                    // FFmpegKit do app), mas é registrada.
                    runCatching { com.yausername.ffmpeg.FFmpeg.getInstance().init(appContext) }
                        .onFailure { runCatching { Log.w(TAG, "Falha ao inicializar o FFmpeg do yt-dlp (merge pelo yt-dlp indisponível).", it) } }
                    // v1.0.3 (Seal): o aria2c é inicializado à parte, no
                    // App.onCreate dele. Melhor esforço aqui: se a
                    // extração do aria2c falhar, o motor continua Ready
                    // (o download via yt-dlp cai para o caminho OkHttp).
                    runCatching { com.yausername.aria2c.Aria2c.getInstance().init(appContext) }
                        .onFailure { runCatching { Log.w(TAG, "Falha ao inicializar o aria2c (download via yt-dlp indisponível).", it) } }
                },
                freeSpaceBytes = { context.noBackupFilesDir.usableSpace },
                wipeEngineDir = {
                    runCatching {
                        java.io.File(context.noBackupFilesDir, YoutubeDL.baseName)
                            .deleteRecursively()
                    }
                },
                updateBlock = {
                    YoutubeDL.updateYoutubeDL(
                        context.applicationContext,
                        YoutubeDL.UpdateChannel.STABLE
                    )
                },
                lastUpdateAttemptMs = {
                    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .getLong(PREF_LAST_UPDATE_ATTEMPT_MS, 0L)
                },
                recordUpdateAttempt = { now ->
                    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putLong(PREF_LAST_UPDATE_ATTEMPT_MS, now).apply()
                }
            ).also { instance = it }
        }

        /** Para testes JVM: cria um motor com um initBlock falso. */
        fun createForTest(
            initBlock: () -> Unit,
            scope: CoroutineScope,
            freeSpaceBytes: () -> Long? = { null },
            wipeEngineDir: () -> Unit = {},
            updateBlock: (() -> YoutubeDL.UpdateStatus?)? = null,
            lastUpdateAttemptMs: () -> Long = { 0L },
            recordUpdateAttempt: (Long) -> Unit = {}
        ): YtDlpEngine = YtDlpEngine(
            initBlock,
            scope,
            freeSpaceBytes,
            wipeEngineDir,
            updateBlock,
            lastUpdateAttemptMs,
            recordUpdateAttempt
        )
    }
}
