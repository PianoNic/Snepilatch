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
import ch.snepilatch.app.logic.playback.ExoClockEngine
import ch.snepilatch.app.logic.playback.engine.SpfyCdnResolver
import ch.snepilatch.app.logic.playback.engine.spfyDrmSource
import ch.snepilatch.app.logic.shared.LokiLogger
import kotify.api.playerconnect.PlayerConnect
import kotify.api.playerstatus.AdvanceReason
import kotify.api.playerstatus.PlayerStateData
import kotify.api.playerstatus.PlayerTrack
import kotify.api.playerstatus.TrackChangeEvent
import kotify.api.playerstatus.TrackChangeSource
import kotify.cdn.SpfyPlayback
import kotify.client.AuthExpiredException
import kotify.config.DeviceProfile
import kotify.session.Session
import kotify.session.SessionConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * The watch's one Kotify session and Connect device, and the ExoPlayer it plays through.
 *
 * Process scoped, like the phone's SessionHolder: the phone's login can arrive with no activity
 * open. Kotify's events land on its own threads; everything that touches ExoPlayer runs on main.
 */
object WatchPlayback {
    private const val TAG = "WearPlayback"
    private const val DEVICE_NAME = "Snepilatch Watch"
    private const val PREV_RESTART_MS = 3_000L
    private const val SEEK_TOLERANCE_MS = 1_000L
    private const val MAX_MIRROR_RETRIES = 2

    enum class Status { SIGNED_OUT, CONNECTING, READY, FAILED }

    data class NowPlaying(
        val title: String? = null,
        val artist: String? = null,
        val artUrl: String? = null,
        val durationMs: Long = 0,
        val isPlaying: Boolean = false,
        /** The watch itself plays the track. */
        val onWatch: Boolean = false,
        /** Another of the account's devices plays it. */
        val otherDeviceActive: Boolean = false,
    )

    private val statusFlow = MutableStateFlow(Status.SIGNED_OUT)
    val status: StateFlow<Status> = statusFlow
    private val failureFlow = MutableStateFlow<String?>(null)
    val failure: StateFlow<String?> = failureFlow
    private val nowPlayingFlow = MutableStateFlow(NowPlaying())
    val nowPlaying: StateFlow<NowPlaying> = nowPlayingFlow

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var appContext: Context

    @Volatile private var player: PlayerConnect? = null

    @Volatile private var spfy: SpfyPlayback? = null

    @Volatile private var resolver: SpfyCdnResolver? = null

    @Volatile private var engine: ExoClockEngine? = null

    @Volatile private var lastState: PlayerStateData? = null

    private var startJob: Job? = null
    private var loadJob: Job? = null

    // The service's ExoPlayer, and a load that came before the service did. Main thread only.
    private var exo: ExoPlayer? = null
    private var waitingForPlayer: (() -> Unit)? = null
    private var current: Load? = null
    private var readyLogged = false

    // The track Kotify is on and the one ExoPlayer holds; equal while the watch plays Kotify's track.
    @Volatile private var kotifyUri: String? = null

    @Volatile private var loadedUri: String? = null

    @Volatile private var exoEnded = false

    @Volatile private var exoPlaying = false

    // onPlaybackId and onTrackChange race for one transition; either may come first.
    @Volatile private var latestFileId: String? = null

    @Volatile private var latestFileUri: String? = null

    @Volatile private var waitingForFileId: TrackChangeEvent? = null

    private data class Load(val track: PlayerTrack, val fileId: String, val positionMs: Long, val play: Boolean, val mirror: Int)

    fun start(context: Context, cookies: Map<String, String>) {
        appContext = context.applicationContext
        if (player != null || startJob?.isActive == true) return
        statusFlow.value = Status.CONNECTING
        failureFlow.value = null
        startJob = io.launch {
            try {
                connect(cookies)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthExpiredException) {
                LokiLogger.w(TAG, "The saved login is dead (${e.message}), asking to sign in again")
                WatchPrefs.clearCookies(appContext)
                statusFlow.value = Status.SIGNED_OUT
            } catch (e: Exception) {
                LokiLogger.e(TAG, "Start failed", e)
                failureFlow.value = e.message ?: e.javaClass.simpleName
                statusFlow.value = Status.FAILED
            }
        }
    }

    /** Drops the session and starts over from the stored login. */
    fun retry(context: Context) {
        appContext = context.applicationContext
        io.launch {
            player?.let { old -> runCatching { old.disconnect() } }
            player = null
            val cookies = WatchPrefs.loadCookies(appContext)
            if (cookies == null) statusFlow.value = Status.SIGNED_OUT else start(appContext, cookies)
        }
    }

    private suspend fun connect(cookies: Map<String, String>) {
        // The phone's profile: the browser an Android Widevine CDM belongs to. Its device type also
        // goes into the client token request, so a watch type would need Kotify to split the two.
        val sess = Session(
            SessionConfig(
                identifier = "kotify-android",
                language = Locale.getDefault().language,
                initialCookies = cookies,
                deviceProfile = DeviceProfile.CHROME_ANDROID_DESKTOP,
            )
        )
        sess.load()
        sess.onAuthLost = {
            LokiLogger.e(TAG, "Session auth lost")
            failureFlow.value = "Signed out, sign in again"
            statusFlow.value = Status.FAILED
        }
        val sp = SpfyPlayback(sess)
        val eng = ExoClockEngine({ loadedUri != null && loadedUri == kotifyUri })
        val pc = PlayerConnect(sess, deviceName = DEVICE_NAME, playbackEngine = eng)
        pc.setPersistedDeviceId(WatchPrefs.deviceId(appContext))
        spfy = sp
        engine = eng
        resolver = SpfyCdnResolver(sp).also { it.onResolved = { info -> player?.reportStreamResolved(info) } }
        player = pc
        wire(pc)
        pc.ready()
        LokiLogger.i(TAG, "Player ready as \"$DEVICE_NAME\", device ${pc.ourDeviceId()}")
        statusFlow.value = Status.READY
        pc.getState()?.let(::showState)
    }

    private fun wire(pc: PlayerConnect) {
        pc.onState(::showState)
        pc.onTrackChange(::onTrackChange)
        pc.onPlaybackId { fileId, uri ->
            LokiLogger.i(TAG, "File id $fileId for ${uri ?: "?"}")
            latestFileId = fileId
            latestFileUri = uri
            val waiting = waitingForFileId
            if (waiting != null && (uri == null || uri == waiting.current?.uri)) {
                waitingForFileId = null
                begin(waiting, fileId)
            }
        }
        pc.onPlay { state ->
            if (!state.is_active_device) return@onPlay
            main.launch {
                if (loadedUri == null) return@launch
                LokiLogger.i(TAG, "Remote play")
                exo?.play()
            }
        }
        pc.onPause {
            main.launch {
                if (loadedUri == null) return@launch
                LokiLogger.i(TAG, "Remote pause")
                exo?.pause()
            }
        }
        pc.onSeek { positionMs -> main.launch { remoteSeek(positionMs) } }
        pc.onReconnected { LokiLogger.i(TAG, "Dealer reconnected") }
    }

    private fun remoteSeek(positionMs: Long) {
        val p = exo ?: return
        if (loadedUri == null) return
        val duration = p.duration
        if (positionMs < 0 || (duration > 0 && positionMs > duration + SEEK_TOLERANCE_MS)) {
            LokiLogger.w(TAG, "Ignoring out-of-range remote seek -> ${positionMs}ms (duration=${duration}ms)")
            return
        }
        LokiLogger.i(TAG, "Remote seek -> ${positionMs}ms")
        p.seekTo(positionMs)
    }

    private fun onTrackChange(event: TrackChangeEvent) {
        val track = event.current
        LokiLogger.i(TAG, "Track change -> ${track?.uri} fileId=${event.currentFileId} source=${event.source}")
        kotifyUri = track?.uri
        if (event.currentFileId != null) {
            latestFileId = event.currentFileId
            latestFileUri = track?.uri
        }
        showTrack(track)
        // A state machine change means the server has this watch playing; otherwise only a track the
        // watch already plays moves on. A cluster push while another device plays is only shown.
        val handedHere = event.source == TrackChangeSource.STATE_MACHINE
        if (track == null || (loadedUri == null && !handedHere)) return
        if (track.uri == loadedUri && !exoEnded) return
        val fileId = event.currentFileId ?: latestFileId?.takeIf { latestFileUri == track.uri }
        if (fileId == null) {
            LokiLogger.i(TAG, "Waiting for the file id of ${track.uri}")
            waitingForFileId = event
            return
        }
        begin(event, fileId)
    }

    private fun begin(event: TrackChangeEvent, fileId: String) {
        val track = event.current ?: return
        val position = if (event.source == TrackChangeSource.STATE_MACHINE) event.positionMs ?: 0 else 0
        load(Load(track, fileId, position, play = event.paused != true, mirror = 0))
    }

    private fun load(l: Load) {
        if (WatchDrm.supported.value == false) {
            LokiLogger.e(TAG, "No Widevine on this watch, not loading ${l.track.uri}")
            return
        }
        val res = resolver ?: return
        val sp = spfy ?: return
        LokiLogger.i(TAG, "Loading ${l.track.uri} at ${l.positionMs}ms (play=${l.play}, mirror=${l.mirror})")
        loadJob?.cancel()
        loadJob = io.launch {
            try {
                val stream = res.resolveForFileId(l.fileId, l.mirror)
                LokiLogger.i(TAG, "Resolved ${l.track.uri}: ${stream.mirrorCount} mirror(s), pssh=${stream.pssh != null}")
                val item = MediaItem.Builder()
                    .setMediaId(l.track.uri)
                    .setUri(stream.cdnUrl)
                    .setMediaMetadata(metadata(l.track))
                    .build()
                val source = spfyDrmSource(appContext, sp, item, stream.certificate, stream.pssh)
                withContext(Dispatchers.Main) { playSource(l, source) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LokiLogger.e(TAG, "Resolve failed for ${l.track.uri}", e)
            }
        }
    }

    private fun playSource(l: Load, source: MediaSource) {
        val p = exo
        if (p == null) {
            LokiLogger.w(TAG, "No player service yet, starting it before ${l.track.uri} plays")
            waitingForPlayer = { playSource(l, source) }
            startService()
            return
        }
        ExoClock.newMedia()
        current = l
        loadedUri = l.track.uri
        exoEnded = false
        readyLogged = false
        p.setMediaSource(source, l.positionMs)
        p.playWhenReady = l.play
        p.prepare()
        if (l.play) WatchOutput.suggestHeadphones()
        refreshNowPlaying()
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
        loadedUri = null
        current = null
        refreshNowPlaying()
    }

    /** Installed on the service's ExoPlayer. */
    val exoListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            ExoClock.sample(player)
            if (exoPlaying != player.isPlaying) {
                exoPlaying = player.isPlaying
                refreshNowPlaying()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> if (!readyLogged) {
                    readyLogged = true
                    LokiLogger.i(TAG, "Stream ready: $loadedUri (playWhenReady=${exo?.playWhenReady}, pos=${exo?.currentPosition}ms)")
                }
                Player.STATE_ENDED -> ended()
                else -> Unit
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val lostOutput = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
            if (playWhenReady || !lostOutput || loadedUri == null) return
            // ExoPlayer paused itself; Connect is told, as the phone does on a focus loss.
            val pos = exo?.currentPosition ?: 0
            LokiLogger.i(TAG, "Paused by the system (reason=$reason) at ${pos}ms")
            val pc = player ?: return
            io.launch { command("focusPause") { pc.localPause(pos) } }
        }

        override fun onPlayerError(error: PlaybackException) {
            val l = current ?: return
            LokiLogger.e(TAG, "ExoPlayer error ${error.errorCodeName} on ${l.track.uri}", error)
            val pos = exo?.currentPosition ?: l.positionMs
            loadedUri = null
            current = null
            if (l.mirror < MAX_MIRROR_RETRIES) {
                load(l.copy(positionMs = pos, mirror = l.mirror + 1))
            } else {
                LokiLogger.e(TAG, "Every mirror failed for ${l.track.uri}, giving up on it")
                refreshNowPlaying()
            }
        }
    }

    private fun ended() {
        exoEnded = true
        if (engine?.ended() == true) {
            LokiLogger.i(TAG, "ExoPlayer ended Kotify's track: advancing")
        } else {
            LokiLogger.w(TAG, "ExoPlayer ended a track Kotify is not on, nothing to advance")
        }
    }

    // User controls, from the watch UI and the media session. Main thread.

    fun togglePlay() = if (nowPlayingFlow.value.isPlaying) pause() else play()

    fun play() {
        val pc = player ?: return
        val p = exo
        when {
            loadedUri != null && p != null -> WatchOutput.whenSuitable {
                p.play()
                val pos = p.currentPosition
                io.launch { command("resume") { pc.localResume(pos) } }
            }
            lastState?.let { it.has_active_device && !it.is_active_device } == true ->
                io.launch { command("resumeRemote") { pc.resume() } }
            else -> WatchOutput.whenSuitable {
                LokiLogger.i(TAG, "Play on the watch: transferring playback here")
                io.launch { command("transferHere") { pc.transferPlaybackHere() } }
            }
        }
    }

    fun pause() {
        val pc = player ?: return
        val p = exo
        if (loadedUri != null && p != null) {
            p.pause()
            val pos = p.currentPosition
            io.launch { command("pause") { pc.localPause(pos) } }
        } else {
            io.launch { command("pauseRemote") { pc.pause() } }
        }
    }

    fun next() {
        val pc = player ?: return
        val local = loadedUri != null
        io.launch { command("next") { if (local) pc.localNext(AdvanceReason.USER_SKIP) else pc.skipNext() } }
    }

    fun previous() {
        val pc = player ?: return
        val p = exo
        if (loadedUri == null || p == null) {
            io.launch { command("previousRemote") { pc.skipPrevious() } }
            return
        }
        val pos = p.currentPosition
        if (pos > PREV_RESTART_MS) {
            p.seekTo(0)
            io.launch { command("restart") { pc.localSeek(0) } }
        } else {
            io.launch { command("previous") { pc.localPrevious(pos) } }
        }
    }

    private suspend fun command(name: String, block: suspend () -> Any?) {
        try {
            block()
            LokiLogger.i(TAG, "CMD $name done")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LokiLogger.e(TAG, "CMD $name failed", e)
        }
    }

    /** Where the track stands now, from ExoPlayer while the watch plays it. Main thread. */
    fun positionMs(): Long {
        val p = exo
        if (loadedUri != null && p != null) return p.currentPosition
        val state = lastState ?: return 0
        val pc = player ?: return state.position_as_of_timestamp
        return state.positionAt(pc.serverNowMs())
    }

    private fun showState(state: PlayerStateData) {
        lastState = state
        state.track?.uri?.let { kotifyUri = it }
        if (state.has_active_device && !state.is_active_device && loadedUri != null) {
            LokiLogger.i(TAG, "Playback moved to another device, stopping the watch's stream")
            loadedUri = null
            loadJob?.cancel()
            main.launch {
                current = null
                exo?.stop()
            }
        }
        showTrack(state.track)
    }

    private fun showTrack(track: PlayerTrack?) {
        val state = lastState
        val duration = state?.duration?.takeIf { it > 0 } ?: track?.durationMs ?: 0
        nowPlayingFlow.value = nowPlayingFlow.value.copy(
            title = track?.name,
            artist = track?.let(::artistOf),
            artUrl = artUrl(track?.imageLargeUrl ?: track?.imageUrl),
            durationMs = duration,
        )
        refreshNowPlaying()
    }

    private fun refreshNowPlaying() {
        val state = lastState
        val onWatch = loadedUri != null
        nowPlayingFlow.value = nowPlayingFlow.value.copy(
            isPlaying = if (onWatch) exoPlaying else state?.isActuallyPlaying == true,
            onWatch = onWatch,
            otherDeviceActive = state?.let { it.has_active_device && !it.is_active_device } == true,
        )
    }

    private fun artistOf(track: PlayerTrack): String? =
        track.artistNames.joinToString(", ").ifBlank { track.artistName }

    /** Cluster artwork comes as an image uri; Coil and the media session need the CDN url. */
    private fun artUrl(raw: String?): String? = when {
        raw.isNullOrBlank() -> null
        raw.startsWith(IMAGE_URI_PREFIX) -> "https://i.scdn.co/image/" + raw.removePrefix(IMAGE_URI_PREFIX)
        else -> raw
    }

    private const val IMAGE_URI_PREFIX = "spotify:image:"

    private fun metadata(track: PlayerTrack): MediaMetadata = MediaMetadata.Builder()
        .setTitle(track.name)
        .setArtist(artistOf(track))
        .setArtworkUri(artUrl(track.imageLargeUrl ?: track.imageUrl)?.toUri())
        .build()
}
