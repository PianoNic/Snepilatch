package ch.snepilatch.app.logic.relay

/**
 * The host's playback. [positionMs] is where playback was at [sampledAt], a time on the relay's
 * clock, so the position now is [positionAt] of the relay's current time.
 */
data class RelayPlayback(
    val trackUri: String?,
    val contextUri: String?,
    val positionMs: Long,
    val durationMs: Long,
    val paused: Boolean,
    val shuffle: Boolean,
    val repeat: String,
    val queue: List<RelayQueueEntry>,
    val sampledAt: Long? = null,
) {
    fun positionAt(serverNow: Long): Long {
        val sampled = sampledAt ?: return positionMs
        if (paused) return positionMs
        val position = positionMs + (serverNow - sampled).coerceAtLeast(0)
        return if (durationMs > 0) position.coerceAtMost(durationMs) else position
    }
}

/**
 * [uri] as a context the other account plays as the same list, else null so the track plays alone
 * (#1187). Liked Songs and a user's collection resolve to whichever account plays them.
 */
fun sharedContext(uri: String?): String? = uri?.takeUnless { it.contains(":collection") }

/** A local file plays the receiving phone's own files, never the sender's. */
fun isLocalFile(uri: String): Boolean = uri.startsWith("spotify:local:")
