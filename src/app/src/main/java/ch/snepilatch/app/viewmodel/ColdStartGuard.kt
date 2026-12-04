package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.logic.shared.LokiLogger
import kotlinx.coroutines.CancellationException

/**
 * Runs a cold start and, when a pause, skip or second tap cancels it, clears what it set (#1167).
 *
 * Left set, `suppressRemotePause` dropped every remote pause and `coldStartPending` loaded every
 * following track paused while the UI said playing. Only the newest cold start may clear them: a
 * second tap cancels the first and starts its own, and the first unwinding afterwards must not wipe
 * the second's flags. The generation number decides that.
 */
internal suspend fun PlaybackViewModel.coldStart() {
    val gen = coldStartGen.incrementAndGet()
    try {
        coldStartPlay()
    } catch (e: CancellationException) {
        if (coldStartGen.get() == gen) {
            LokiLogger.i("ColdStart", "Cold start cancelled: clearing its flags")
            resetColdStart()
        }
        throw e
    }
}
