package com.universaldownloader.core.extractors

import com.universaldownloader.core.model.ExtractionResult
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.net.Authenticator
import java.net.PasswordAuthentication
import java.util.concurrent.TimeUnit

/**
 * Teste de EXTRAÇÃO REAL (rede de verdade, sem mocks).
 *
 * - YouTube: "Big Buck Bunny" oficial do Blender (domínio público),
 *   https://www.youtube.com/watch?v=aqz-KE-bpKQ — via NewPipeExtractor.
 *   Verifica título, duração e formatos com alturas ≤ 2160.
 * - Link direto: trailer do Sintel (Blender, CC-BY) servido pelo W3C,
 *   https://media.w3.org/2010/05/sintel/trailer.mp4 — via DirectExtractor.
 *   (O bucket de amostras do Google citado no README — gtv-videos-bucket —
 *   passou a responder 403 AccessDenied para chamadas anônimas em
 *   2026-12-06, por isso o fallback é o espelho do W3C.)
 *
 * Estes testes precisam de internet e podem falhar se o YouTube/Google
 * bloquear o acesso a partir desta rede — nesse caso o relatório de
 * verificação registra a falha honestamente, sem fingir que passou.
 */
class ExtractionRealTest {

    companion object {
        /**
         * O OkHttp usa o ProxySelector padrão da JVM (que lê
         * http/https.proxyHost das system properties) e autentica no proxy
         * via java.net.Authenticator. Sem um Authenticator instalado, o
         * proxy responde 407 e a extração falha. As credenciais vêm das
         * system properties repassadas pelo Gradle (ver app/build.gradle.kts
         * — tasks.withType<Test>); nunca são escritas neste arquivo.
         */
        @JvmStatic
        @BeforeClass
        fun installProxyAuthenticator() {
            val user = System.getProperty("http.proxyUser")
                ?: System.getProperty("https.proxyUser")
            val password = System.getProperty("http.proxyPassword")
                ?: System.getProperty("https.proxyPassword")
            if (!user.isNullOrBlank() && !password.isNullOrBlank()) {
                Authenticator.setDefault(object : Authenticator() {
                    override fun getPasswordAuthentication(): PasswordAuthentication =
                        PasswordAuthentication(user, password.toCharArray())
                })
                println("Proxy auth instalado para o usuário '$user'")
            } else {
                println("Sem credenciais de proxy nas system properties; seguindo sem auth")
            }
        }
    }

    private fun httpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    @Test
    fun youtubeBigBuckBunny_returnsTitleDurationAndFormatsUpTo2160() = runBlocking {
        val url = "https://www.youtube.com/watch?v=aqz-KE-bpKQ"
        val result = YouTubeExtractor().extract(url)

        // fail() do JUnit retorna Unit (void Java) — o `when` inferiria
        // Any? para `info`. throw AssertionError é Nothing: o tipo fica
        // VideoInfo e a falha continua sendo registrada como falha de teste.
        val info = when (result) {
            is ExtractionResult.Success -> result.info
            is ExtractionResult.Failure -> throw AssertionError(
                "Extração do YouTube falhou: ${result.message} (needsLogin=${result.needsLogin})"
            )
        }
        println("YouTube: title='${info.title}' author='${info.author}' duration=${info.durationSeconds}s")
        println("YouTube: videoFormats=${info.videoFormats.map { it.qualityLabel }} audioFormats=${info.audioFormats.map { it.bitrateKbps }}")

        assertTrue("Título vazio", info.title.isNotBlank())
        assertTrue("Título inesperado: '${info.title}'", info.title.contains("Big Buck Bunny", ignoreCase = true))
        assertTrue("Duração deve ser > 0 (veio ${info.durationSeconds})", info.durationSeconds > 0)
        assertTrue("Nenhum formato de vídeo retornado", info.videoFormats.isNotEmpty())
        assertTrue(
            "Alturas acima de 2160: ${info.videoFormats.map { it.height }}",
            info.videoFormats.all { it.height in 1..2160 }
        )
        assertTrue(
            "Nenhum formato de vídeo com URL: ${info.videoFormats}",
            info.videoFormats.all { it.url.startsWith("http") }
        )
    }

    @Test
    fun directMp4_returnsTitleAndOriginalFormat() = runBlocking {
        val url = "https://media.w3.org/2010/05/sintel/trailer.mp4"
        val result = DirectExtractor(httpClient()).extract(url)

        val info = when (result) {
            is ExtractionResult.Success -> result.info
            is ExtractionResult.Failure -> throw AssertionError(
                "Extração direta falhou: ${result.message}"
            )
        }
        println("Direto: title='${info.title}' formats=${info.videoFormats.map { "${it.qualityLabel} (${it.mimeType}, ${it.sizeBytes} bytes)" }}")

        assertTrue("Título vazio", info.title.isNotBlank())
        assertEquals("Deveria haver exatamente 1 formato (Original)", 1, info.videoFormats.size)
        val format = info.videoFormats.first()
        assertEquals("Original", format.qualityLabel)
        assertTrue("MIME deveria ser video/mp4 (veio ${format.mimeType})", format.mimeType.startsWith("video/"))
        assertTrue("Tamanho deveria ser informado pelo servidor", (format.sizeBytes ?: 0L) > 0)
        assertEquals(url, format.url)
    }
}
