package ch.snepilatch.app.logic.playback

import ch.snepilatch.app.logic.shared.LokiLogger
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Local loopback HTTP proxy that lets ExoPlayer stream Blowfish-encrypted Deezer
 * audio with no custom DataSource and no ExoPlayer modification.
 *
 * Register an encrypted stream via [register] to get a `http://127.0.0.1:<port>/<id>`
 * URL that plays like any other progressive source. On each request the proxy
 * fetches the upstream encrypted bytes (forwarding the relay's `X-API-Key`),
 * decrypts on the fly — Blowfish/CBC, a fresh IV per 2048-byte block, only every
 * 3rd block (the Deezer scheme) — and serves cleartext FLAC.
 *
 * Decryption is block-positional (no cross-block chaining), so a byte offset maps
 * straight to a block index and HTTP Range requests (seeking) work: we align the
 * upstream fetch to the enclosing 2048-byte block and skip the remainder.
 */
class DeezerDecryptProxy(private val requestTimeoutMs: Int = 5_000) {

    companion object {
        // Access-ordered: each seek re-requests the playing track's id and moves it ahead of the
        // pre-resolves of the next track.
        const val MAX_STREAMS = 16

        // The playing track holds one or two connections and a seek opens a new one before the old
        // one has closed. The pre-resolved next track holds none until it plays.
        const val MAX_WORKERS = 8

        private const val LOOPBACK = "http://127.0.0.1:"

        private const val TAG = "DeezerProxy"
        private const val BLOCK = DeezerBlockCipher.BLOCK
        private const val MAX_HEAD_BYTES = 8 * 1024

        /** A proxy url's path is the key to its stream, so logs get the url without it. */
        fun loggable(url: String) = if (url.startsWith(LOOPBACK)) url.substringBeforeLast('/') else url
    }

    private class Entry(val url: String, val key: ByteArray, val headers: Map<String, String>)

    private val registry = object : LinkedHashMap<String, Entry>(MAX_STREAMS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>) = size > MAX_STREAMS
    }
    private val random = SecureRandom()
    private val pool = ThreadPoolExecutor(0, MAX_WORKERS, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "deezer-proxy").apply { isDaemon = true }
    }

    private val lock = Any()
    private var server: ServerSocket? = null
    private var stopped = false

    /** Returns the listening port, or 0 once [stop] has run: a destroyed service must not reopen the socket. */
    private fun ensureStarted(): Int = synchronized(lock) {
        if (stopped) return 0
        server?.let { return it.localPort }
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        Thread({
            while (!s.isClosed) {
                val client = try { s.accept() } catch (_: Exception) { break }
                try {
                    pool.execute { handle(client) }
                } catch (_: RejectedExecutionException) {
                    try { client.close() } catch (_: IOException) {}
                }
            }
        }, "deezer-proxy-accept").apply { isDaemon = true }.start()
        server = s
        LokiLogger.i(TAG, "started on 127.0.0.1:${s.localPort}")
        s.localPort
    }

    fun stop() = synchronized(lock) {
        stopped = true
        synchronized(registry) { registry.clear() }
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    /**
     * Register an encrypted Deezer stream and return a local URL ExoPlayer can
     * play. [keyHex] is the per-track Blowfish key from the relay's track info.
     */
    fun register(url: String, keyHex: String, headers: Map<String, String>): String {
        val port = ensureStarted()
        val id = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        synchronized(registry) { registry[id] = Entry(url, DeezerBlockCipher.hexToBytes(keyHex), headers) }
        return "$LOOPBACK$port/$id"
    }

    private fun handle(client: Socket) {
        client.use { sock ->
            try {
                val (path, rangeStart) = readRequest(sock) ?: return
                val entry = synchronized(registry) { registry[path.trimStart('/')] }
                if (entry == null) {
                    writeStatus(sock.getOutputStream(), 404, "Not Found")
                } else {
                    stream(entry, rangeStart, sock.getOutputStream())
                }
            } catch (e: Exception) {
                LokiLogger.w(TAG, "handle error: ${e.message}")
            }
        }
    }

    /**
     * Parse the request line + optional Range header. Returns (path, rangeStart), or null when the
     * head passes [MAX_HEAD_BYTES]. Throws [SocketTimeoutException] when the head takes longer than
     * [requestTimeoutMs] in total.
     */
    private fun readRequest(sock: Socket): Pair<String, Long>? {
        val input = BufferedInputStream(sock.getInputStream())
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestTimeoutMs.toLong())
        val lines = mutableListOf<String>()
        val sb = StringBuilder()
        var read = 0
        var b = nextHeadByte(sock, input, deadline)
        while (b != -1) {
            if (++read > MAX_HEAD_BYTES) return null
            if (b == '\n'.code) {
                val line = sb.toString().trim()
                sb.setLength(0)
                if (line.isEmpty()) break
                lines.add(line)
            } else if (b != '\r'.code) {
                sb.append(b.toChar())
            }
            b = nextHeadByte(sock, input, deadline)
        }
        val path = lines.firstOrNull()?.split(" ")?.getOrNull(1) ?: return null
        val rangeStart = lines.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
            ?.substringAfter("=", "")?.substringBefore("-")?.trim()?.toLongOrNull() ?: 0L
        return path to rangeStart
    }

    /** Reads one byte, waiting no longer than what is left until [deadline] (a [System.nanoTime] value). */
    private fun nextHeadByte(sock: Socket, input: InputStream, deadline: Long): Int {
        if (input.available() == 0) {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (left <= 0) throw SocketTimeoutException("request head not complete in time")
            sock.soTimeout = left.toInt()
        }
        return input.read()
    }

    private fun stream(entry: Entry, rangeStart: Long, rawOut: OutputStream) {
        val alignedStart = (rangeStart / BLOCK) * BLOCK
        val conn = openUpstream(entry, alignedStart)
        conn.connect()
        val code = conn.responseCode
        val upstream = BufferedInputStream(conn.inputStream)
        val total = computeTotal(conn, code, alignedStart)

        // Upstream ignored our Range (returned 200) but we need an offset.
        if (code != 206 && alignedStart > 0) skipBytes(upstream, alignedStart)

        val out = BufferedOutputStream(rawOut)
        writeResponseHeader(out, rangeStart, total)
        DeezerBlockCipher.decryptInto(out, upstream, entry.key, (alignedStart / BLOCK).toInt(), rangeStart - alignedStart)
        out.flush()
        try { conn.disconnect() } catch (_: Exception) {}
    }

    private fun openUpstream(entry: Entry, alignedStart: Long): HttpURLConnection =
        (URL(entry.url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            entry.headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (alignedStart > 0) setRequestProperty("Range", "bytes=$alignedStart-")
        }

    /** Total decrypted size == encrypted size (decryption is length-preserving). */
    private fun computeTotal(conn: HttpURLConnection, code: Int, alignedStart: Long): Long {
        val fromRange = conn.getHeaderField("Content-Range")?.substringAfter("/", "")?.toLongOrNull()
        if (fromRange != null) return fromRange
        val cl = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: return -1L
        return if (code == 206) cl + alignedStart else cl
    }

    private fun writeResponseHeader(out: OutputStream, rangeStart: Long, total: Long) {
        val sb = StringBuilder()
        if (rangeStart > 0 && total > 0) {
            sb.append("HTTP/1.1 206 Partial Content\r\n")
            sb.append("Content-Range: bytes $rangeStart-${total - 1}/$total\r\n")
            sb.append("Content-Length: ${total - rangeStart}\r\n")
        } else {
            sb.append("HTTP/1.1 200 OK\r\n")
            if (total > 0) sb.append("Content-Length: $total\r\n")
        }
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Type: audio/flac\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun skipBytes(input: InputStream, count: Long) {
        var remaining = count
        val buf = ByteArray(8192)
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) break
            remaining -= n
        }
    }

    private fun writeStatus(out: OutputStream, code: Int, msg: String) {
        out.write("HTTP/1.1 $code $msg\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
        out.flush()
    }
}
