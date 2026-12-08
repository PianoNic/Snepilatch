package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.shared.LokiLogger
import ch.snepilatch.app.logic.shared.SessionHolder
import kotify.api.lyrics.Lyrics
import kotify.api.lyrics.LyricsData
import kotify.session.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * The playing song's lyrics, fetched when it starts rather than when they are opened (#1272).
 *
 * Kotify asks its sources one after another, so a song the first ones lack waited for each in turn,
 * every time the lyrics were opened. Fetched in the background on the track change, they are usually
 * there before anyone opens them. Lyrics found are kept for the last [SIZE] songs; a song with none
 * is asked again next time, since "none" can also be a failed request.
 *
 * ponytail: a burst of skips starts a fetch per song and lets them finish; cancel the stale ones if
 * that traffic ever shows up in the logs.
 */
object LyricsCache {
    private const val SIZE = 20
    private val scope = CoroutineScope(SupervisorJob())
    private val found = object : LinkedHashMap<String, LyricsData>(SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LyricsData>) = size > SIZE
    }
    private val inFlight = HashMap<String, Deferred<LyricsData?>>()

    @Synchronized fun cached(uri: String): LyricsData? = found[uri]

    /** The lyrics for [track], shared with a fetch already running for it. */
    @Synchronized fun load(session: Session, track: TrackInfo): Deferred<LyricsData?> {
        found[track.uri]?.let { return kotlinx.coroutines.CompletableDeferred(it) }
        return inFlight.getOrPut(track.uri) {
            scope.async(Dispatchers.IO) {
                try {
                    Lyrics(session).getLyrics(track.uri.removePrefix(TRACK_PREFIX), lyricsHintFor(track))
                        .also { data -> if (data != null) synchronized(this@LyricsCache) { found[track.uri] = data } }
                } finally {
                    synchronized(this@LyricsCache) { inFlight.remove(track.uri) }
                }
            }
        }
    }

    /** Starts the fetch for a song that just began playing; see the class comment. */
    fun prefetch(track: TrackInfo?) {
        if (track == null || !track.uri.startsWith(TRACK_PREFIX)) return
        val session = SessionHolder.session ?: return
        val fetch = load(session, track)
        scope.launch(Dispatchers.IO) {
            runCatching { fetch.await() }
                .onFailure { LokiLogger.d("LyricsCache", "prefetch failed: ${it.message}") }
        }
    }

    /** For tests: the cache outlives every ViewModel, so each test starts from an empty one. */
    @Synchronized internal fun clear() {
        found.clear()
        inFlight.clear()
    }

    private const val TRACK_PREFIX = "spotify:track:"
}
