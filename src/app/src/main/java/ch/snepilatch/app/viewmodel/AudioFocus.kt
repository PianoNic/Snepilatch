package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.logic.playback.OfflinePlayer
import ch.snepilatch.app.logic.shared.AppSettings
import ch.snepilatch.app.logic.shared.LokiLogger

/**
 * Audio focus moved, so report it to Spfy — and *only* report it.
 *
 * Both directions deliberately leave [PlaybackViewModel._playback] and ExoPlayer alone, because the echo
 * does that work already: Spfy pushes the new state straight back, and [PlaybackViewModel.handleRemotePause]/
 * [PlaybackViewModel.handleRemotePlay] are what pause and resume the local player. Two earlier attempts got
 * this wrong from opposite sides. Driving the local player from here re-requested audio focus and took it
 * back off the app that had asked for it. Then merely pre-setting `isPaused = false` here was just as bad:
 * the echo arrives, handleRemotePlay finds the flag already cleared, its `isPaused` guard fails and the
 * audio never restarts — Spfy shows playing while the phone stays silent.
 *
 * Two cases get no echo after a [permanent] loss (focus gone for good, output unplugged), so the pause is
 * shown here as well (#1195): the engine, whose state Connect does not drive, and a preferred file source,
 * whose Connect is kept paused (#1140) and so does not echo the report. The report itself goes out exactly
 * as before in both: Connect may have been set playing since (a resume, a regain), and its clock would
 * otherwise run the track out and start the next one. No regain follows a permanent loss, so neither case
 * may leave [PlaybackViewModel.pausedByFocusLoss] set.
 *
 * Internal for the test rig.
 */
internal fun PlaybackViewModel.handleAudioFocusPaused(permanent: Boolean) {
    val wasPaused = _playback.value.isPaused
    val engine = permanent && engineOwnsPlayback
    val noEcho = engine || (permanent && AppSettings.preferredAudioSource.value != null)
    if (engine) OfflinePlayer.pausedByPlayer()
    if (!isStreaming.value) {
        LokiLogger.i("AudioFocus", "Focus loss with no stream here (engine=$engineOwnsPlayback): nothing to report")
        return
    }
    // Decided per loss: a permanent loss or an unplugged headphone never sees a regain, so a
    // value left over from one of those must not speak for the next loss.
    pausedByFocusLoss = !wasPaused
    if (!pausedByFocusLoss) {
        LokiLogger.i("AudioFocus", "Focus loss while already paused: nothing to report, nothing to resume")
        return
    }
    if (noEcho) {
        if (!engine) {
            _playback.value = _playback.value.copy(isPlaying = false, isPaused = true)
            stopPositionTicker()
        }
        pausedByFocusLoss = false
    }
    focusEchoPending = !permanent && pausedByFocusLoss
    launchWithPlayer("focusPaused") { p -> p.localPause(_playback.value.positionMs) }
}

/** Only a focus loss that paused us may resume us; a pause the user chose stays. */
internal fun PlaybackViewModel.handleAudioFocusResumed() {
    focusEchoPending = false
    if (!isStreaming.value || !pausedByFocusLoss) return
    pausedByFocusLoss = false
    launchWithPlayer("focusResumed") { p -> p.localResume(_playback.value.positionMs) }
}

/**
 * True once for the echo of a transient focus pause (#1189). That echo shows paused but must leave
 * ExoPlayer's playWhenReady alone: ExoPlayer only resumes itself when the call ends if it still wants
 * to play, and pausing it here meant no regain ever fired. A second remote pause is a real one.
 */
internal fun PlaybackViewModel.consumeFocusEcho(): Boolean {
    if (!focusEchoPending) return false
    focusEchoPending = false
    LokiLogger.i("AudioFocus", "Pause echo of a focus loss: ExoPlayer resumes itself when focus returns")
    return true
}
