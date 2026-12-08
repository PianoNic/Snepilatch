package ch.snepilatch.wear

import android.content.Context
import ch.snepilatch.app.logic.shared.LokiLogger
import ch.snepilatch.app.logic.shared.WearLoginPaths
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.tasks.await

/** Signing the watch in through the phone app over the Wear Data Layer. */
object PhoneLogin {
    private const val TAG = "WearLogin"

    sealed interface State {
        data object Idle : State
        data class Asked(val phones: Int) : State
        data object NoPhone : State
        data object PhoneSignedOut : State
    }

    val state = MutableStateFlow<State>(State.Idle)

    /** Asks every connected phone for its login; the answer arrives at [PhoneLoginService]. */
    suspend fun request(context: Context) {
        try {
            val nodes = Wearable.getNodeClient(context).connectedNodes.await()
            val messages = Wearable.getMessageClient(context)
            nodes.forEach { node -> messages.sendMessage(node.id, WearLoginPaths.REQUEST, ByteArray(0)).await() }
            LokiLogger.i(TAG, "Asked ${nodes.size} connected node(s) for the login")
            state.value = if (nodes.isEmpty()) State.NoPhone else State.Asked(nodes.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LokiLogger.e(TAG, "Login request failed", e)
            state.value = State.NoPhone
        }
    }

    /** The phone's answer: its cookies, or nothing when it is signed out itself. */
    fun received(context: Context, payload: ByteArray) {
        val cookies = payload.takeIf { it.isNotEmpty() }?.let { WatchPrefs.parseCookies(String(it)) }
        if (cookies == null) {
            LokiLogger.w(TAG, "The phone sent no login (signed out there)")
            state.value = State.PhoneSignedOut
            return
        }
        LokiLogger.i(TAG, "Received the login from the phone (${cookies.size} cookies)")
        WatchPrefs.saveCookies(context, cookies)
        state.value = State.Idle
        WatchPlayback.start(context, cookies)
    }
}

/** Receives the phone's login, whether or not the watch app is open. */
class PhoneLoginService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == WearLoginPaths.LOGIN) PhoneLogin.received(applicationContext, event.data)
    }
}
