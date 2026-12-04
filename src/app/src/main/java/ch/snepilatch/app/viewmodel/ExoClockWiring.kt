package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.logic.playback.ExoClockEngine
import ch.snepilatch.app.logic.playback.JamListenAlong
import ch.snepilatch.app.logic.relay.RelayJam

/**
 * Whether ExoPlayer plays the track Kotify is on, so Kotify may report ExoPlayer's clock (#713).
 *
 * Not for the silent ad clip (Kotify clocks the ad itself), the offline engine, a jam listen-along or
 * a relay guest that only shows the host: none of those is this account's track in ExoPlayer. Read on
 * Kotify's playback thread.
 */
internal fun PlaybackViewModel.exoHoldsKotifyTrack(): Boolean {
    val stream = currentStreamUri ?: return false
    val shown = _playback.value
    if (shown.isAd || engineOwnsPlayback) return false
    if (JamListenAlong.active.value || RelayJam.remoteOnly) return false
    return shown.track?.uri == stream
}

/** The engine a new PlayerConnect reports from: ExoPlayer's clock where it holds Kotify's track. */
internal fun PlaybackViewModel.newExoClockEngine(): ExoClockEngine =
    ExoClockEngine({ exoHoldsKotifyTrack() }).also { exoClockEngine = it }
