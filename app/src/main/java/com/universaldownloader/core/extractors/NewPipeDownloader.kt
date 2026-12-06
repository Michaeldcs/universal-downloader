package com.universaldownloader.core.extractors

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloader do NewPipe Extractor sobre OkHttp.
 *
 * O NewPipe exige [NewPipe.init] com um [Downloader] antes de qualquer uso.
 * A inicialização é preguiçosa e acontece uma única vez por processo, na
 * primeira extração ([ensureInitialized]). O cliente HTTP é injetado pelo
 * [com.universaldownloader.core.RepositoryProvider] para compartilhar
 * timeouts e cache com o resto do app.
 */
internal object NewPipeDownloader : Downloader() {

    private val initialized = AtomicBoolean(false)

    private var client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun configure(okHttpClient: OkHttpClient) {
        client = okHttpClient
    }

    /** Inicializa o NewPipe uma única vez. Seguro chamar de qualquer thread. */
    fun ensureInitialized() {
        if (initialized.compareAndSet(false, true)) {
            NewPipe.init(this)
        }
    }

    @Throws(IOException::class)
    override fun execute(request: Request): Response {
        // Na 0.25.2 os campos de Request são acessados por MÉTODOS
        // (url(), headers(), httpMethod(), dataToSend()) — não são
        // propriedades nem getters getX(). httpMethod() é String.
        val url = request.url()
        val builder = okhttp3.Request.Builder().url(url)

        // Repassa os headers pedidos pelo extrator (ex.: User-Agent, Referer).
        for ((name, values) in request.headers()) {
            for (value in values) builder.addHeader(name, value)
        }

        when (request.httpMethod()) {
            "POST" -> {
                val data = request.dataToSend() ?: ByteArray(0)
                val contentType = request.headers().entries
                    .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                    ?.value?.firstOrNull()
                builder.post(data.toRequestBody(contentType?.toMediaTypeOrNull()))
            }
            "HEAD" -> builder.head()
            else -> builder.get()
        }

        client.newCall(builder.build()).execute().use { response ->
            val body = response.body?.string() ?: ""
            val headers = response.headers.toMultimap()
            return Response(
                response.code,
                response.message,
                headers,
                body,
                response.request.url.toString()
            )
        }
    }
}
