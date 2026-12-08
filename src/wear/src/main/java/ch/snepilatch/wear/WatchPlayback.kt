package ch.snepilatch.wear

import android.content.Context
import android.widget.Toast
import ch.snepilatch.app.logic.playback.ExoClockEngine
import ch.snepilatch.app.logic.shared.LokiLogger
import kotify.api.playerconnect.PlayerConnect
import kotify.api.playerstatus.AdvanceReason
import kotify.api.playerstatus.PlayerStateData
import kotify.api.playerstatus.PlayerTrack
import kotify.api.playerstatus.TrackChangeEvent
import kotify.api.playerstatus.TrackChangeSource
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
import java.util.Locale

/**
 * The watch's one Kotify session and Connect device.
 *
 * Kotify's state machine decides the track (queue, skips, shuffle, the advance at a track's end);
 * the watch never plays Spfy's own stream. [WatchStream] plays the audio from the DRM-free sources
 * in [WatchSources], and Connect is kept paused for them, as the phone keeps it for a file source
 * (#1140). Process scoped, like the phone's SessionHolder: the phone's login can arrive with no
 * activity open. Kotify's events land on its own threads; ExoPlayer is only touched on main.
 */
object WatchPlayback : StreamOwner {
    private const val TAG = "WearPlayback"
    private const val SOURCE_TAG = "WearSource"
    private const val DEVICE_NAME = "Snepilatch Watch"
    private const val PREV_RESTART_MS = 3_000L
    private const val SEEK_TOLERANCE_MS = 1_000L
    private const val UP_NEXT_SHOWN = 20

    // Tracks no source has, skipped in a row before the watch stops trying: the phone's limit.
    private const val MAX_MISSES_IN_A_ROW = 3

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
        /** Where the watch's audio comes from, while the watch plays. */
        val provider: String? = null,
        val trackUri: String? = null,
        val liked: Boolean = false,
        val shuffle: Boolean = false,
        /** `off`, `context` or `track`, as the cluster says it. */
        val repeat: String = "off",
        val contextUri: String? = null,
        val upNext: List<UpNext> = emptyList(),
    )

    data class UpNext(val uri: String, val title: String, val artist: String?, val imageUrl: String?)

    private val statusFlow = MutableStateFlow(Status.SIGNED_OUT)
    val status: StateFlow<Status> = statusFlow
    private val failureFlow = MutableStateFlow<String?>(null)
    val failure: StateFlow<String?> = failureFlow
    internal val nowPlayingFlow = MutableStateFlow(NowPlaying())
    val nowPlaying: StateFlow<NowPlaying> = nowPlayingFlow

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var appContext: Context

    @Volatile private var player: PlayerConnect? = null

    /** The session, for the library and search reads; null until signed in. */
    @Volatile internal var session: Session? = null
        private set

    /** The Connect player, for the commands the browse screens send. */
    internal val connect: PlayerConnect? get() = player

    /**
     * A play the user pressed here and whose track change has not come yet: the phone's
     * pendingUserPlay. Consumed by the next track change, which then plays whatever Connect says.
     */
    @Volatile internal var pendingUserPlay = false

    @Volatile private var engine: ExoClockEngine? = null

    @Volatile private var lastState: PlayerStateData? = null

    // The track Kotify is on; equal to WatchStream.loadedUri while the watch plays Kotify's track.
    @Volatile private var kotifyUri: String? = null

    // Set once Kotify hands the watch a track, until another device takes over: track changes are
    // then the watch's to load, even while a track is between sources and nothing is loaded.
    @Volatile private var ownsPlayback = false

    @Volatile private var missesInARow = 0

    private var startJob: Job? = null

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
        // The phone's profile, the web player on Android Chrome. Its device type also goes into the
        // client token request, so a watch type would need Kotify to split the two.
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
        val eng = ExoClockEngine({ WatchStream.loadedUri != null && WatchStream.loadedUri == kotifyUri })
        val pc = PlayerConnect(sess, deviceName = DEVICE_NAME, playbackEngine = eng)
        pc.setPersistedDeviceId(WatchPrefs.deviceId(appContext))
        engine = eng
        session = sess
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
        // The watch's audio is always a file source, for which Connect is kept paused on purpose
        // (#1140): its play and pause, the echo of the watch's own pauseConnect included, say
        // nothing about the audio. ExoPlayer alone decides; the watch's buttons, headset buttons and
        // audio focus still pause it.
        pc.onPlay { state ->
            if (!state.is_active_device || WatchOffline.active) return@onPlay
            main.launch {
                val fileSource = WatchStream.loadedUri != null
                val applied = connectMovesPlayer(fileSource) { WatchStream.play() }
                LokiLogger.i(TAG, "Remote play ${if (applied) "applied" else "ignored: file source, Connect is kept paused"}")
            }
        }
        pc.onPause {
            if (WatchOffline.active) return@onPause
            main.launch {
                val fileSource = WatchStream.loadedUri != null
                val applied = connectMovesPlayer(fileSource) { WatchStream.pause() }
                LokiLogger.i(TAG, "Remote pause ${if (applied) "applied" else "ignored: file source, Connect is kept paused"}")
            }
        }
        pc.onSeek { positionMs -> main.launch { remoteSeek(positionMs) } }
        pc.onReconnected { LokiLogger.i(TAG, "Dealer reconnected") }
    }

    private fun remoteSeek(positionMs: Long) {
        if (WatchStream.loadedUri == null || WatchOffline.active) return
        val duration = nowPlayingFlow.value.durationMs
        if (positionMs < 0 || (duration > 0 && positionMs > duration + SEEK_TOLERANCE_MS)) {
            LokiLogger.w(TAG, "Ignoring out-of-range remote seek -> ${positionMs}ms (duration=${duration}ms)")
            return
        }
        LokiLogger.i(TAG, "Remote seek -> ${positionMs}ms")
        WatchStream.seekTo(positionMs)
    }

    private fun onTrackChange(event: TrackChangeEvent) {
        val track = event.current
        LokiLogger.i(TAG, "Track change -> ${track?.uri} source=${event.source}")
        kotifyUri = track?.uri
        showTrack(track)
        // A state machine change means the server has this watch playing; otherwise only a track the
        // watch already plays moves on. A cluster push while another device plays is only shown.
        val handedHere = event.source == TrackChangeSource.STATE_MACHINE
        val userPlay = pendingUserPlay
        pendingUserPlay = false
        val streaming = ownsPlayback
        if (track == null) return
        // A track change is the watch's to load while it plays, when handed here, or for a play pressed here.
        val forTheWatch = streaming || handedHere || userPlay
        if (!forTheWatch) return
        // The step into the queued track already plays it; this is Kotify catching up.
        if (track.uri == WatchStream.loadedUri && !WatchStream.exoEnded) return
        if (WatchOffline.active) WatchOffline.stop()
        ownsPlayback = true
        val position = if (handedHere) event.positionMs ?: 0 else 0
        val play = startsPlaying(streaming, userPlay, event.paused)
        val ref = track.toRef()
        val pc = player
        io.launch {
            // Paused before the lookup, as the phone's resolveAndPlay does for a file source, and
            // nothing resumes it once the stream is ready (the phone's shouldResumeConnectOnReady).
            if (pc != null) command("pauseConnect") { pc.pause() }
        }
        WatchStream.load(ref, position, play, WatchSources.chain(downloaded = WatchDownloads.local(ref.uri) != null))
    }

    // StreamOwner: what ExoPlayer tells Connect.

    override fun ended() {
        if (engine?.ended() == true) {
            LokiLogger.i(TAG, "ExoPlayer ended Kotify's track: advancing")
        } else {
            LokiLogger.w(TAG, "ExoPlayer ended a track Kotify is not on, nothing to advance")
        }
    }

    override fun stepped(next: TrackRef) {
        // Kotify advances from the track that just ended, as from a natural end; its track change for
        // [next] then finds it already playing. Connect is paused again, as for every file source track.
        val advanced = engine?.ended() == true
        LokiLogger.i(TAG, "Gapless step into ${next.uri}, Kotify advancing=$advanced")
        val pc = player ?: return
        io.launch { command("pauseConnect") { pc.pause() } }
    }

    override fun miss(uri: String) {
        io.launch {
            val name = nowPlayingFlow.value.title ?: uri
            main.launch { Toast.makeText(appContext, appContext.getString(R.string.no_source, name), Toast.LENGTH_SHORT).show() }
            if (missesInARow >= MAX_MISSES_IN_A_ROW) {
                LokiLogger.w(SOURCE_TAG, "$uri: no source has it, $MAX_MISSES_IN_A_ROW in a row, stopping")
                missesInARow = 0
                return@launch
            }
            missesInARow++
            LokiLogger.w(SOURCE_TAG, "$uri: no source has it, skipping ($missesInARow/$MAX_MISSES_IN_A_ROW)")
            val pc = player ?: return@launch
            command("skipUnmatched") { pc.localNext() }
        }
    }

    override fun pausedBySystem(positionMs: Long) {
        // Connect is told, as the phone does on a focus loss.
        val pc = player ?: return
        io.launch { command("focusPause") { pc.localPause(positionMs) } }
    }

    override fun ahead(): List<TrackRef> {
        val state = lastState ?: return emptyList()
        return aheadOf(state.next_tracks.map { it.toRef() }, state.repeat_mode, count = UP_NEXT_SHOWN)
    }

    /** The stream of the playing track reached ready: a track plays, so the miss count starts over. */
    fun streamReady() {
        missesInARow = 0
    }

    // User controls, from the watch UI and the media session. Main thread.

    fun togglePlay() = if (nowPlayingFlow.value.isPlaying) pause() else play()

    fun play() {
        if (WatchOffline.active) return WatchOutput.whenSuitable { WatchStream.play() }
        val pc = player ?: return
        when {
            WatchStream.loadedUri != null && WatchStream.hasPlayer() -> WatchOutput.whenSuitable {
                WatchStream.play()
                val pos = WatchStream.positionMs()
                io.launch { command("resume") { pc.localResume(pos) } }
            }
            lastState?.let { it.has_active_device && !it.is_active_device } == true ->
                io.launch { command("resumeRemote") { pc.resume() } }
            else -> WatchOutput.whenSuitable {
                LokiLogger.i(TAG, "Play on the watch: transferring playback here")
                pendingUserPlay = true
                io.launch { command("transferHere") { if (!pc.transferPlaybackHere()) pendingUserPlay = false } }
            }
        }
    }

    fun pause() {
        // Whatever else holds, ExoPlayer stops, and no earlier play is left waiting to start it.
        pendingUserPlay = false
        WatchStream.pause()
        if (WatchOffline.active) return
        val pc = player ?: return
        if (WatchStream.loadedUri != null) {
            val pos = WatchStream.positionMs()
            io.launch { command("pause") { pc.localPause(pos) } }
        } else {
            io.launch { command("pauseRemote") { pc.pause() } }
        }
    }

    fun next() {
        if (WatchOffline.active) return WatchOffline.next()
        val pc = player ?: return
        val local = ownsPlayback
        io.launch { command("next") { if (local) pc.localNext(AdvanceReason.USER_SKIP) else pc.skipNext() } }
    }

    fun previous() {
        val pos = WatchStream.positionMs()
        if (WatchOffline.active) return WatchOffline.previous(pos)
        val pc = player ?: return
        if (WatchStream.loadedUri == null) {
            io.launch { command("previousRemote") { pc.skipPrevious() } }
            return
        }
        if (pos > PREV_RESTART_MS) {
            // Not reported: Connect is kept paused, and a report to that only echoes a pause back (#1140).
            WatchStream.seekTo(0)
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
            // A failed command has no echo, so a play waiting for one must not catch a later change.
            pendingUserPlay = false
            LokiLogger.e(TAG, "CMD $name failed", e)
        }
    }

    /** Where the track stands now, from ExoPlayer while the watch plays it. Main thread. */
    fun positionMs(): Long {
        if (WatchStream.loadedUri != null) return WatchStream.positionMs()
        val state = lastState ?: return 0
        val pc = player ?: return state.position_as_of_timestamp
        return state.positionAt(pc.serverNowMs())
    }

    private fun showState(state: PlayerStateData) {
        lastState = state
        if (WatchOffline.active) return
        val next = state.next_tracks.filter { isPlayableUri(it.uri) }
        nowPlayingFlow.value = nowPlayingFlow.value.copy(
            shuffle = state.shuffle_mode != "off",
            repeat = state.repeat_mode,
            contextUri = state.context_uri,
            upNext = next.take(UP_NEXT_SHOWN).map { UpNext(it.uri, it.name ?: it.uri, it.artistName, artUrl(it.imageUrl)) },
        )
        state.track?.uri?.let { kotifyUri = it }
        if (state.has_active_device && !state.is_active_device && ownsPlayback) {
            LokiLogger.i(TAG, "Playback moved to another device, stopping the watch's stream")
            ownsPlayback = false
            pendingUserPlay = false
            main.launch { WatchStream.stop() }
        } else if (ownsPlayback) {
            WatchStream.keepQueuedOnly(next.firstOrNull()?.uri.takeIf { state.repeat_mode != "track" })
        }
        showTrack(state.track)
    }

    private fun showTrack(track: PlayerTrack?) {
        if (WatchOffline.active) return
        val ref = track?.toRef()
        val duration = lastState?.duration?.takeIf { it > 0 } ?: ref?.durationMs ?: 0
        show(ref, duration)
    }

    /** [ref] as the playing track, from Connect or the downloads player. */
    internal fun show(ref: TrackRef?, durationMs: Long) {
        if (ref?.uri != nowPlayingFlow.value.trackUri) ref?.uri?.let(WatchLibrary::checkLiked)
        nowPlayingFlow.value = nowPlayingFlow.value.copy(
            trackUri = ref?.uri,
            title = ref?.title,
            artist = ref?.artists?.ifBlank { ref.artist },
            artUrl = ref?.imageUrl,
            durationMs = durationMs,
        )
        refreshNowPlaying()
    }

    fun showProvider(provider: String) {
        nowPlayingFlow.value = nowPlayingFlow.value.copy(provider = provider)
        refreshNowPlaying()
    }

    fun refreshNowPlaying() {
        val state = lastState
        val onWatch = WatchStream.loadedUri != null
        nowPlayingFlow.value = nowPlayingFlow.value.copy(
            isPlaying = if (onWatch) WatchStream.playing else state?.isActuallyPlaying == true && !WatchOffline.active,
            onWatch = onWatch,
            provider = nowPlayingFlow.value.provider.takeIf { onWatch },
            otherDeviceActive = !WatchOffline.active && state?.let { it.has_active_device && !it.is_active_device } == true,
        )
        NowPlayingTile.update(appContextOrNull())
    }

    private fun appContextOrNull(): Context? = if (::appContext.isInitialized) appContext else null

    fun init(context: Context) {
        appContext = context.applicationContext
    }
}
