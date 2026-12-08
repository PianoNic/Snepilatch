package ch.snepilatch.wear

import ch.snepilatch.app.logic.shared.LokiLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Pauses playback after a chosen time, or when the playing track ends. */
object SleepTimer {
    private const val TAG = "WearSleep"
    private const val MS_PER_MINUTE = 60_000L

    enum class Choice(val minutes: Int?) { OFF(null), MIN_15(15), MIN_30(30), MIN_60(60), END_OF_TRACK(null) }

    private val choiceFlow = MutableStateFlow(Choice.OFF)
    val choice: StateFlow<Choice> = choiceFlow

    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    fun set(choice: Choice) {
        job?.cancel()
        choiceFlow.value = choice
        LokiLogger.i(TAG, "Sleep timer: $choice")
        val minutes = choice.minutes ?: return
        job = main.launch {
            delay(minutes * MS_PER_MINUTE)
            LokiLogger.i(TAG, "Sleep timer ran out after $minutes min, pausing")
            choiceFlow.value = Choice.OFF
            WatchPlayback.pause()
        }
    }

    /** True once, when the timer was set to the end of the track; it is then off. */
    fun consumeEndOfTrack(): Boolean {
        if (choiceFlow.value != Choice.END_OF_TRACK) return false
        choiceFlow.value = Choice.OFF
        return true
    }
}
