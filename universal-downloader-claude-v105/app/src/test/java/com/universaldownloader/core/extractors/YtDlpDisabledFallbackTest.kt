package com.universaldownloader.core.extractors

import android.content.Context
import android.content.ContextWrapper
import com.universaldownloader.core.VideoExtractor
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Testes de regressão da rodada 2 (v1.0.1 no aparelho do usuário):
 * o `YoutubeDL.init()` falhava SEMPRE, o banner vermelho "Falha ao
 * preparar o extrator" ficava persistente no topo e o erro do yt-dlp
 * sobrescrevia o erro honesto do extrator direto do Facebook.
 *
 * O que estes testes provam, com o init do yt-dlp simulado como falho:
 * (a) o motor fica [YtDlpEngine.State.Disabled] sem travar
 *     (ver [YtDlpEngineTest.failedInitDisablesEnginePermanentlyWithoutRetrying]);
 * (b) o [SocialExtractor] retorna RÁPIDO com `canFallback=true` e
 *     `engineUnavailable=true` quando o motor está desabilitado — nunca
 *     espera 60s, nunca é definitivo;
 * (c) o [ExtractorRegistryImpl] devolve o resultado do extrator DIRETO
 *     para Facebook/X/Pinterest quando o yt-dlp está morto — a falha de
 *     motor indisponível nunca sobrescreve uma falha anterior com mais
 *     informação; ela só aparece quando não há outra falha na cadeia
 *     (ex.: TikTok/Instagram, que só têm o yt-dlp).
 *
 * Nada aqui toca na rede de verdade: o extrator direto é um stub e o
 * [SocialExtractor] retorna antes de qualquer chamada HTTP quando o
 * motor está desabilitado.
 */
class YtDlpDisabledFallbackTest {

    /**
     * Context mínimo para testes JVM: o [SocialExtractor] só lê
     * `applicationContext` (usado no `updateYoutubeDL`, que nunca é
     * alcançado com o motor desabilitado). `ContextWrapper` já implementa
     * os ~100 métodos abstratos de [Context] delegando para a base — com
     * base nula e `getApplicationContext()` sobrescrito, nada mais é
     * tocado. (`android.test.mock.MockContext` NÃO existe no android.jar
     * do SDK 35 usado para compilar os testes JVM.)
     *
     * Instanciado via [Unsafe.allocateInstance]: no android.jar usado
     * pelos testes JVM, o construtor de `Context` lança
     * `RuntimeException("Stub!")` — nenhum `Context` pode ser construído
     * normalmente aqui. A instância alocada tem os campos em zero/null,
     * o que é seguro porque o [SocialExtractor] só lê
     * `applicationContext`, sobrescrito para devolver a própria
     * instância, sem tocar na base nula.
     */
    private class FakeContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private fun fakeContext(): Context {
        // `sun.misc.Unsafe` NÃO pode ser referenciado em tempo de
        // compilação: os testes JVM do Android compilam com `-no-jdk`
        // (só o android.jar está no classpath) e `sun.*` não existe lá.
        // Em tempo de execução o teste roda na JVM de verdade, onde
        // `sun.misc.Unsafe` existe — por isso o acesso é via
        // Class.forName, com exatamente o mesmo comportamento.
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(unsafe, FakeContext::class.java) as Context
    }

    private fun testScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Motor já desabilitado: o init falso sempre lança exceção. */
    private suspend fun disabledEngine(): YtDlpEngine {
        val engine = YtDlpEngine.createForTest(
            initBlock = { throw IllegalStateException("failed to initialize (simulado)") },
            scope = testScope()
        )
        val state = engine.awaitReady()
        assertTrue("Motor deveria estar Disabled: $state", state is YtDlpEngine.State.Disabled)
        return engine
    }

    private class StubExtractor(
        private val supportedMarker: String,
        private val result: ExtractionResult
    ) : VideoExtractor {
        override fun supports(url: String): Boolean = url.contains(supportedMarker)
        override suspend fun extract(url: String): ExtractionResult = result
    }

    // ------------------------------------------------------- (b) Social ---

    @Test
    fun socialExtractorReturnsImmediatelyWhenEngineDisabled() = runBlocking {
        val engine = disabledEngine()
        val extractor = SocialExtractor(fakeContext(), OkHttpClient(), engine)
        val url = "https://www.facebook.com/share/v/1FUD3Gpqsp/"

        val startedAt = System.nanoTime()
        val result = extractor.extract(url)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertTrue("Deveria ser Failure: $result", result is ExtractionResult.Failure)
        val failure = result as ExtractionResult.Failure
        assertTrue("Mensagem deveria ser a curta de motor indisponível, veio: ${failure.message}", failure.message.contains("yt-dlp indisponível"))
        assertTrue("Falha deveria permitir fallback (nunca definitiva)", failure.canFallback)
        assertTrue("Falha deveria estar marcada como engineUnavailable", failure.engineUnavailable)
        assertTrue("Não deveria esperar (levou ${elapsedMs}ms)", elapsedMs < 5_000)
    }

    @Test
    fun socialExtractorWithDisabledEngineFailsFastForTikTokToo() = runBlocking {
        val engine = disabledEngine()
        val extractor = SocialExtractor(fakeContext(), OkHttpClient(), engine)

        val startedAt = System.nanoTime()
        val result = extractor.extract("https://www.tiktok.com/@user/video/123456789")
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertTrue("Deveria ser Failure: $result", result is ExtractionResult.Failure)
        val failure = result as ExtractionResult.Failure
        assertTrue(failure.canFallback)
        assertTrue(failure.engineUnavailable)
        assertTrue("Não deveria esperar (levou ${elapsedMs}ms)", elapsedMs < 5_000)
    }

    // ------------------------------------------- (c) registro / fallback ---

    /**
     * O caso do vídeo do aparelho: Facebook `facebook.com/share/v/...`,
     * extrator direto primeiro (falha honesta, canFallback) e Social
     * com o yt-dlp morto depois. O registro tem que devolver a falha
     * DO DIRETO — nunca "yt-dlp indisponível".
     */
    @Test
    fun registryReturnsDirectFailureForFacebookShareLinkWhenYtDlpIsDead() = runBlocking {
        val engine = disabledEngine()
        val directFailure = ExtractionResult.Failure(
            "Não foi possível acessar o Facebook. Verifique a sua conexão e tente novamente.",
            platform = Platform.FACEBOOK,
            canFallback = true
        )
        val registry = ExtractorRegistryImpl(
            listOf(
                StubExtractor("facebook.com", directFailure),
                SocialExtractor(fakeContext(), OkHttpClient(), engine)
            )
        )
        val result = registry.extract("https://www.facebook.com/share/v/1FUD3Gpqsp/")
        assertTrue("Deveria ser Failure: $result", result is ExtractionResult.Failure)
        val failure = result as ExtractionResult.Failure
        assertEquals(
            "O registro deveria devolver a falha do extrator direto, veio: ${failure.message}",
            directFailure.message,
            failure.message
        )
        assertTrue("A falha devolvida não deveria ser de motor indisponível", !failure.engineUnavailable)
    }

    @Test
    fun registryReturnsDirectFailureForXAndPinterestWhenYtDlpIsDead() = runBlocking {
        val engineFailure = ExtractionResult.Failure(
            SocialExtractor.ENGINE_UNAVAILABLE_MESSAGE,
            platform = Platform.X,
            canFallback = true,
            engineUnavailable = true
        )
        for ((url, directMessage) in listOf(
            "https://x.com/user/status/123" to "Este tweet não tem vídeo público para baixar.",
            "https://www.pinterest.com/pin/123/" to "Não foi possível encontrar o vídeo neste pin do Pinterest."
        )) {
            val registry = ExtractorRegistryImpl(
                listOf(
                    StubExtractor(url.substringAfter("https://").substringBefore("/"), ExtractionResult.Failure(directMessage, canFallback = true)),
                    StubExtractor(url.substringAfter("https://").substringBefore("/"), engineFailure)
                )
            )
            val result = registry.extract(url)
            assertTrue("Deveria ser Failure para $url: $result", result is ExtractionResult.Failure)
            assertEquals(
                "O registro deveria devolver a falha do direto para $url",
                directMessage,
                (result as ExtractionResult.Failure).message
            )
        }
    }

    /**
     * Sem falha anterior na cadeia (TikTok só tem o yt-dlp), a falha de
     * motor indisponível É devolvida — é o erro honesto que resta.
     */
    @Test
    fun registryReturnsEngineUnavailableWhenNoOtherFailureExists() = runBlocking {
        val engine = disabledEngine()
        val registry = ExtractorRegistryImpl(
            listOf(SocialExtractor(fakeContext(), OkHttpClient(), engine))
        )
        val result = registry.extract("https://www.tiktok.com/@user/video/123456789")
        assertTrue("Deveria ser Failure: $result", result is ExtractionResult.Failure)
        val failure = result as ExtractionResult.Failure
        assertTrue("Deveria ser a falha de motor indisponível, veio: ${failure.message}", failure.engineUnavailable)
        assertTrue(failure.message.contains("yt-dlp indisponível"))
    }

    // --------------------------------- link do vídeo: share + supports ---

    @Test
    fun facebookShareVideoLinkIsRecognizedAsShareLinkAndSupportedDirectly() {
        val url = "https://www.facebook.com/share/v/1FUD3Gpqsp/"
        assertTrue("O link do vídeo deveria ser reconhecido como share link", ShareLinkResolver(OkHttpClient()).isShareLink(url))
        assertTrue("O extrator direto deveria suportar o link do vídeo", DirectSocialExtractor(OkHttpClient()).supports(url))
        assertTrue("O SocialExtractor deveria suportar o link do vídeo", SocialExtractor(fakeContext(), OkHttpClient(), idleEngine()).supports(url))
    }

    /** Motor qualquer, nunca iniciado (o estado não importa para `supports()`). */
    private fun idleEngine(): YtDlpEngine = YtDlpEngine.createForTest(
        initBlock = {},
        scope = testScope()
    )
}
