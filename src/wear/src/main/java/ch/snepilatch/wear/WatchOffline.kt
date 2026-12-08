package ch.snepilatch.wear

import ch.snepilatch.app.logic.shared.LokiLogger

/**
 * The downloads player, modelled on the phone's OfflinePlayer: without Connect nothing else owns a
 * queue, so this holds the tapped list, the pointer into it and repeat, and plays the downloaded
 * files through [WatchStream]. The list the user tapped from is the queue; when it runs out playback
 * stops on the last track, unless repeat starts it over.
 */
object WatchOffline : StreamOwner {
    private const val TAG = "WearOffline"
    private const val PREV_RESTART_MS = 3_000L

    @Volatile var active = false
        private set

    private var tracks: List<TrackRef> = emptyList()
    private var index = 0
    private var repeat = "off"

    /** Plays [list] from [start], from disk. */
    fun play(list: List<TrackRef>, start: Int) {
        if (list.isEmpty()) return
        tracks = list
        index = start.coerceIn(0, list.lastIndex)
        active = true
        WatchStream.owner = this
        LokiLogger.i(TAG, "Playing ${list[index].uri} (${index + 1} of ${list.size}) from the downloads")
        load(play = true)
    }

    /** Connect takes over again. */
    fun stop() {
        if (!active) return
        active = false
        WatchStream.owner = WatchPlayback
        LokiLogger.i(TAG, "Left the downloads player")
    }

    fun cycleRepeat() {
        repeat = nextRepeat(repeat)
        WatchPlayback.nowPlayingFlow.value = WatchPlayback.nowPlayingFlow.value.copy(repeat = repeat)
    }

    fun next() {
        val to = nextIndex(index, tracks.size, repeat, ended = false) ?: return
        index = to
        load(play = true)
    }

    fun previous(positionMs: Long) {
        if (positionMs > PREV_RESTART_MS || index == 0) {
            WatchStream.seekTo(0)
            return
        }
        index--
        load(play = true)
    }

    private fun load(play: Boolean) {
        val ref = tracks.getOrNull(index) ?: return
        WatchPlayback.show(ref, ref.durationMs)
        WatchPlayback.nowPlayingFlow.value = WatchPlayback.nowPlayingFlow.value.copy(
            repeat = repeat,
            upNext = ahead().map { WatchPlayback.UpNext(it.uri, it.title, it.artists, it.imageUrl) },
        )
        WatchStream.load(ref, 0, play, listOf(WatchSources.DOWNLOADED))
    }

    override fun ended() {
        val to = nextIndex(index, tracks.size, repeat, ended = true)
        if (to == null) {
            LokiLogger.i(TAG, "End of the list")
            return
        }
        index = to
        load(play = true)
    }

    override fun stepped(next: TrackRef) {
        index = tracks.indexOfFirst { it.uri == next.uri }.takeIf { it >= 0 } ?: index
        WatchPlayback.show(next, next.durationMs)
    }

    override fun miss(uri: String) {
        LokiLogger.w(TAG, "$uri is no longer on the watch, skipping")
        ended()
    }

    override fun pausedBySystem(positionMs: Long) = Unit

    override fun ahead(): List<TrackRef> = aheadOf(tracks.drop(index + 1), repeat, count = 3)
}

/** The web player's cycle: off, context, track, off. */
internal fun nextRepeat(repeat: String) = when (repeat) {
    "off" -> "context"
    "context" -> "track"
    else -> "off"
}

/**
 * Where the downloads player goes from [index] in a list of [size]: the same track under repeat
 * track when it [ended], the next one, the first again under repeat context, or null at the end.
 */
internal fun nextIndex(index: Int, size: Int, repeat: String, ended: Boolean): Int? = when {
    ended && repeat == "track" -> index
    index + 1 < size -> index + 1
    repeat == "context" && size > 0 -> 0
    else -> null
}
