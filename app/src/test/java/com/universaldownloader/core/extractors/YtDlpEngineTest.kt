package com.universaldownloader.core.extractors

import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Testes JVM do [YtDlpEngine] com init falso (sem Android, sem yt-dlp real).
 *
 * O que estes testes provam — e que era o bug no aparelho:
 * - Vários chamadores concorrentes compartilham UMA ÚNICA inicialização
 *   (antes, Application + SocialExtractor chamavam `YoutubeDL.init()` ao
 *   mesmo tempo e a corrida corrompia a inicialização).
 * - Falha de inicialização DESABILITA o motor permanentemente (sem
 *   retentativa automática, sem travar): `awaitReady()` devolve
 *   [YtDlpEngine.State.Disabled] na hora e `start()` não tenta de novo.
 *   Só um [YtDlpEngine.retry] explícito tenta preparar de novo.
 * - `awaitReady()` espera a inicialização concluir (timeout generoso) em
 *   vez de falhar na hora; se estourar o tempo, a inicialização continua
 *   em segundo plano e uma nova espera conclui depois.
 *
 * O caminho do YouTube (NewPipe) NÃO depende deste motor: o
 * `ExtractionRealTest` (YouTube Big Buck Bunny) roda num processo JVM onde
 * `YoutubeDL.init` nunca é chamado — e passa. Ou seja, mesmo com o
 * yt-dlp despreparado, o YouTube analisa.
 */
class YtDlpEngineTest {

    private fun testScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    fun concurrentAwaitersShareSingleInit() = runBlocking {
        val calls = AtomicInteger(0)
        val engine = YtDlpEngine.createForTest(
            initBlock = { Thread.sleep(300); calls.incrementAndGet() },
            scope = testScope()
        )
        val results = (1..10).map { async { engine.awaitReady(timeoutMs = 10_000) } }.awaitAll()
        assertTrue("Todos deveriam ficar Ready: $results", results.all { it is YtDlpEngine.State.Ready })
        assertEquals("init deveria rodar exatamente 1 vez", 1, calls.get())
    }

    /**
     * v1.0.3: o motor agora REPARA sozinho uma falha transitória (apaga o
     * diretório e tenta de novo). Este teste cobre o caso em que o reparo
     * TAMBÉM falha: aí sim o motor desabilita — e só um retry() explícito
     * tenta de novo (e recupera).
     */
    @Test
    fun failedInitDisablesEngineAndRetrySucceeds() = runBlocking {
        val calls = AtomicInteger(0)
        val engine = YtDlpEngine.createForTest(
            initBlock = {
                // Falha nas 2 primeiras chamadas (original + reparo),
                // funciona na 3ª (o retry explícito).
                if (calls.incrementAndGet() <= 2) throw IllegalStateException("disco cheio (simulado)")
            },
            scope = testScope()
        )
        val first = engine.awaitReady()
        assertTrue("Primeira tentativa deveria desabilitar o motor: $first", first is YtDlpEngine.State.Disabled)
        val error = (first as YtDlpEngine.State.Disabled).error
        assertTrue("Erro deveria trazer o motivo real ('disco cheio'), veio: $error", error.contains("disco cheio"))
        assertEquals("init deveria ter rodado 2 vezes (falha + reparo)", 2, calls.get())

        val second = engine.retry()
        assertTrue("Retry deveria ficar Ready: $second", second is YtDlpEngine.State.Ready)
        assertEquals("init deveria ter rodado 3 vezes no total", 3, calls.get())
    }

    /**
     * O bug da v1.0.1 no aparelho: `YoutubeDL.init()` falhava SEMPRE e
     * cada análise esperava até 60s e devolvia o erro do yt-dlp. Agora
     * a falha desabilita o motor de vez: `awaitReady()` devolve
     * Disabled na hora (sem esperar), `start()` não tenta de novo e o
     * estado fica Disabled — sem travar, sem loop de retentativas.
     * v1.0.3: cada tentativa de init roda 2 vezes (original + reparo),
     * então as contagens aqui são 2/2/4 — o comportamento (desabilitar
     * sem retentativa automática) é o mesmo.
     */
    @Test
    fun failedInitDisablesEnginePermanentlyWithoutRetrying() = runBlocking {
        val calls = AtomicInteger(0)
        val engine = YtDlpEngine.createForTest(
            initBlock = {
                calls.incrementAndGet()
                throw IllegalStateException("failed to initialize (simulado)")
            },
            scope = testScope()
        )
        val first = engine.awaitReady()
        assertTrue("Deveria desabilitar o motor: $first", first is YtDlpEngine.State.Disabled)
        assertTrue("Estado guardado deveria ser Disabled", engine.state.value is YtDlpEngine.State.Disabled)
        assertEquals("init deveria ter rodado 2 vezes (falha + reparo)", 2, calls.get())

        // Segunda espera: devolve Disabled NA HORA, sem esperar os 60s.
        val startedAt = System.nanoTime()
        val second = engine.awaitReady(timeoutMs = 60_000)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("Segunda espera deveria ser Disabled: $second", second is YtDlpEngine.State.Disabled)
        assertTrue("Não deveria esperar (levou ${elapsedMs}ms)", elapsedMs < 5_000)

        // start() de novo não retenta: o motor continua morto com 2 chamadas.
        engine.start()
        kotlinx.coroutines.delay(200)
        assertEquals("start() não deveria retentar o init", 2, calls.get())
        assertTrue("Estado deveria continuar Disabled", engine.state.value is YtDlpEngine.State.Disabled)

        // Só um retry() explícito tenta de novo — e se falhar, desabilita de novo.
        val retried = engine.retry()
        assertTrue("Retry com init sempre falhando deveria voltar Disabled: $retried", retried is YtDlpEngine.State.Disabled)
        assertEquals("retry() deveria ter rodado o init 2 vezes a mais (falha + reparo)", 4, calls.get())
    }

    /**
     * A causa real da falha (a biblioteca engole tudo atrás do genérico
     * "failed to initialize") aparece na mensagem guardada — sem ela o
     * diagnóstico no aparelho é impossível.
     */
    @Test
    fun failedInitKeepsRealCauseInMessage() = runBlocking {
        val engine = YtDlpEngine.createForTest(
            initBlock = {
                throw IllegalStateException(
                    "failed to initialize",
                    java.io.IOException("No space left on device (simulado)")
                )
            },
            scope = testScope()
        )
        val result = engine.awaitReady()
        assertTrue("Deveria desabilitar: $result", result is YtDlpEngine.State.Disabled)
        val error = (result as YtDlpEngine.State.Disabled).error
        assertTrue("Mensagem deveria trazer a causa real, veio: $error", error.contains("No space left on device"))
    }

    @Test
    fun awaitReadyTimesOutButInitContinuesInBackground() = runBlocking {
        val engine = YtDlpEngine.createForTest(
            initBlock = { Thread.sleep(2000) },
            scope = testScope()
        )
        val timedOut = engine.awaitReady(timeoutMs = 200)
        assertTrue("Deveria estourar o timeout: $timedOut", timedOut is YtDlpEngine.State.Failed)
        val timeoutError = (timedOut as YtDlpEngine.State.Failed).error
        assertTrue("Mensagem deveria falar de demora, veio: $timeoutError", timeoutError.contains("demorou"))

        // A inicialização continua em segundo plano: uma nova espera conclui.
        val ready = engine.awaitReady(timeoutMs = 10_000)
        assertTrue("Segunda espera deveria ficar Ready: $ready", ready is YtDlpEngine.State.Ready)
    }

    @Test
    fun startIsIdempotent() = runBlocking {
        val calls = AtomicInteger(0)
        val engine = YtDlpEngine.createForTest(
            initBlock = { Thread.sleep(100); calls.incrementAndGet() },
            scope = testScope()
        )
        engine.start()
        engine.start()
        val state = engine.awaitReady(timeoutMs = 10_000)
        assertTrue("Deveria ficar Ready: $state", state is YtDlpEngine.State.Ready)
        assertEquals("init deveria rodar exatamente 1 vez", 1, calls.get())
    }

    // ---- v1.0.3 (estudo do Seal) ----

    /**
     * REPARO após falha: o `init_ytdlp()` da biblioteca só copia o
     * binário se o arquivo NÃO existir — uma cópia parcial morta no meio
     * ficava como binário corrompido para sempre. Agora o motor apaga o
     * diretório e tenta UMA vez de novo antes de desabilitar.
     */
    @Test
    fun failedInitWipesDirAndRetriesOnce() = runBlocking {
        val calls = AtomicInteger(0)
        val wipes = AtomicInteger(0)
        val engine = YtDlpEngine.createForTest(
            initBlock = {
                if (calls.incrementAndGet() == 1) throw IllegalStateException("failed to initialize (simulado)")
            },
            scope = testScope(),
            wipeEngineDir = { wipes.incrementAndGet() }
        )
        val state = engine.awaitReady(timeoutMs = 10_000)
        assertTrue("Após o reparo deveria ficar Ready: $state", state is YtDlpEngine.State.Ready)
        assertEquals("init deveria ter rodado 2 vezes (falha + reparo)", 2, calls.get())
        assertEquals("O diretório deveria ter sido apagado 1 vez", 1, wipes.get())
    }

    @Test
    fun failedInitAfterRepairDisablesEngine() = runBlocking {
        val calls = AtomicInteger(0)
        val wipes = AtomicInteger(0)
        val engine = YtDlpEngine.createForTest(
            initBlock = {
                calls.incrementAndGet()
                throw IllegalStateException("failed to initialize (simulado)")
            },
            scope = testScope(),
            wipeEngineDir = { wipes.incrementAndGet() }
        )
        val state = engine.awaitReady(timeoutMs = 10_000)
        assertTrue("Após falha no reparo deveria desabilitar: $state", state is YtDlpEngine.State.Disabled)
        assertEquals("init deveria ter rodado 2 vezes (falha + reparo)", 2, calls.get())
        assertEquals("O diretório deveria ter sido apagado 1 vez", 1, wipes.get())
    }

    /**
     * PRÉ-CHECAGEM DE ESPAÇO: abaixo de 60 MB livres o init nem é
     * tentado — o erro é claro ("espaço insuficiente") em vez do
     * genérico "failed to initialize".
     */
    @Test
    fun lowFreeSpaceFailsFastWithoutTryingInit() = runBlocking {
        val calls = AtomicInteger(0)
        val engine = YtDlpEngine.createForTest(
            initBlock = { calls.incrementAndGet() },
            scope = testScope(),
            freeSpaceBytes = { 10L * 1024 * 1024 } // 10 MB livres
        )
        val state = engine.awaitReady(timeoutMs = 10_000)
        assertTrue("Deveria desabilitar por falta de espaço: $state", state is YtDlpEngine.State.Disabled)
        val error = (state as YtDlpEngine.State.Disabled).error
        assertTrue("Erro deveria falar de espaço, veio: $error", error.contains("Espaço"))
        assertEquals("init nunca deveria ter sido chamado", 0, calls.get())
    }

    @Test
    fun enoughFreeSpaceAllowsInit() = runBlocking {
        val calls = AtomicInteger(0)
        val engine = YtDlpEngine.createForTest(
            initBlock = { calls.incrementAndGet() },
            scope = testScope(),
            freeSpaceBytes = { 500L * 1024 * 1024 } // 500 MB livres
        )
        val state = engine.awaitReady(timeoutMs = 10_000)
        assertTrue("Deveria ficar Ready: $state", state is YtDlpEngine.State.Ready)
        assertEquals("init deveria ter rodado 1 vez", 1, calls.get())
    }

    /**
     * ATUALIZAÇÃO PRÓ-ATIVA do yt-dlp (Seal): após o init dar certo, o
     * motor tenta atualizar o binário (GitHub, STABLE) no máximo 1x/24h,
     * em segundo plano. A tentativa é registrada ANTES de tentar.
     */
    @Test
    fun proactiveUpdateRunsOnceAfterReadyWhenOverdue() = runBlocking {
        val updates = AtomicInteger(0)
        var recordedAt = 0L
        val engine = YtDlpEngine.createForTest(
            initBlock = {},
            scope = testScope(),
            updateBlock = { updates.incrementAndGet(); YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE },
            lastUpdateAttemptMs = { 0L }, // nunca tentou
            recordUpdateAttempt = { recordedAt = it }
        )
        val state = engine.awaitReady(timeoutMs = 10_000)
        assertTrue("Deveria ficar Ready: $state", state is YtDlpEngine.State.Ready)
        // A atualização roda em segundo plano: aguarda um pouco.
        repeat(20) {
            if (updates.get() > 0) return@repeat
            kotlinx.coroutines.delay(100)
        }
        assertEquals("A atualização deveria ter rodado 1 vez", 1, updates.get())
        assertTrue("A tentativa deveria ter sido registrada", recordedAt > 0L)
    }

    @Test
    fun proactiveUpdateSkippedWhenAttemptedRecently() = runBlocking {
        val updates = AtomicInteger(0)
        val engine = YtDlpEngine.createForTest(
            initBlock = {},
            scope = testScope(),
            updateBlock = { updates.incrementAndGet(); YoutubeDL.UpdateStatus.DONE },
            lastUpdateAttemptMs = { System.currentTimeMillis() }, // tentou agora
            recordUpdateAttempt = {}
        )
        val state = engine.awaitReady(timeoutMs = 10_000)
        assertTrue("Deveria ficar Ready: $state", state is YtDlpEngine.State.Ready)
        kotlinx.coroutines.delay(500)
        assertEquals("A atualização NÃO deveria rodar (tentativa recente)", 0, updates.get())
    }

    @Test
    fun proactiveUpdateFailureDoesNotBreakReadyState() = runBlocking {
        val engine = YtDlpEngine.createForTest(
            initBlock = {},
            scope = testScope(),
            updateBlock = { throw java.io.IOException("sem rede (simulado)") },
            lastUpdateAttemptMs = { 0L },
            recordUpdateAttempt = {}
        )
        val state = engine.awaitReady(timeoutMs = 10_000)
        assertTrue("Falha na atualização não deveria tirar o Ready: $state", state is YtDlpEngine.State.Ready)
        assertTrue("Estado deveria continuar Ready", engine.state.value is YtDlpEngine.State.Ready)
    }

    // ---------------------------------------------- v1.0.8: uso x update ---

    @Test
    fun updateWaitsForActiveUseAndNeverOverlaps() = runBlocking {
        val inUse = java.util.concurrent.atomic.AtomicBoolean(false)
        val overlapped = java.util.concurrent.atomic.AtomicBoolean(false)
        val engine = YtDlpEngine.createForTest(
            initBlock = {},
            scope = testScope(),
            updateBlock = {
                if (inUse.get()) overlapped.set(true)
                YoutubeDL.UpdateStatus.DONE
            },
            lastUpdateAttemptMs = { System.currentTimeMillis() } // sem update automático
        )
        assertTrue(engine.awaitReady(10_000) is YtDlpEngine.State.Ready)
        val use = async(Dispatchers.Default) {
            engine.withEngine {
                inUse.set(true)
                kotlinx.coroutines.delay(800)
                inUse.set(false)
            }
        }
        kotlinx.coroutines.delay(100)
        val status = engine.updateNow()
        use.await()
        assertEquals(YoutubeDL.UpdateStatus.DONE, status)
        assertTrue("A atualização nunca pode rodar durante um uso do yt-dlp", !overlapped.get())
    }

    @Test
    fun repairWipesAndReinitializes() = runBlocking {
        val inits = java.util.concurrent.atomic.AtomicInteger(0)
        val wipes = java.util.concurrent.atomic.AtomicInteger(0)
        val engine = YtDlpEngine.createForTest(
            initBlock = { inits.incrementAndGet() },
            scope = testScope(),
            wipeEngineDir = { wipes.incrementAndGet() }
        )
        assertTrue(engine.awaitReady(10_000) is YtDlpEngine.State.Ready)
        val state = engine.repair()
        assertTrue("Reparo deveria terminar Ready: $state", state is YtDlpEngine.State.Ready)
        assertEquals("Reparo apaga o diretório 1x", 1, wipes.get())
        assertEquals("Init original + reinit do reparo", 2, inits.get())
    }

    @Test
    fun brokenInstallDetection() {
        assertTrue(YtDlpEngine.looksLikeBrokenInstall("Cannot run program \"python\": error=2, No such file or directory"))
        assertTrue(YtDlpEngine.looksLikeBrokenInstall("ModuleNotFoundError: No module named 'yt_dlp'"))
        assertTrue(!YtDlpEngine.looksLikeBrokenInstall("ERROR: [youtube] abc: Sign in to confirm you're not a bot"))
    }

    @Test
    fun maybeUpdateRespectsDailyInterval() = runBlocking {
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        var last = 0L
        val engine = YtDlpEngine.createForTest(
            initBlock = {},
            scope = testScope(),
            updateBlock = { calls.incrementAndGet(); YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE },
            lastUpdateAttemptMs = { last },
            recordUpdateAttempt = { last = it }
        )
        assertTrue(engine.awaitReady(10_000) is YtDlpEngine.State.Ready)
        kotlinx.coroutines.delay(300) // update automático pós-init
        engine.maybeUpdate()
        engine.maybeUpdate()
        kotlinx.coroutines.delay(300)
        assertEquals("No máximo 1 atualização por 24h", 1, calls.get())
    }
}
