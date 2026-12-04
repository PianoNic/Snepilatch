package ch.snepilatch.app.logic.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * A headphone press that [MediaButtonReceiver] turned into a launch of the Activity. A flow, not a
 * read of `getIntent()`: with the Activity already open the press arrives at `onNewIntent`, and an
 * effect keyed on `initialized` never runs again for it (#1190).
 */
class AutoPlayRequest {
    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending

    fun offer() {
        _pending.value = true
    }

    /**
     * True once per offer, and only with a session to play on; before that the request stays
     * pending. Compare-and-set, so two effects that both see it cannot both play.
     */
    fun take(initialized: Boolean): Boolean = initialized && _pending.compareAndSet(true, false)

    /**
     * The value [MediaButtonReceiver] puts on its launch. The Activity is exported, so any app can
     * launch it with the autoplay extra; only a ticket this process issued, used once, starts playback (#1206).
     */
    object Ticket {
        private var issued: String? = null

        @Synchronized
        fun issue(): String = UUID.randomUUID().toString().also { issued = it }

        @Synchronized
        fun redeem(ticket: String?): Boolean {
            val valid = ticket != null && ticket == issued
            if (valid) issued = null
            return valid
        }
    }
}
