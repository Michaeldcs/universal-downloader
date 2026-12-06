package com.universaldownloader.core.download

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Testes JVM do [Downloader] contra um servidor HTTP local mínimo,
 * implementado sobre [ServerSocket] puro (sem dependências novas e sem
 * o módulo `jdk.httpserver`, que o kotlinc não resolve nos testes).
 *
 * - `/chunked`: responde com chunked encoding e SEM Content-Length.
 * - `/fixed`: responde COM Content-Length.
 * - `/stall`: envia os headers (Content-Length 1 MB) e NUNCA envia o corpo.
 * - `/stall-after-bytes`: envia os headers + 1 KB e depois silêncio.
 * - `/slow-start`: aceita a conexão e NUNCA responde nem os headers.
 *
 * O cliente usa [Proxy.NO_PROXY]: o alvo é 127.0.0.1, então o teste não
 * depende do proxy do sandbox.
 */
class DownloaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var serverSocket: ServerSocket
    private var acceptThread: Thread? = null
    private lateinit var downloader: Downloader

    /** Último User-Agent visto em cada path. */
    private val userAgents = ConcurrentHashMap<String, String>()

    /** Últimos headers (todos) vistos em cada path. */
    private val lastHeaders = ConcurrentHashMap<String, Map<String, String>>()

    private val payload: ByteArray = ByteArray(256 * 1024) { (it % 251).toByte() }

    @Before
    fun setUp() {
        serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        acceptThread = thread(start = true, isDaemon = true, name = "downloader-test-server") {
            while (!serverSocket.isClosed) {
                try {
                    val socket = serverSocket.accept()
                    thread(start = true, isDaemon = true) { handle(socket) }
                } catch (_: SocketException) {
                    break // servidor fechado no tearDown
                } catch (_: Exception) {
                    // ignora e continua aceitando
                }
            }
        }

        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        downloader = Downloader(client)
    }

    @After
    fun tearDown() {
        runCatching { serverSocket.close() }
    }

    private fun baseUrl() = "http://127.0.0.1:${serverSocket.localPort}"

    private fun handle(socket: Socket) {
        socket.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val path = requestLine.split(" ").getOrNull(1) ?: "/"
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
            userAgents[path] = headers["User-Agent"] ?: ""
            lastHeaders[path] = headers.toMap()
            val out = BufferedOutputStream(s.getOutputStream())
            when (path) {
                // Aceita a conexão e envia os headers, mas NUNCA envia o
                // corpo: simula o googlevideo travado ("0 B para sempre").
                "/stall" -> {
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                            "Content-Length: ${1024 * 1024}\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    out.flush()
                    Thread.sleep(120_000)
                }
                // Headers + 1 KB, depois silêncio: stall no meio do corpo.
                "/stall-after-bytes" -> {
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                            "Content-Length: ${1024 * 1024}\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    out.write(ByteArray(1024) { (it % 251).toByte() })
                    out.flush()
                    Thread.sleep(120_000)
                }
                // Aceita a conexão mas NUNCA responde nem os headers.
                "/slow-start" -> {
                    Thread.sleep(120_000)
                }
                "/chunked" -> {
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                            "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    var offset = 0
                    while (offset < payload.size) {
                        val len = minOf(32 * 1024, payload.size - offset)
                        out.write("${len.toString(16)}\r\n".toByteArray())
                        out.write(payload, offset, len)
                        out.write("\r\n".toByteArray())
                        out.flush()
                        offset += len
                    }
                    out.write("0\r\n\r\n".toByteArray())
                    out.flush()
                }
                else -> {
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    out.write(payload)
                    out.flush()
                }
            }
        }
    }

    @Test
    fun downloadCompletesWithoutContentLength_chunked() = runBlocking {
        val dest = File(tempFolder.root, "chunked.bin")
        val events = Collections.synchronizedList(mutableListOf<Pair<Long, Long?>>())
        val outcome = downloader.download("${baseUrl()}/chunked", dest) { downloaded, total ->
            events.add(downloaded to total)
        }
        assertEquals(payload.size.toLong(), dest.length())
        assertTrue(dest.readBytes().contentEquals(payload))
        assertEquals(payload.size.toLong(), outcome.bytesDownloaded)
        // Sem Content-Length: o total é null, mas o progresso (bytes) cresce.
        assertTrue("total deveria ser null sem Content-Length (veio ${outcome.totalBytes})", outcome.totalBytes == null)
        assertTrue("nenhum evento de progresso", events.isNotEmpty())
        assertTrue("progresso deveria crescer", events.map { it.first }.zipWithNext().all { (a, b) -> b >= a })
        assertEquals("último evento deveria ser o total de bytes", payload.size.toLong(), events.last().first)
        assertTrue("User-Agent deveria ser de navegador", (userAgents["/chunked"] ?: "").contains("Mozilla/5.0"))
    }

    @Test
    fun downloadCompletesWithContentLength_fixed() = runBlocking {
        val dest = File(tempFolder.root, "fixed.bin")
        val events = Collections.synchronizedList(mutableListOf<Pair<Long, Long?>>())
        val outcome = downloader.download("${baseUrl()}/fixed", dest) { downloaded, total ->
            events.add(downloaded to total)
        }
        assertEquals(payload.size.toLong(), dest.length())
        assertTrue(dest.readBytes().contentEquals(payload))
        assertEquals(payload.size.toLong(), outcome.bytesDownloaded)
        assertEquals(payload.size.toLong(), outcome.totalBytes)
        assertTrue("nenhum evento de progresso", events.isNotEmpty())
        assertTrue("User-Agent deveria ser de navegador", (userAgents["/fixed"] ?: "").contains("Mozilla/5.0"))
    }

    /**
     * Range é enviado SEMPRE, mesmo do zero (`bytes=0-`): é como um
     * player pede o vídeo ao googlevideo.
     */
    @Test
    fun freshDownloadSendsRangeFromZero() = runBlocking {
        val dest = File(tempFolder.root, "range.bin")
        downloader.download("${baseUrl()}/fixed", dest) { _, _ -> }
        assertEquals("bytes=0-", lastHeaders["/fixed"]?.get("Range"))
    }

    // ---------------------------------------------------------- watchdog ---

    private fun stallDownloader() = Downloader(
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build(),
        stallTimeoutSeconds = 3
    )

    /**
     * Servidor que envia os headers mas NUNCA envia o corpo (o "0 B
     * para sempre" do aparelho): o Downloader tem que falhar dentro da
     * janela do watchdog com mensagem clara — nunca travar.
     */
    @Test
    fun stalledServerFailsWithinWatchdogWindowWithClearMessage() = runBlocking {
        val dest = File(tempFolder.root, "stall.bin")
        val startedAt = System.nanoTime()
        val error = try {
            stallDownloader().download("${baseUrl()}/stall", dest) { _, _ -> }
            null
        } catch (e: java.io.IOException) {
            e
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("Deveria ter falhado (não travado nem completado)", error != null)
        assertTrue(
            "Mensagem deveria dizer que travou, veio: ${error!!.message}",
            error.message?.contains("travado") == true
        )
        assertTrue(
            "Mensagem deveria dizer que nenhum dado chegou, veio: ${error.message}",
            error.message?.contains("não enviou nenhum dado") == true
        )
        assertTrue("Falhou rápido demais (${elapsedMs}ms — watchdog nem rodou?)", elapsedMs >= 2_000)
        assertTrue(
            "Demorou demais para falhar (${elapsedMs}ms — watchdog é 3s)",
            elapsedMs < 15_000
        )
    }

    /** Stall no meio do corpo: a mensagem informa quantos bytes chegaram. */
    @Test
    fun stallMidBodyFailsWithinWatchdogWindowAndReportsBytesReceived() = runBlocking {
        val dest = File(tempFolder.root, "stall-mid.bin")
        val startedAt = System.nanoTime()
        val error = try {
            stallDownloader().download("${baseUrl()}/stall-after-bytes", dest) { _, _ -> }
            null
        } catch (e: java.io.IOException) {
            e
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("Deveria ter falhado", error != null)
        assertTrue(
            "Mensagem deveria dizer que travou, veio: ${error!!.message}",
            error.message?.contains("travado") == true
        )
        assertTrue(
            "Mensagem deveria informar os bytes já baixados, veio: ${error.message}",
            error.message?.contains("1024 bytes") == true
        )
        assertEquals("O parcial com os 1024 bytes deveria estar no disco", 1024L, dest.length())
        assertTrue("Demorou demais para falhar (${elapsedMs}ms)", elapsedMs < 15_000)
    }

    /** Servidor que nem os headers envia: o watchdog também aborta. */
    @Test
    fun serverThatNeverRespondsFailsWithinWatchdogWindow() = runBlocking {
        val dest = File(tempFolder.root, "slow-start.bin")
        val startedAt = System.nanoTime()
        val error = try {
            stallDownloader().download("${baseUrl()}/slow-start", dest) { _, _ -> }
            null
        } catch (e: java.io.IOException) {
            e
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("Deveria ter falhado", error != null)
        assertTrue(
            "Mensagem deveria dizer que o servidor não respondeu, veio: ${error!!.message}",
            error.message?.contains("não respondeu") == true
        )
        assertTrue("Demorou demais para falhar (${elapsedMs}ms)", elapsedMs < 15_000)
    }
}
