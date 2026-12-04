package ch.snepilatch.app.logic.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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
}
