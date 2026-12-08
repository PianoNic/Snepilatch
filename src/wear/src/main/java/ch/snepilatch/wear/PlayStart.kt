package ch.snepilatch.wear

/**
 * Whether a track the watch loads from a file source starts playing, the phone's rule for one.
 *
 * Connect is kept paused for a file source (#1140), so its paused flag says nothing about what the
 * user wants once the watch plays or a play was pressed here: the phone's resolveAndPlay then plays
 * the file source regardless (ResumeLoader.playFromSource, startPlaying on). Only a hand-back from
 * another device, with no stream here and no play pressed (the phone's takeOverHandedPlayback),
 * keeps the paused flag the server handed over.
 */
internal fun startsPlaying(streaming: Boolean, userPlay: Boolean, paused: Boolean?): Boolean =
    streaming || userPlay || paused != true

/** What one rotary event does to the volume: [direction] -1, 0 or +1, and the travel kept for the next. */
internal data class VolumeStep(val direction: Int, val travel: Float)

/**
 * At most one volume step per rotary event: [pixels] add to the [travel] so far (a turn the other
 * way starts over), and once they reach [perStep] the volume moves one step and the travel resets,
 * however far a single event went.
 */
internal fun volumeStep(travel: Float, pixels: Float, perStep: Float): VolumeStep {
    val sameWay = travel == 0f || (travel > 0f) == (pixels > 0f)
    val total = (if (sameWay) travel else 0f) + pixels
    return when {
        total >= perStep -> VolumeStep(1, 0f)
        total <= -perStep -> VolumeStep(-1, 0f)
        else -> VolumeStep(0, total)
    }
}

/**
 * Runs a Connect play or pause on the player only when the watch plays no file source: the phone's
 * rule for one (#1140), where Connect is kept paused, so its pushes (the echo of the watch's own
 * pause included) would read as a pause. A genuine pause from another device cannot be told apart
 * from that echo and is ignored too, as on the phone. True when [move] ran.
 */
internal inline fun connectMovesPlayer(playsFileSource: Boolean, move: () -> Unit): Boolean {
    if (playsFileSource) return false
    move()
    return true
}
