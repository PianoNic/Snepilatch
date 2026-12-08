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
