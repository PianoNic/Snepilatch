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
