package ch.snepilatch.app.viewmodel

import androidx.lifecycle.viewModelScope
import ch.snepilatch.app.logic.shared.LokiLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * A play for this phone found the player service gone (#1153), most often because its media card was
 * dismissed while paused. Resuming it would have shown playing everywhere while the phone stayed silent.
 *
 * The service is started again and the track reloaded where Spfy says it stands. When that fails, most
 * often because Android does not let an app in the background start a service, the pause is reported,
 * so no client shows a phone that plays nothing. The stream claim stays: the next play comes back here.
 *
 * ponytail: reloads the Spfy CDN stream only, like the error recovery it reuses; a third-party or
 * downloaded source comes back on the next track change.
 */
internal fun PlaybackViewModel.resumeWithoutService(positionMs: Long) {
    val uri = currentStreamUri ?: return
    LokiLogger.w("ServiceLoss", "Remote play with no player service: reloading $uri at ${positionMs}ms")
    _playback.value = _playback.value.copy(isPlaying = true, isPaused = false, positionMs = positionMs)
    viewModelScope.launch(Dispatchers.IO) {
        val reloaded = try {
            ensurePlaybackService() != null && reloadFailedTrack(uri, _playback.value.track, positionMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LokiLogger.e("ServiceLoss", "Reload without a service failed", e)
            false
        }
        if (reloaded) {
            startPositionTicker()
            return@launch
        }
        LokiLogger.w("ServiceLoss", "Could not play here: reporting the pause")
        _playback.value = _playback.value.copy(isPlaying = false, isPaused = true)
        stopPositionTicker()
        launchWithPlayer("serviceLossPause") { p -> p.localPause(positionMs) }
    }
}
