package ch.snepilatch.app.logic.playback

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import kotlin.concurrent.thread

class DeezerDecryptProxyTest {

    private val proxy = DeezerDecryptProxy()
    private val shortTimeoutProxy = DeezerDecryptProxy(requestTimeoutMs = 300)
    private lateinit var upstream: ServerSocket
    private val body = ByteArray(100) { it.toByte() }
    private lateinit var ports: Map<DeezerDecryptProxy, Int>

    @Before
    fun setUp() {
        upstream = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        ports = listOf(proxy, shortTimeoutProxy).associateWith {
            it.register(upstreamUrl(), "00", emptyMap()).substringAfter("127.0.0.1:").substringBefore('/').toInt()
        }
        thread(isDaemon = true) {
            while (!upstream.isClosed) {
                val sock = try { upstream.accept() } catch (_: Exception) { break }
                sock.use {
                    readHead(it.getInputStream())
                    val head = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    it.getOutputStream().write(head.toByteArray(Charsets.US_ASCII) + body)
                }
            }
        }
    }

    @After
    fun tearDown() {
        proxy.stop()
        shortTimeoutProxy.stop()
        upstream.close()
    }

    @Test
    fun `serves a registered stream at its url`() {
        val local = proxy.register(upstreamUrl(), "00112233445566778899aabbccddeeff", emptyMap())

        val served = URL(local).openStream().use { it.readBytes() }

        assertArrayEquals(body, served)
    }

    @Test
    fun `gives each stream a 128-bit random id`() {
        val ids = List(2) { proxy.register(upstreamUrl(), "00", emptyMap()).substringAfterLast('/') }

        ids.forEach { assertTrue("id $it", it.matches(Regex("[0-9a-f]{32}"))) }
        assertTrue(ids[0] != ids[1])
    }

    @Test
    fun `answers 404 for an unknown path`() {
        proxy.register(upstreamUrl(), "00", emptyMap())

        val response = request(proxy, "GET /1 HTTP/1.1\r\nHost: x\r\n\r\n")

        assertTrue(response, response.startsWith("HTTP/1.1 404"))
    }

    @Test
    fun `closes a client that sends nothing`() {
        connect(shortTimeoutProxy).use { sock -> assertTrue(isClosedByPeer(sock)) }
    }

    @Test
    fun `closes a client whose request head outlasts the timeout`() {
        connect(shortTimeoutProxy).use { sock ->
            sock.soTimeout = 1_500
            thread(isDaemon = true) {
                try {
                    repeat(40) {
                        sock.getOutputStream().write('G'.code)
                        Thread.sleep(100)
                    }
                } catch (_: IOException) {
                    // The proxy has closed the connection.
                }
            }
            assertTrue(isClosedByPeer(sock))
        }
    }

    @Test
    fun `closes a request head over the cap`() {
        val oversized = "GET /" + "a".repeat(9 * 1024) + " HTTP/1.1\r\n\r\n"

        val response = try {
            request(proxy, oversized)
        } catch (_: IOException) {
            ""
        }

        assertEquals("", response)
    }

    @Test
    fun `keeps the most recent streams and drops older ones`() {
        val first = proxy.register(upstreamUrl(), "00", emptyMap())
        val recent = List(DeezerDecryptProxy.MAX_STREAMS) { proxy.register(upstreamUrl(), "00", emptyMap()) }

        val dropped = request(proxy, "GET /${first.substringAfterLast('/')} HTTP/1.1\r\n\r\n")
        val kept = URL(recent.first()).openStream().use { it.readBytes() }

        assertTrue(dropped, dropped.startsWith("HTTP/1.1 404"))
        assertArrayEquals(body, kept)
    }

    @Test
    fun `closes a connection over the worker cap and serves again once workers free up`() {
        val local = proxy.register(upstreamUrl(), "00", emptyMap())
        val held = List(DeezerDecryptProxy.MAX_WORKERS) { connect(proxy) }

        connect(proxy).use { extra -> assertTrue(isClosedByPeer(extra)) }
        held.forEach { it.close() }

        assertArrayEquals(body, eventually { URL(local).openStream().use { it.readBytes() } })
    }

    @Test
    fun `does not listen again after stop`() {
        proxy.stop()

        val url = proxy.register(upstreamUrl(), "00", emptyMap())

        assertTrue(url, url.startsWith("http://127.0.0.1:0/"))
    }

    @Test
    fun `logs a proxy url without its id`() {
        val url = proxy.register(upstreamUrl(), "00", emptyMap())

        val logged = DeezerDecryptProxy.loggable(url)

        assertEquals(url.substringBeforeLast('/'), logged)
        assertEquals("https://example.com/a", DeezerDecryptProxy.loggable("https://example.com/a"))
    }

    private fun upstreamUrl() = "http://127.0.0.1:${upstream.localPort}/track"

    private fun connect(target: DeezerDecryptProxy) =
        Socket("127.0.0.1", ports.getValue(target)).apply { soTimeout = 3_000 }

    private fun isClosedByPeer(sock: Socket) = try {
        sock.getInputStream().read() == -1
    } catch (_: java.net.SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    private fun request(target: DeezerDecryptProxy, raw: String): String = connect(target).use { sock ->
        sock.getOutputStream().write(raw.toByteArray(Charsets.US_ASCII))
        sock.getInputStream().readBytes().toString(Charsets.US_ASCII)
    }

    private fun <T> eventually(block: () -> T): T {
        repeat(50) {
            try {
                return block()
            } catch (_: IOException) {
                Thread.sleep(50)
            }
        }
        return block()
    }

    private fun readHead(input: InputStream) {
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b == -1) return
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) return
        }
    }
}
