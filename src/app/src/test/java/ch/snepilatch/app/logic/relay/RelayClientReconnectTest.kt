package ch.snepilatch.app.logic.relay

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RelayClientReconnectTest {

    private val scope = TestScope(StandardTestDispatcher())
    private val sockets = mutableListOf<WebSocket>()
    private val listeners = mutableListOf<WebSocketListener>()
    private val http = mockk<OkHttpClient> {
        every { newWebSocket(any(), capture(listeners)) } answers {
            mockk<WebSocket>(relaxed = true) { every { send(any<String>()) } returns true }.also { sockets += it }
        }
    }
    private val client = RelayClient(
        url = "wss://relay.test/api/relay",
        hello = { buildJsonObject { put("type", "hello") } },
        scope = scope,
        http = http,
        now = { 0L },
    )
    private val playback = buildJsonObject { put("type", "playback") }

    private fun openLast() = listeners.last().onOpen(sockets.last(), mockk<Response>(relaxed = true))

    private fun welcomeLast() = listeners.last().onMessage(
        sockets.last(),
        """{"type":"welcome","protocol":1,"memberId":"m1","serverTime":0,"session":null,"playback":null,"rid":null}""",
    )

    private fun dropLast() = listeners.last().onClosed(sockets.last(), 1000, "gone")

    private fun retry() {
        scope.advanceTimeBy(RETRY_WINDOW_MS)
        scope.runCurrent()
    }

    @Test
    fun send_beforeTheWelcome_returnsFalseAndWritesNothing() {
        client.start()
        openLast()

        assertFalse(client.send(playback))
        verify(exactly = 0) { sockets.last().send(playback.toString()) }

        welcomeLast()
        assertTrue(client.send(playback))
        client.stop()
    }

    @Test
    fun aSendDuringTheReconnectHandshake_doesNotStopLaterRetries() {
        client.start()
        openLast()
        welcomeLast()
        dropLast()
        retry()
        assertEquals(2, sockets.size)

        // The relay would answer a frame ahead of the hello with HELLO_REQUIRED and close.
        client.send(playback)
        openLast()
        listeners.last().onMessage(sockets.last(), """{"type":"error","error":"HELLO_REQUIRED","rid":null}""")
        dropLast()
        retry()

        assertEquals(3, sockets.size)
        assertEquals(RelayClient.State.Connecting, client.state.value)
        client.stop()
    }

    @Test
    fun aRefusedHello_endsInRefusedWithoutRetrying() {
        client.start()
        openLast()
        listeners.last().onMessage(sockets.last(), """{"type":"error","error":"UNAUTHORIZED","rid":null}""")
        dropLast()
        retry()

        assertEquals(1, sockets.size)
        assertEquals(RelayClient.State.Refused("UNAUTHORIZED"), client.state.value)
    }

    private companion object {
        const val RETRY_WINDOW_MS = 2_000L
    }
}
