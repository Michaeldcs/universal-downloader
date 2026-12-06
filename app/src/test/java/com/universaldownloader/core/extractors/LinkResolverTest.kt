package com.universaldownloader.core.extractors

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.net.Authenticator
import java.net.PasswordAuthentication
import java.util.concurrent.TimeUnit

/**
 * Testes do [ShareLinkResolver] (links de compartilhamento do Facebook).
 *
 * - Classificação de atalhos (sem rede).
 * - Resolução de redirecionamentos HTTP (rede de verdade, via httpbin).
 *
 * O proxy do sandbox é o mesmo padrão do `ExtractionRealTest`: as
 * credenciais vêm das system properties repassadas pelo Gradle e nunca
 * são escritas neste arquivo.
 */
class LinkResolverTest {

    companion object {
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
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    @Test
    fun isShareLink_recognizesFacebookShareAndFbWatch() {
        val resolver = ShareLinkResolver(httpClient())
        assertTrue(resolver.isShareLink("https://www.facebook.com/share/r/abc123/"))
        assertTrue(resolver.isShareLink("https://www.facebook.com/share/v/abc123/"))
        assertTrue(resolver.isShareLink("https://fb.watch/xyz789/"))
        assertTrue(resolver.isShareLink("https://m.facebook.com/share/r/abc123/"))
        assertFalse(resolver.isShareLink("https://www.facebook.com/watch/?v=123456"))
        assertFalse(resolver.isShareLink("https://www.facebook.com/reel/123456/"))
        assertFalse(resolver.isShareLink("https://www.youtube.com/watch?v=aqz-KE-bpKQ"))
        assertFalse(resolver.isShareLink("not a url"))
    }

    @Test
    fun resolve_returnsOriginalForNonShareLinks() = runBlocking {
        val resolver = ShareLinkResolver(httpClient())
        val url = "https://www.youtube.com/watch?v=aqz-KE-bpKQ"
        assertEquals(url, resolver.resolve(url))
    }

    @Test
    fun resolveRedirects_followsHttpRedirects() = runBlocking {
        val resolver = ShareLinkResolver(httpClient())
        val final = resolver.resolveRedirects(
            "https://httpbin.org/redirect-to?url=https%3A%2F%2Fexample.com%2Ffinal-page"
        )
        println("Redirect resolvido para: $final")
        assertEquals("https://example.com/final-page", final)
    }
}
