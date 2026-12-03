package ch.snepilatch.app.logic.playback

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.concurrent.thread

class DeezerDecryptProxyTest {

    private val proxy = DeezerDecryptProxy(requestTimeoutMs = 300)
    private lateinit var upstream: ServerSocket
    private var port = 0
    private val body = ByteArray(100) { it.toByte() }

    @Before
    fun setUp() {
        upstream = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        port = proxy.register("http://127.0.0.1/x", "00", emptyMap()).substringAfter("127.0.0.1:").substringBefore('/').toInt()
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
        upstream.close()
    }

    @Test
    fun `serves a registered stream at its url`() {
        val local = proxy.register("http://127.0.0.1:${upstream.localPort}/track", "00112233445566778899aabbccddeeff", emptyMap())

        val served = URL(local).openStream().use { it.readBytes() }

        assertArrayEquals(body, served)
    }

    @Test
    fun `gives each stream a 128-bit random id`() {
        val ids = List(2) { proxy.register("http://127.0.0.1/x", "00", emptyMap()).substringAfterLast('/') }

        ids.forEach { assertTrue("id $it", it.matches(Regex("[0-9a-f]{32}"))) }
        assertTrue(ids[0] != ids[1])
    }

    @Test
    fun `answers 404 for an unknown path`() {
        val response = request("GET /1 HTTP/1.1\r\nHost: x\r\n\r\n")

        assertTrue(response, response.startsWith("HTTP/1.1 404"))
    }

    @Test
    fun `closes a client that sends nothing`() {
        connect().use { sock ->
            sock.soTimeout = 3_000
            assertEquals(-1, sock.getInputStream().read())
        }
    }

    @Test
    fun `closes a request head over the cap`() {
        connect().use { sock ->
            sock.soTimeout = 3_000
            val out = sock.getOutputStream()
            val closed = try {
                out.write("GET /".toByteArray())
                repeat(64) { out.write(ByteArray(1024) { 'a'.code.toByte() }) }
                sock.getInputStream().read() == -1
            } catch (_: SocketTimeoutException) {
                false
            } catch (_: java.io.IOException) {
                true
            }
            assertTrue(closed)
        }
    }

    @Test
    fun `keeps the most recent streams and drops older ones`() {
        val upstreamUrl = "http://127.0.0.1:${upstream.localPort}/track"
        val first = proxy.register(upstreamUrl, "00", emptyMap())
        val recent = List(DeezerDecryptProxy.MAX_STREAMS) { proxy.register(upstreamUrl, "00", emptyMap()) }

        val dropped = request("GET /${first.substringAfterLast('/')} HTTP/1.1\r\n\r\n")
        val kept = URL(recent.first()).openStream().use { it.readBytes() }

        assertTrue(dropped, dropped.startsWith("HTTP/1.1 404"))
        assertArrayEquals(body, kept)
    }

    private fun connect() = Socket("127.0.0.1", port)

    private fun request(raw: String): String = connect().use { sock ->
        sock.soTimeout = 3_000
        sock.getOutputStream().write(raw.toByteArray(Charsets.US_ASCII))
        sock.getInputStream().readBytes().toString(Charsets.US_ASCII)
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
