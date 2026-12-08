package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.TrackInfo
import kotify.api.lyrics.LyricsData
import kotify.api.lyrics.LyricsHint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import ch.snepilatch.app.logic.shared.SessionHolder
import ch.snepilatch.app.logic.shared.SessionViewModel

/**
 * ViewModel for the lyrics overlay's content.
 *
 * Owns only the lyrics *data* concern (fetch + result + loading flag). The
 * [ch.snepilatch.app.ui.screens.LyricsScreen] still reads playback state,
 * transport controls and theme from [PlaybackViewModel]; the two ViewModels
 * sit side by side. Navigation to the overlay stays on
 * [PlaybackViewModel.openLyrics] — this class never navigates.
 */
class LyricsViewModel : SessionViewModel("LyricsVM") {

    private val _lyrics = MutableStateFlow<LyricsData?>(null)
    val lyrics: StateFlow<LyricsData?> = _lyrics
    val isLoading = MutableStateFlow(false)

    /** The track whose lyrics we last fetched, so re-entering the screen is a no-op. */
    private var lastTrackUri: String? = null
    private var fetchJob: Job? = null

    /**
     * Counts the fetches. A request applies its answer only while its number is still the current
     * one; its track alone can't tell, since after A, B, A the first request for A is stale too.
     */
    private var fetchToken = 0

    /**
     * Fetch lyrics for [track]. Called on the main thread, which also owns [lyrics] and [isLoading].
     * De-duplicated: a repeat call for the same track that already has lyrics, or is still fetching
     * them, does nothing. The track's title, artist and length go along as the hint the
     * title-matched providers need, so a free account gets synced lyrics where spfy has none (#808).
     */
    fun fetch(track: TrackInfo) {
        val trackUri = track.uri
        if (trackUri == lastTrackUri && (_lyrics.value != null || fetchJob?.isActive == true)) return
        lastTrackUri = trackUri
        val token = ++fetchToken
        fetchJob?.cancel()
        _lyrics.value = null
        // A local file is not in the catalogue, so it has no lyrics to ask for (#1073).
        if (kotify.api.playerstatus.LocalTrackUri.isLocal(trackUri)) {
            isLoading.value = false
            return
        }
        // Fetched in the background when the song started, most of the time (#1272).
        LyricsCache.cached(trackUri)?.let {
            _lyrics.value = it
            isLoading.value = false
            return
        }
        // Without a session the request waits for one, maybe for good, so the spinner waits too.
        isLoading.value = SessionHolder.session != null
        fetchJob = launchWithSession("fetch") { sess ->
            applyIfCurrent(token) { isLoading.value = true }
            val data = try {
                LyricsCache.load(sess, track).await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                applyIfCurrent(token) { isLoading.value = false }
                throw e
            }
            applyIfCurrent(token) {
                _lyrics.value = data
                isLoading.value = false
            }
        }
    }

    private suspend fun applyIfCurrent(token: Int, apply: () -> Unit) =
        withContext(Dispatchers.Main) { if (token == fetchToken) apply() }
}

/**
 * What the title-matched lyrics providers get. The artist is the first one only: a row's artist
 * text lists every featured name, and a lookup for "A, B, C" misses what a lookup for "A" finds.
 */
internal fun lyricsHintFor(track: TrackInfo): LyricsHint = LyricsHint(
    title = track.name,
    artist = track.artist.substringBefore(", ").trim(),
    album = track.albumName?.takeIf { it.isNotBlank() },
    durationMs = track.durationMs,
)
