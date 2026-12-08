package ch.snepilatch.wear

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import ch.snepilatch.app.logic.playback.ExoClock
import ch.snepilatch.app.logic.shared.LokiLogger
import kotify.cdn.StreamInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Who drives what the watch plays: Connect while online, the downloads player offline. */
interface StreamOwner {
    /** ExoPlayer finished the track with nothing queued after it. */
    fun ended()

    /** ExoPlayer stepped, gapless, from the playing track into [next], the queued one. */
    fun stepped(next: TrackRef)

    /** No source has [uri]. */
    fun miss(uri: String)

    /** ExoPlayer paused itself (focus gone for good, output unplugged) at [positionMs]. */
    fun pausedBySystem(positionMs: Long)

    /** The tracks after the playing one, for the lookahead. */
    fun ahead(): List<TrackRef>
}

/**
 * The service's ExoPlayer and what it holds: the playing track, and at most one track queued after
 * it so the step into it is gapless. Once a track plays, the next few are looked up ahead (only the
 * next one is handed to ExoPlayer, so only it buffers). Everything that touches ExoPlayer runs on
 * the main thread.
 */
object WatchStream {
    private const val TAG = "WearStream"
    private const val LOOKED_UP_AHEAD = 3

    private data class Loaded(val ref: TrackRef, val source: String, val provider: String, val sources: List<String>)

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var appContext: Context

    @Volatile var owner: StreamOwner = WatchPlayback

    // Main thread only.
    private var exo: ExoPlayer? = null
    private var waitingForPlayer: (() -> Unit)? = null
    private var current: Loaded? = null
    private var queued: Loaded? = null
    private var readyLogged = false
    private var loadJob: Job? = null
    private var aheadJob: Job? = null

    /** The track ExoPlayer plays; Connect's track equal to it means the watch plays Kotify's track. */
    @Volatile var loadedUri: String? = null
        private set

    @Volatile var exoEnded = false
        private set

    /** Means to play: playWhenReady, as the phone reads it, so a buffering player still offers a pause. */
    @Volatile var playing = false
        private set

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** [ref] from the first of [sources] that has it, at [positionMs], playing when [play]. */
    fun load(ref: TrackRef, positionMs: Long, play: Boolean, sources: List<String>) {
        LokiLogger.i(TAG, "Loading ${ref.uri} at ${positionMs}ms (play=$play, sources=$sources)")
        // Up before the lookup, so its session is there to take the foreground the moment audio starts.
        main.launch { if (exo == null) startService() }
        loadJob?.cancel()
        aheadJob?.cancel()
        loadJob = io.launch {
            val resolved = WatchSources.resolveFirst(appContext, ref, sources)
            if (resolved == null) {
                owner.miss(ref.uri)
                return@launch
            }
            val loaded = Loaded(ref, resolved.source, resolved.info.provider, sources)
            withContext(Dispatchers.Main) { playSource(loaded, resolved.info, positionMs, play) }
        }
    }

    private fun playSource(loaded: Loaded, info: StreamInfo, positionMs: Long, play: Boolean) {
        val p = exo
        if (p == null) {
            LokiLogger.w(TAG, "No player service yet, starting it before ${loaded.ref.uri} plays")
            waitingForPlayer = { playSource(loaded, info, positionMs, play) }
            startService()
            return
        }
        ExoClock.newMedia()
        current = loaded
        queued = null
        loadedUri = loaded.ref.uri
        exoEnded = false
        readyLogged = false
        p.setMediaSource(mediaSource(loaded.ref, info), positionMs)
        p.playWhenReady = play
        p.prepare()
        if (play) WatchOutput.suggestHeadphones()
        WatchPlayback.showProvider(loaded.provider)
    }

    private fun mediaSource(ref: TrackRef, info: StreamInfo): MediaSource {
        val metadata = MediaMetadata.Builder()
            .setTitle(ref.title)
            .setArtist(ref.artists.ifBlank { ref.artist })
            .setArtworkUri(ref.imageUrl?.toUri())
            .build()
        val item = MediaItem.Builder().setMediaId(ref.uri).setMediaMetadata(metadata).build()
        return WatchSources.mediaSource(appContext, info, item)
    }

    /** Once the playing track is ready: look up the next few, and queue the first in ExoPlayer. */
    private fun lookAhead() {
        val playingUri = loadedUri ?: return
        val refs = owner.ahead().take(LOOKED_UP_AHEAD)
        if (refs.isEmpty()) return
        aheadJob?.cancel()
        aheadJob = io.launch {
            refs.forEachIndexed { i, ref ->
                val sources = WatchSources.chain(downloaded = WatchDownloads.local(ref.uri) != null)
                val resolved = WatchSources.resolveFirst(appContext, ref, sources) ?: return@forEachIndexed
                if (i == 0) {
                    val next = Loaded(ref, resolved.source, resolved.info.provider, sources)
                    withContext(Dispatchers.Main) { queue(playingUri, next, resolved.info) }
                }
            }
            val ready = refs.count { WatchSources.isCached(it.uri) || WatchDownloads.local(it.uri) != null }
            LokiLogger.i(TAG, "Looked ahead ${refs.size} track(s): $ready ready")
        }
    }

    private fun queue(playingUri: String, next: Loaded, info: StreamInfo) {
        val p = exo ?: return
        if (loadedUri != playingUri || queued != null || p.mediaItemCount != 1) return
        p.addMediaSource(mediaSource(next.ref, info))
        queued = next
        LokiLogger.i(TAG, "Queued ${next.ref.uri} gapless after $playingUri (${next.provider})")
    }

    /** The queue moved on: a queued track that is no longer [nextUri] is dropped, and looked up again. */
    fun keepQueuedOnly(nextUri: String?) = main.launch {
        val p = exo ?: return@launch
        val q = queued ?: return@launch
        if (q.ref.uri == nextUri) return@launch
        LokiLogger.i(TAG, "Next is now ${nextUri ?: "nothing"}, dropping the queued ${q.ref.uri}")
        queued = null
        if (p.mediaItemCount > 1) p.removeMediaItems(p.currentMediaItemIndex + 1, p.mediaItemCount)
        if (readyLogged) lookAhead()
    }

    private fun stepped() {
        val p = exo ?: return
        val next = queued ?: return
        // Told while the old track is still the loaded one, so Kotify advances from it.
        owner.stepped(next.ref)
        if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex)
        ExoClock.newMedia()
        current = next
        queued = null
        loadedUri = next.ref.uri
        exoEnded = false
        readyLogged = false
        WatchPlayback.showProvider(next.provider)
        LokiLogger.i(TAG, "Stepped gapless into ${next.ref.uri}")
        if (SleepTimer.consumeEndOfTrack()) {
            LokiLogger.i(TAG, "Sleep timer: the track ended, pausing")
            WatchPlayback.pause()
        }
    }

    private fun startService() {
        try {
            appContext.startService(Intent(appContext, WatchPlaybackService::class.java))
        } catch (e: IllegalStateException) {
            LokiLogger.w(TAG, "Player service not startable from the background: ${e.message}")
        }
    }

    /** The service's ExoPlayer is up. Main thread. */
    fun attach(player: ExoPlayer) {
        exo = player
        waitingForPlayer?.also { waitingForPlayer = null }?.invoke()
    }

    /** The service is going away with its ExoPlayer. Main thread. */
    fun detach() {
        exo = null
        stopped()
    }

    /** Nothing plays here any more (another device took over). Main thread. */
    fun stop() {
        exo?.stop()
        exo?.clearMediaItems()
        stopped()
    }

    private fun stopped() {
        loadJob?.cancel()
        aheadJob?.cancel()
        current = null
        queued = null
        loadedUri = null
        playing = false
        WatchPlayback.refreshNowPlaying()
    }

    // Transport on what is loaded. Main thread.

    fun play() = exo?.play()

    fun pause() = exo?.pause()

    fun seekTo(positionMs: Long) = exo?.seekTo(positionMs)

    fun positionMs(): Long = exo?.currentPosition ?: 0

    fun hasPlayer() = exo != null

    private fun stateName(state: Int) = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> state.toString()
    }

    /** Installed on the service's ExoPlayer. */
    val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            ExoClock.sample(player)
            val now = player.playWhenReady && player.playbackState != Player.STATE_IDLE
            if (playing != now) {
                playing = now
                WatchPlayback.refreshNowPlaying()
            }
        }

        override fun onIsLoadingChanged(isLoading: Boolean) {
            val p = exo ?: return
            LokiLogger.d(TAG, "loading=$isLoading state=${stateName(p.playbackState)} pos=${p.currentPosition} buffered=${p.bufferedPosition}")
            WatchAudio.recoverFromStall(p)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            exo?.let { p ->
                LokiLogger.d(TAG, "state=${stateName(playbackState)} pos=${p.currentPosition} buffered=${p.bufferedPosition} loading=${p.isLoading}")
                WatchAudio.recoverFromStall(p)
            }
            when (playbackState) {
                Player.STATE_READY -> if (!readyLogged) {
                    readyLogged = true
                    LokiLogger.i(TAG, "Stream ready: $loadedUri (playWhenReady=${exo?.playWhenReady}, pos=${exo?.currentPosition}ms)")
                    WatchPlayback.streamReady()
                    exo?.let(WatchAudio::logTrack)
                    // Right after the track starts, in one burst, then the network is quiet until the next.
                    lookAhead()
                }
                Player.STATE_ENDED -> {
                    exoEnded = true
                    if (SleepTimer.consumeEndOfTrack()) {
                        LokiLogger.i(TAG, "Sleep timer: the track ended, stopping here")
                    } else {
                        owner.ended()
                    }
                }
                else -> Unit
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) stepped()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val lostOutput = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
            if (playWhenReady || !lostOutput || loadedUri == null) return
            val pos = exo?.currentPosition ?: 0
            LokiLogger.i(TAG, "Paused by the system (reason=$reason) at ${pos}ms")
            owner.pausedBySystem(pos)
        }

        override fun onPlayerError(error: PlaybackException) {
            val failed = current ?: return
            LokiLogger.e(TAG, "ExoPlayer error ${error.errorCodeName} on ${failed.ref.uri} (${failed.provider})", error)
            val pos = exo?.currentPosition ?: 0
            val play = exo?.playWhenReady == true
            WatchSources.forget(failed.ref.uri)
            stopped()
            // A stream that fails to play is a miss on its source: the next source is tried.
            val rest = failed.sources.drop(failed.sources.indexOf(failed.source) + 1)
            LokiLogger.i(TAG, "Retrying ${failed.ref.uri} on ${rest.firstOrNull() ?: "no source"}")
            if (rest.isEmpty()) owner.miss(failed.ref.uri) else load(failed.ref, pos, play, rest)
        }
    }
}
