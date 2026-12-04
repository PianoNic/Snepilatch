package ch.snepilatch.app.viewmodel

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.annotation.StringRes
import ch.snepilatch.app.R
import ch.snepilatch.app.data.UiMessage
import ch.snepilatch.app.logic.download.toTrackInfo
import ch.snepilatch.app.logic.download.LocalFiles
import ch.snepilatch.app.logic.playback.OfflineController
import ch.snepilatch.app.logic.playback.OfflinePlayer
import ch.snepilatch.app.logic.playback.PhoneVolume
import ch.snepilatch.app.logic.download.Downloads
import ch.snepilatch.app.logic.playback.QueueMovePlan
import ch.snepilatch.app.logic.playback.ResumeLoader
import ch.snepilatch.app.logic.playback.planQueueMove
import ch.snepilatch.app.logic.relay.RelayCommand
import ch.snepilatch.app.logic.relay.RelayJam
import ch.snepilatch.app.logic.shared.LokiLogger
import ch.snepilatch.app.logic.shared.detectActiveAudioOutput
import ch.snepilatch.app.logic.playback.RecentPlays
import ch.snepilatch.app.logic.shared.NetworkState
import ch.snepilatch.app.logic.shared.hasInternet
import ch.snepilatch.app.logic.shared.normalizeSpfyImageUrl
import ch.snepilatch.app.logic.playback.InfiniPlayController
import ch.snepilatch.app.logic.playback.InfiniPlayViz
import ch.snepilatch.app.logic.playback.JamListenAlong
import ch.snepilatch.app.logic.playback.MusicPlaybackService
import ch.snepilatch.app.logic.playback.PlaybackCache
import ch.snepilatch.app.logic.playback.PositionInterpolator
import ch.snepilatch.app.logic.shared.AccountStore
import ch.snepilatch.app.logic.shared.SessionResume
import ch.snepilatch.app.logic.shared.StartupCache
import ch.snepilatch.app.logic.shared.SavedAccount
import ch.snepilatch.app.logic.shared.SessionHolder
import ch.snepilatch.app.logic.shared.AppMessages
import ch.snepilatch.app.logic.shared.spfyId

import ch.snepilatch.app.logic.download.DownloadActions
import ch.snepilatch.app.logic.playback.AudioSourceResolver
import ch.snepilatch.app.logic.playback.engine.SpfyCdnResolver
import ch.snepilatch.app.logic.playback.engine.SpfyStream
import ch.snepilatch.app.data.*
import java.util.concurrent.atomic.AtomicReference
import kotify.api.artist.Artist
import kotify.api.playerconnect.NoActiveDeviceException
import kotify.api.playerconnect.PlayerConnect
import kotify.api.playerstatus.TrackChangeEvent
import kotify.api.playerstatus.TrackChangeSource
import kotify.api.playlist.Playlist
import kotify.api.playerstatus.DeviceInfo
import kotify.api.playerstatus.PlayerStateData
import kotify.api.playerstatus.PlayerTrack
import kotify.api.song.Song
import kotify.api.user.User
import kotify.cdn.SpfyPlayback
import kotify.cdn.StreamInfo
import kotify.cdn.StreamResult
import kotify.session.Session
import kotify.session.SessionConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import ch.snepilatch.app.logic.shared.AppSettings
import ch.snepilatch.app.logic.shared.Navigator
import ch.snepilatch.app.logic.shared.ThemeController
import ch.snepilatch.app.logic.shared.launchWith
import ch.snepilatch.app.logic.shared.JamHolder

@Suppress("TooManyFunctions") // central view-model; split-by-feature is tracked separately
class PlaybackViewModel(
    internal val queueIoDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val TAG = "PlaybackVM"

    // Navigation lives in the process-scoped Navigator; the ViewModel delegates (see navigateTo/goBack
    // below). Reset on construction so a fresh ViewModel (cold process / recreated Activity) starts at
    // HOME — config changes retain the ViewModel, so rotation keeps the current screen.
    init { Navigator.reset() }
    val currentScreen: StateFlow<Screen> get() = Navigator.currentScreen
    val needsLogin = MutableStateFlow(false)

    // Session state — ownership lives in SessionHolder (process-scoped).
    // These accessors make it obvious that the VM is a reader, not an owner,
    // and keep the rest of the file unchanged.
    private var session: Session?
        get() = SessionHolder.session
        set(value) { SessionHolder.session = value }
    private var player: PlayerConnect?
        get() = SessionHolder.player
        set(value) { SessionHolder.player = value }
    private var username: String = ""
    val isInitialized = MutableStateFlow(false)

    /** Set instead of [initError] so the UI still renders; only downloaded tracks play. */
    val isOffline = MutableStateFlow(false)

    /** A local file is playing (#1070): the offline engine has it while the network is fine. */
    val localPlayback = MutableStateFlow(false)
    private val engineOwnsPlayback get() = isOffline.value || localPlayback.value
    val initError = MutableStateFlow<UiMessage?>(null)
    val rateLimitCooldown = MutableStateFlow(false)
    val cooldownSeconds = MutableStateFlow(0)
    private var initRetryCount = 0

    // Streaming
    private var spfyPlayback: SpfyPlayback?
        get() = SessionHolder.spfyPlayback
        set(value) { SessionHolder.spfyPlayback = value }
    private var cdnResolver: SpfyCdnResolver?
        get() = SessionHolder.cdnResolver
        set(value) { SessionHolder.cdnResolver = value }
    private var latestFileId: String? = null  // from TrackPlaybackHandler via onPlaybackId

    // Which track latestFileId belongs to. Without it a file id outlives its own track and gets
    // handed to the next one, which then loads the wrong song's audio under the new song's name.
    private var latestFileUri: String? = null

    // Direct https audio URLs for external/RSS podcast episodes (no Spfy file id, no DRM), keyed by
    // episode uri and pushed via onExternalUrl. Small bounded cache; hosted content never appears here.
    private val externalUrlByUri = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(16, 0.75f, false) {
            override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > 32
        }
    )
    internal var currentStreamUri: String? = null // internal so tests can stand in a committed stream

    // Eternal InfiniPlay: fetches the current track's audio-analysis, builds a beat-similarity graph, and
    // seeks ExoPlayer to similar beats so the song plays forever. Logic only — toggle via toggleInfiniPlay().
    private val infiniPlay = InfiniPlayController(
        scope = viewModelScope,
        currentTrackId = { currentStreamUri?.takeIf { it.startsWith("spotify:track:") }?.substringAfterLast(":") },
    )
    val infiniPlayEnabled: StateFlow<Boolean> = infiniPlay.enabled
    val infiniPlayViz: StateFlow<InfiniPlayViz?> = infiniPlay.viz
    private var savedRepeatForInfiniPlay: String? = null
    private var infiniPlayRepeatObserverStarted = false

    private var nextStreamUrl: String? = null
    private var nextTrackInfo: TrackInfo? = null
    private var nextStreamProvider: String? = null

    // Request headers the pre-resolved next stream needs (anandserver X-API-Key);
    // empty for direct URLs and Deezer (which is pre-registered with the proxy).
    private var nextStreamHeaders: Map<String, String> = emptyMap()

    // Set when the user explicitly taps a track to play (playTrack). Lets the
    // next onTrackChange resolve+play locally even from an idle/not-streaming
    // start — otherwise the guard meant for passive init pushes swallows it and
    // the first song after launch plays on Spfy's side with no local audio.
    private var pendingUserPlay = false
    private var nextCdnUrl: String? = null      // Pre-resolved Spfy CDN URL (DRM)
    private var nextCdnFileId: String? = null   // File ID for the pre-resolved CDN track

    // --- Optimistic skip (see #560) ---------------------------------------------------------
    // Scaffolding, deliberately confined to `applyOptimisticSkip` and one guard in
    // updatePlaybackFromState so it can be lifted out wholesale once the local state machine owns
    // playback state. The web player never needs this: its core walks the state-machine graph on
    // the spot (Application.ts `_transitionTo`) and the UI renders the new state immediately, with
    // audio resolution trailing. We wait for the dealer instead, so we stand in for that here.
    private var optimisticSkipFromUri: String? = null
    private var optimisticSkipAt: Long = 0L

    // timing: when last user command was sent
    private var lastCommandTs: Long = 0L
    private var lastCommandName: String = ""

    /** Which way the last track change went, so the cover animates towards where the track came from. */
    val skippedBack = MutableStateFlow(false)

    // Diagnostic: wall-clock when the current ad-skip began (onAd). Milestones log deltas against it
    // so we can see exactly where a single-ad skip spends its ~3s (silent clip / advance / post-ad
    // resolve). Reset to 0 once the post-ad real track's audio is producing.
    private var adSkipStartTs: Long = 0L

    // Generation counter for ads; a new ad supersedes any watchdog armed for the previous one.
    private var adEpoch: Long = 0L
    private var playUrlAt: Long = 0L      // timing: when playUrl/playDrmUrl was last called

    // Cold-start sync: when the user taps play with nothing loaded in ExoPlayer,
    // we call transferPlaybackHere(restorePaused=true) — claim the device on
    // Spfy Connect WITHOUT emitting audio anywhere — and wait for Spfy's
    // state machine to push the current track's file_id via the onPlaybackId
    // callback. We then resolve a CDN URL for that file, load ExoPlayer paused,
    // and the shared onReady callback seeks + starts ExoPlayer + Spfy in
    // lock-step. This is the same protocol the open.spotify.com web player uses.
    // A queue tap already knows which track it asked for, and the local state machine hands us its
    // file id about 250ms later. Waiting for the dealer's onTrackChange echo instead costs roughly
    // 2.3s, and that echo carries no file id anyway. The reference client's player resolves the CDN
    // url the moment it has a file id, and its own capture shows storage-resolve 190ms after the
    // command, so this matches it rather than inventing something.
    private var tapUri: String? = null
    private var tapFileId: kotlinx.coroutines.CompletableDeferred<String>? = null
    private var earlyLoadedUri: String? = null

    private val preload = Preload(viewModelScope) { track, at -> resumeLoader.preloadFileSource(track, at) }
    private var warmHandoff = false

    private var coldStartPending = false

    // A hand-back from another device is loading; onReady then skips the Connect resume (#787).
    @Volatile private var handBackPending = false

    // The position-aware loaders the cold start and a hand-back share. The stream bookkeeping
    // stays here, reached through the hooks.
    private val resumeLoader = ResumeLoader(object : ResumeLoader.Hooks {
        override val cdnResolver: SpfyCdnResolver? get() = this@PlaybackViewModel.cdnResolver
        override fun markPlayUrl() { playUrlAt = System.currentTimeMillis() }
        override fun commitStream(uri: String, provider: String?) = this@PlaybackViewModel.commitStream(uri, provider)
        override fun cacheKeyFor(uri: String, info: StreamInfo): String? = this@PlaybackViewModel.cacheKeyFor(uri, info)
    })
    private var coldStartFileId: kotlinx.coroutines.CompletableDeferred<String>? = null

    // Auto-recovery budget for transient ExoPlayer/DRM errors (e.g. a throttled Widevine license):
    // instead of going silent until the user taps play, re-resolve + reload the SAME track at its last
    // position. Refilled when a DIFFERENT track reaches onReady; exhausting it skips forward so a
    // genuinely unplayable track can't loop forever. See [recoveringUri] for why "different" matters.
    private var playbackErrorRetries = 0

    // The uri currently being auto-recovered. A recovery reload of the SAME failing track also reaches
    // onReady (it buffers fine, then fails again at the same spot), so resetting the retry budget on
    // every onReady pinned recovery to mirror #1 forever — the track never escalated mirrors or
    // skipped. We only refill the budget when onReady fires for a uri OTHER than the one we're
    // recovering, i.e. playback genuinely moved on to a healthy track.
    private var recoveringUri: String? = null
    val isStreaming = MutableStateFlow(false)
    val streamProvider = MutableStateFlow<String?>(null)
    val isNextReady = MutableStateFlow(false)

    private var suppressRemotePause = false

    // Set when an end-of-track advance fails because the transport dropped (e.g. a Wi-Fi/cell
    // handover times the connect-state request out). Like the web player, we DON'T tear the session
    // down on a recoverable disconnect — we keep the stream and re-fire the advance once the dealer
    // reconnects (mirrors the JS _onConnectionId → register → resume path).
    @Volatile
    private var advancePendingReconnect = false
    private var resolveJob: Job? = null  // Cancel in-flight resolveAndPlay when a new track arrives

    // A playback error's recovery and the track it reloads, published as one value because Kotify's
    // threads read it; cancelled when the app moves to another track.
    @Volatile private var recovery: Pair<String?, Job>? = null


    // Account
    private val _account = MutableStateFlow(AccountInfo())
    val account: StateFlow<AccountInfo> = _account

    // Playback (internal so tests can seed state without going through the
    // network-dependent initialize/resolve paths)
    internal val _playback = MutableStateFlow(PlaybackUiState())
    val playback: StateFlow<PlaybackUiState> = _playback

    // Minimal projections of playback for list rows. Subscribing a row to the whole
    // PlaybackUiState recomposes it on every position tick (the interpolator updates
    // positionMs several times a second), so a list of N visible rows recomposes N times
    // per tick — the scroll jank. A row only needs to know whether *it* is the current
    // track and whether playback is active; distinctUntilChanged collapses the ticks so
    // these emit only on an actual track change or play/pause.
    val currentTrackUri: StateFlow<String?> = _playback
        .map { it.track?.uri }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val isPlayingFlow: StateFlow<Boolean> = _playback
        .map { it.isPlaying }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // Further single-field projections so the mini-player and player screens can collect exactly what
    // they draw instead of the whole PlaybackUiState — otherwise the interpolator's 2Hz positionMs
    // rewrite recomposes every one of those composables twice a second, app-wide. positionFlow is the
    // only 2Hz projection and must be collected ONLY inside a progress-bar leaf.
    val currentTrack: StateFlow<TrackInfo?> = _playback
        .map { it.track }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val isPausedFlow: StateFlow<Boolean> = _playback
        .map { it.isPaused }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val isAdFlow: StateFlow<Boolean> = _playback
        .map { it.isAd }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val durationFlow: StateFlow<Long> = _playback
        .map { it.durationMs }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0L)

    /**
     * A shuffle or repeat change the cluster has not confirmed yet. Meanwhile the value we asked for
     * stands: a cluster frame answering one of our own position reports can land in that window still
     * carrying the old options. The buttons stay usable; a tap in that window is a new request.
     */
    val optionsPending = MutableStateFlow(false)

    /** Whether the shuffle and repeat buttons are usable: the server's restrictions decide. */
    val canToggleShuffleFlow: StateFlow<Boolean> = _playback
        .map { it.canToggleShuffle }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val canToggleRepeatFlow: StateFlow<Boolean> = _playback
        .map { it.canToggleRepeatContext || it.canToggleRepeatTrack }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val shuffleModeFlow: StateFlow<String> = _playback
        .map { it.shuffleMode }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, "off")
    val isShufflingFlow: StateFlow<Boolean> = _playback
        .map { it.isShuffling }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val repeatModeFlow: StateFlow<String> = _playback
        .map { it.repeatMode }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, "off")
    val positionFlow: StateFlow<Long> = _playback
        .map { it.positionMs }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0L)
    private val positionInterpolator = PositionInterpolator(
        scope = viewModelScope,
        playback = _playback,
        isStreaming = isStreaming,
        getExoPositionMs = { MusicPlaybackService.instance?.getCurrentPosition() },
        reportPosition = { pos -> if (!engineOwnsPlayback) player?.reportPosition(pos, _playback.value.isPaused) }
    )
    private var commandJob: Job? = null
    private var userPlayJob: Job? = null  // Cancel an in-flight user-initiated play when another track is tapped

    // Home feed moved to HomeViewModel.

    // Search state was extracted into SearchViewModel — see viewmodel/SearchViewModel.kt

    // Library list + pagination moved to LibraryViewModel. followArtist/savePlaylist and the
    // add-to-playlist picker stay here (snackbar + non-composable callers).

    // Queue
    // internal so tests can seed a queue without a live PlayerConnect, same reason as _playback.
    @Suppress("VariableNaming")
    internal val _queue = MutableStateFlow<List<TrackInfo>>(emptyList())
    val queue: StateFlow<List<TrackInfo>> = _queue

    /** How many leading entries of [queue] the user queued, so the sheet can break the two apart. */
    @Suppress("VariableNaming")
    internal val _queuedCount = MutableStateFlow(0)
    val queuedCount: StateFlow<Int> = _queuedCount

    private val _queueSheetVisible = MutableStateFlow(false)
    val queueSheetVisible: StateFlow<Boolean> = _queueSheetVisible
    // Next track info (always available from WebSocket state for mini player swipe)
    val nextTrackPreview = MutableStateFlow<TrackInfo?>(null)
    val secondNextTrackPreview = MutableStateFlow<TrackInfo?>(null)
    val prevTrackPreview = MutableStateFlow<TrackInfo?>(null)

    // Detail state + openers live in DetailViewModel; PlaybackViewModel's deep-link/playback bridges
    // reach them through DetailRoutes.

    // Devices
    private val _devices = MutableStateFlow<List<DeviceInfo>>(emptyList())
    val devices: StateFlow<List<DeviceInfo>> = _devices
    val showDevices = MutableStateFlow(false)
    val activeDeviceName = MutableStateFlow<String?>(null)

    /** Why the last device switch did not happen; the devices sheet shows it and stays open. */
    val transferError = MutableStateFlow<UiMessage?>(null)
    val ourDeviceId: String? get() = player?.ourDeviceId()

    /** The cluster names this phone under its plain id or a hobs_ prefixed copy of it. */
    fun isOurDevice(deviceId: String): Boolean {
        val ours = ourDeviceId ?: return false
        return deviceId == ours || deviceId == "hobs_$ours"
    }

    // Playing context (e.g. "Album • Abbey Road" or "Playlist • Chill Vibes")
    /** [canEditItems] gates the playlist-only actions on the player, such as removing the playing track (#851). */
    data class PlayingContext(val type: String, val name: String, val uri: String? = null, val canEditItems: Boolean = false)
    val playingContext = MutableStateFlow<PlayingContext?>(null)

    init {
        viewModelScope.launch { playingContext.collect { it?.uri?.let(RecentPlays::contextPlayed) } }
        viewModelScope.launch { isOffline.collect(NetworkState::setOfflineMode) }
    }

    /** The offline engine's side of this model: the state mirror, the network watch, the takeover (#789, #792). */
    internal val offline = OfflineController(
        viewModelScope,
        object : OfflineController.Hooks {
            override val playback get() = _playback
            override val queue get() = _queue
            override val queuedCount get() = _queuedCount
            override val nextPreview get() = nextTrackPreview
            override val prevPreview get() = prevTrackPreview
            override val isOffline get() = this@PlaybackViewModel.isOffline
            override val engineOwnsPlayback get() = this@PlaybackViewModel.engineOwnsPlayback

            // A start can fail after the session loaded, with no player to come back to: that one starts again.
            override fun hasSession() = session != null && player != null
            override fun playingContextUri() = playingContext.value?.uri
            override fun trackChanged(track: TrackInfo) {
                commitStream(track.uri, AudioSourceResolver.LOCAL_PROVIDER)
                ThemeController.updateFromArt(track.albumArt)
                // No server state offline to name the context, but the downloads know the list's name.
                val contextUri = OfflinePlayer.state.value?.contextUri
                playingContext.value = Downloads.groups().find { it.uri == contextUri }?.let {
                    PlayingContext(it.type.replaceFirstChar(Char::uppercase), it.name, it.uri)
                }
                canvas.fetch(track.uri)
            }
            override fun setTickerRunning(running: Boolean) = if (running) startPositionTicker() else stopPositionTicker()
            override fun startSession() = restartSessionFromSavedCookies()
            override suspend fun awaitDevice(timeoutMs: Long, dealer: Boolean) =
                SessionHolder.awaitPlayer(timeoutMs)?.let { player -> !dealer || player.awaitDealer() } == true
            override suspend fun currentPositionMs() = withContext(Dispatchers.Main) {
                MusicPlaybackService.instance?.getCurrentPosition() ?: _playback.value.positionMs
            }
            override suspend fun handBackToConnect(track: TrackInfo, contextUri: String?, positionMs: Long, paused: Boolean) =
                this@PlaybackViewModel.handBackToConnect(track, contextUri, positionMs, paused)
            override suspend fun reportToConnect(positionMs: Long, paused: Boolean) {
                val pc = player ?: return
                try {
                    pc.localSeek(positionMs)
                    if (paused) pc.localPause(positionMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LokiLogger.w(TAG, "Reporting ${positionMs}ms after the outage failed: ${e.message}")
                }
            }
            override fun showMessage(id: Int) { _errorMessage.tryEmit(UiMessage(id)) }
        },
    )
    private var lastContextUri: String? = null

    // (is_active_device, has_active_device) at the last device-indicator update. The two booleans
    // fully determine which indicator branch runs, so re-running (and its loadDevices() network call)
    // is only needed when they change — not on every onState push (~5/track).
    private var lastDeviceIndicatorKey: Pair<Boolean, String?>? = null

    // True while some OTHER Connect device holds playback. Written from the state handler on every
    // push, read by the transport commands: the local* state reports below describe THIS device, so
    // they're meaningless when the active device is someone else's — those cases need a real command.
    @Volatile private var foreignDeviceActive = false

    private val playlistNameCache = mutableMapOf<String, String>()
    private val contextNameCache = mutableMapOf<String, String>()

    /** Playlists the signed-in user may edit, learned from the same lookup that names them. */
    private val playlistEditableCache = mutableMapOf<String, Boolean>()

    // Loading (detail loading moved to DetailViewModel.isLoading)
    val isStreamLoading = MutableStateFlow(false)

    // Failures the user should know about, shown as a system toast. Successful actions stay silent:
    // the like button filling in or the track appearing in the queue is its own confirmation.
    // Carries a string resource, not a resolved String — the ViewModel has no Context, and resolving
    // in the UI is what makes the message follow the picked app language.
    /** Post a one-line message to the app's snackbar; the only feedback a background action has. */
    internal fun emitMessage(@StringRes id: Int) { _errorMessage.tryEmit(UiMessage(id)) }

    private val _errorMessage = AppMessages.sink
    val errorMessage: kotlinx.coroutines.flow.SharedFlow<UiMessage> = AppMessages.flow

    // Like state
    val currentTrackLiked = MutableStateFlow(false)
    private val lastLikeCheckUri = AtomicReference<String?>(null)

    // Dynamic theme palette moved to ThemeController; PlaybackViewModel feeds it art via updateFromArt.

    // Audio output device (Bluetooth, speaker, wired)
    val audioOutputName = MutableStateFlow<String?>(null)
    val audioOutputType = MutableStateFlow("speaker") // "speaker", "bluetooth", "wired", "usb"

    // Persisted user settings moved to AppSettings. canvasUrl stays here: it's the current track's
    // video URL (playback-derived), while the on/off toggle is AppSettings.canvasEnabled.
    private val canvas = CanvasLoader(viewModelScope)
    val canvasUrl = canvas.url

    // Lyrics content moved to LyricsViewModel; this VM only navigates to the overlay (openLyrics).


    // Single-flight guard for onAuthLost recovery so a run of anonymous-token blips can't spawn
    // overlapping re-inits. Reset when initialization reaches a terminal state (success / give-up /
    // surfaced sign-in).
    @Volatile private var authRecovering = false

    /**
     * Handle a genuinely-lost session: try to silently re-authenticate from the stored cookies, and
     * only prompt for a fresh sign-in if there are none. Spfy sometimes hands back a transient
     * anonymous token for a still-valid cookie, so a re-init usually recovers without the user ever
     * seeing the "connection lost" prompt. [initialize] carries its own bounded rate-limit retry, so
     * a truly dead cookie still lands on the sign-in gate after those attempts are exhausted.
     */
    /** The app started offline and the network is back: the launch path again, from the saved cookies. */
    private fun restartSessionFromSavedCookies() {
        val ctx = MusicPlaybackService.instance as? android.content.Context ?: return
        val cookies = ch.snepilatch.app.logic.shared.loadCookies(ctx) ?: return
        LokiLogger.i(TAG, "Network back after an offline start, bringing the session up")
        initJob = null
        initialize(cookies)
    }

    /**
     * Connect adopts what the offline engine was playing: a play command for [track] in
     * [contextUri], which makes this phone the player with a fresh state machine, then the real
     * position and pause state reported through the local transport. The audio is already running;
     * the echo's resolve finds the stream committed and leaves it alone (#793).
     */
    internal suspend fun handBackToConnect(track: TrackInfo, contextUri: String?, positionMs: Long, paused: Boolean) {
        val pc = player ?: return
        try {
            pc.playTrack(track.uri, contextUri)
            pc.localSeek(positionMs)
            if (paused) pc.localPause(positionMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LokiLogger.e(TAG, "Handing ${track.uri} back to Connect failed", e)
        }
    }

    private fun recoverAuthOrPromptLogin() {
        if (authRecovering) return
        authRecovering = true
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = MusicPlaybackService.instance as? android.content.Context
            val savedCookies = ctx?.let { ch.snepilatch.app.logic.shared.loadCookies(it) }
            if (savedCookies == null) {
                surfaceAuthLost()
            } else {
                LokiLogger.i(TAG, "Auth recovery: re-initializing session from saved cookies")
                // Deliberately replacing the current session, so drop the in-flight guard first,
                // otherwise initialize() waits on the job this is recovering from.
                initJob = null
                initialize(savedCookies)
            }
        }
    }

    /** Terminal "you must sign in again" state — the notification + now-playing error + loading gate. */
    private fun surfaceAuthLost() {
        authRecovering = false
        initError.value = UiMessage(R.string.auth_lost)
        isInitialized.value = false
        MusicPlaybackService.instance?.showError(
            R.string.notif_connection_lost_title,
            R.string.notif_connection_lost_text
        )
    }

    /** [_account] is ViewModel state, not holder state, so an adopting ViewModel has to refetch it. */
    /**
     * Not a startup gate. The reference client fetches the profile as a query and renders around it,
     * which is why its avatar is briefly blank on a cold load. Waiting for it cost 302ms of loading
     * screen for data only the avatar and the account tab need.
     */
    private fun loadAccountInBackground(sess: Session) {
        initScope.launch {
            try { loadAccount(sess) } catch (e: Exception) { LokiLogger.e(TAG, "Profile load failed", e) }
        }
    }

    private suspend fun loadAccount(sess: Session) = coroutineScope {
        val userApi = User(sess)
        val me = userApi.getCurrentUser()
        // Without an answer this comes back blank rather than failing, and must not replace who is shown.
        if (me.username.isBlank()) return@coroutineScope
        username = me.username
        SessionHolder.username = me.username
        // Only getCurrentUser has to come first, because the other two need the username. Those two
        // do not depend on each other, so they go together.
        val premium = async { userApi.hasPremium() }
        // Get public profile (display name + avatar) from user-profile-view API
        val profile = async { userApi.getProfile(username) }
        val isPremium = premium.await()
        val pubProfile = profile.await()
        val displayName = pubProfile.displayName.ifEmpty { username }
        val imageUrl = pubProfile.imageUrl
        LokiLogger.i(TAG, "Profile: display=$displayName, user=$username, image=${imageUrl?.take(40)}")
        _account.value = AccountInfo(
            username = username,
            displayName = displayName,
            isPremium = isPremium,
            profileImageUrl = imageUrl,
            userId = username,
            followers = pubProfile.followers, following = pubProfile.following,
            playlistCount = pubProfile.publicPlaylists
        )
        AccountStore.rememberInfo(_account.value)
        LokiLogger.i(TAG, "User: $username ($displayName), premium: $isPremium")
        // Remember this account so the account tab can switch back to it (#847). The cookies come
        // from the live session, not from what initialize was handed, so a refreshed sp_dc is kept.
        val cookies = runCatching { sess.snapshot().cookies }.getOrNull()
        if (!cookies.isNullOrEmpty()) AccountStore.remember(SavedAccount(username, displayName, imageUrl, cookies))
    }

    /** Rewire this ViewModel to a session that is already live, without touching the network path. */
    internal fun adoptRunningSession() {
        val pc = SessionHolder.player ?: return
        LokiLogger.i(TAG, "Adopting the running session, device: ${pc.ourDeviceId()}")
        username = SessionHolder.username
        wirePlayerConnectCallbacks(pc)
        wireServiceControls()
        isInitialized.value = true
        MusicPlaybackService.instance?.clearError()
        launchWithSession("adoptAccount") { sess -> loadAccount(sess) }
        launchWithPlayer("adoptState") { p -> p.getState()?.let { updatePlaybackFromState(it) } }
    }

    /** Re-reads the account after the profile changed, such as a new picture (#840). */
    fun refreshAccount() = launchWithSession("refreshAccount") { sess -> loadAccount(sess) }

    /** Disconnects the running player, closes its connections and drops the holder, so the next init starts from nothing. */
    private fun tearDownSession() {
        recovery?.second?.cancel()
        JamHolder.clear()
        SessionHolder.player?.let {
            try { kotlinx.coroutines.runBlocking { it.disconnect() } } catch (_: Exception) {}
        }
        try { SessionHolder.session?.getHttpClient()?.close() } catch (_: Exception) {}
        SessionHolder.clear()
    }

    /**
     * Everything an account owns goes away (#847): the audio, the stream, the shown state, the
     * account and the session with its device registration. Off the main thread, since the
     * deregistration is a network call. What is left is a signed-out app waiting for [initialize].
     */
    internal suspend fun shutDownSession() = withContext(Dispatchers.IO) {
        initJob?.cancel(); initJob = null
        recovery?.second?.cancel()
        withContext(Dispatchers.Main) { MusicPlaybackService.instance?.stop() }
        clearStream(); stopPositionTicker()
        _playback.value = PlaybackUiState(); playingContext.value = null; _account.value = AccountInfo()
        isInitialized.value = false; initError.value = null; username = ""
        tearDownSession()
    }

    /**
     * Issue #733: the session asks spfy for its language once, when it is created, so a new app
     * language rebuilds the session from the saved cookies after the setting has changed.
     */
    fun setAppLanguage(language: String, context: Context) {
        AppSettings.setAppLanguage(language, context)
        val cookies = ch.snepilatch.app.logic.shared.loadCookies(context) ?: return
        initJob = null
        tearDownSession()
        initialize(cookies)
    }

    fun initialize(cookies: Map<String, String>) {
        startInfiniPlayRepeatGuard()

        // A recreated Activity gets a fresh ViewModel, but not a fresh session: the holder is
        // process-scoped and still live. Rewire to it rather than tearing it down and paying for the
        // whole network init again.
        if (SessionHolder.isReady) {
            adoptRunningSession()
            return
        }

        // An init started by a ViewModel that has since died is still running. Wait for it — clearing
        // the holder here is what turned a slow init into an app that never got past "connecting".
        initJob?.takeIf { it.isActive }?.let { running ->
            LokiLogger.i(TAG, "Init already in flight, waiting for it instead of restarting")
            viewModelScope.launch {
                running.join()
                if (SessionHolder.isReady) adoptRunningSession()
            }
            return
        }

        tearDownSession()
        // Who this is shows at once, and stays when the network never answers.
        AccountStore.infoFor(cookies)?.let { _account.value = it }
        // And what it last played, so the mini player is there before the player registers.
        _playback.value = StartupCache.restore(cookies, _playback.value)
        LokiLogger.i(
            TAG,
            "Session language: ${AppSettings.effectiveLanguage()} " +
                "(setting=${AppSettings.appLanguage.value}, device=${java.util.Locale.getDefault()})",
        )
        initJob = initScope.launch {
            try {
                val sess = Session(SessionConfig(
                    identifier = "kotify-android",
                    language = AppSettings.effectiveLanguage(),
                    initialCookies = cookies,
                    // What Chrome on an Android phone presents with "Desktop site" on: the browser this
                    // phone's Widevine CDM belongs to, registered as the ordinary web player.
                    deviceProfile = kotify.config.DeviceProfile.CHROME_ANDROID_DESKTOP
                ))
                SessionResume.track(sess)
                sess.load(SessionResume.forCookies(cookies))

                // KotifyClient now fires this ONLY when the login is genuinely dead (Spfy handed
                // back an anonymous token — an expired/revoked sp_dc). Transient dealer/network trouble
                // retries forever inside KotifyClient and never lands here. But Spfy occasionally
                // returns a transient anonymous token even for a live cookie, so instead of dead-ending
                // the user we first try to silently re-authenticate from the stored cookies; only when
                // that's impossible (no saved cookies) do we surface the sign-in prompt.
                sess.onAuthLost = {
                    LokiLogger.e(TAG, "Session auth lost (onAuthLost) — attempting silent recovery")
                    recoverAuthOrPromptLogin()
                }
                session = sess
                val sp = SpfyPlayback(sess)
                spfyPlayback = sp
                cdnResolver = spfyResolver(sp)
                // The last track loads now, not once Connect is up: a tap that early finds it ready.
                warmUp()
                LokiLogger.i(TAG, "Session loaded")

                // Home and library load themselves from HomeViewModel.init / LibraryViewModel.init.

                isInitialized.value = true
                SessionHolder.generation.value++
                initRetryCount = 0
                authRecovering = false
                loadAccountInBackground(sess)
                // Session is healthy again — dismiss any lingering "connection lost" alert.
                MusicPlaybackService.instance?.clearError()

                // Disconnect any existing player before creating a new one
                // This prevents duplicate device registrations
                player?.let { oldPlayer ->
                    LokiLogger.i(TAG, "Disconnecting old player before creating new one")
                    try { oldPlayer.disconnect() } catch (_: Exception) {}
                    player = null
                }

                val phoneName = android.os.Build.MODEL
                val pc = PlayerConnect(sess, deviceName = phoneName)

                // Same device id as last launch, so this registration replaces the one the previous
                // process could not remove when it was killed (see AppSettings.persistedDeviceId).
                pc.setPersistedDeviceId(AppSettings.persistedDeviceId())
                // Before ready(): the registration's own current-session fetch is the first update.
                pc.onJamUpdate { JamHolder.apply(it, pc.jamShareToken) }
                // Registration reports this as the phone's volume. Unset, it said full volume, so the
                // first move of another client's slider jumped the phone to wherever the slider went.
                MusicPlaybackService.instance?.let { pc.deviceVolume = (PhoneVolume.fraction(it) * 65535).toInt() }
                pc.ready()
                // Assigning through the property setter publishes the player to
                // SessionHolder — session/spfyPlayback/cdnResolver are already
                // live there from the initialization block above.
                player = pc
                // Handed the client so it hears the dealer's playlist-changed signal itself; a store
                // nobody wired up is a cache that never expires.
                SessionHolder.playlistStore = kotify.api.playlist.PlaylistStore(sess, pc)
                LokiLogger.i(TAG, "Player ready, device: ${pc.ourDeviceId()}")
                loadDevices()

                // No background token-refresh loop: KotifyClient provisions tokens proactively before
                // every request (access token refreshed before expiry, client token on its
                // refresh_after_seconds) and on dealer reconnect, so manual refresh here is redundant.

                wirePlayerConnectCallbacks(pc)
                wireServiceControls()

                // Initial state
                val state = pc.getState()
                if (state != null) {
                    updatePlaybackFromState(state)
                    // Only resolve and play if our device is active and Spfy is actually playing.
                    // Idle preload is intentionally NOT done — pressing play sends resume to
                    // Spfy, which pushes the file_id via the WS state machine, and
                    // resolveAndPlay then loads ExoPlayer with the right CDN URL.
                    afterFirstState(state)
                }
            } catch (e: CancellationException) {
                // Not a failure and not ours to report: swallowing it surfaced a torn-down scope as
                // "Init failed: Job was cancelled", which reads as a network fault and is not one.
                throw e
            } catch (e: Exception) {
                LokiLogger.e(TAG, "Init failed", e)
                val msg = e.message ?: "Unknown error"
                // The service may not be up yet at a cold start; its context is known from when it was asked for.
                val ctx = serviceContext ?: MusicPlaybackService.instance
                val noRoute = ctx != null && !hasInternet(ctx)
                if (startsOffline(e, noRoute, Downloads.rows.value.isNotEmpty())) {
                    LokiLogger.w(TAG, "Start failed (no route: $noRoute), opening on the downloads and trying again behind them")
                    isOffline.value = true
                    isInitialized.value = true
                    // Nothing else would: the network callback only speaks when the route changes.
                    offline.onStartFailed()
                    return@launch
                }
                // Spfy's own outage (#940): its "Page not available" page or a 5xx. Said as such, not shown as
                // the page's HTML, and not retried: the user tries again later.
                if ((e as? kotify.http.HttpException)?.isServiceDown == true) {
                    LokiLogger.w(TAG, "Spfy is down (HTTP ${e.code}), asking the user to try again later")
                    initError.value = UiMessage(R.string.service_down)
                    return@launch
                }
                if (isTokenRefusal(msg)) {
                    initRetryCount++
                    if (initRetryCount > 5) {
                        LokiLogger.e(TAG, "Rate limited — 5 retries exhausted, giving up")
                        initError.value = UiMessage(R.string.connect_failed)
                        rateLimitCooldown.value = false
                        authRecovering = false
                        return@launch
                    }
                    val cooldownSecs = 20 * initRetryCount // 20s, 40s, 60s...
                    LokiLogger.w(TAG, "Rate limited, attempt $initRetryCount/5, cooling down ${cooldownSecs}s...")
                    initError.value = UiMessage(R.string.rate_limited, listOf(initRetryCount))
                    rateLimitCooldown.value = true
                    for (i in cooldownSecs downTo 1) {
                        cooldownSeconds.value = i
                        delay(1000)
                    }
                    rateLimitCooldown.value = false
                    cooldownSeconds.value = 0
                    initError.value = null
                    // Retry after cooldown
                    try {
                        val ctx = MusicPlaybackService.instance as? android.content.Context ?: return@launch
                        val savedCookies = ch.snepilatch.app.logic.shared.loadCookies(ctx)
                        if (savedCookies != null) {
                            initJob = null
                            initialize(savedCookies)
                        } else {
                            needsLogin.value = true
                        }
                    } catch (_: Exception) {
                        needsLogin.value = true
                    }
                } else {
                    initError.value = UiMessage(raw = msg)
                }
            }
        }
    }

    /**
     * A remote controller seeked the current track (KotifyClient surfaced the inbound `seek_to`
     * command). Seek ExoPlayer to the exact target — the web player's only seek path, replacing the
     * old position-diffing heuristic. Only act when we're the streaming device. Public for the rig.
     *
     * A legitimate seek is always within the current track. A stale cloud snapshot can produce a
     * wildly out-of-range target (e.g. 23 min into a 3-min song); applying it would seek ExoPlayer
     * past the end and instantly kill the track. The web player never hits this — the media element
     * clamps currentTime to [0, duration] — so we ignore any target outside the known duration.
     */
    /**
     * The state machine announced the current track's audio file id, with the track it belongs to.
     * Ads never emit one, so this also proves any ad is over. Internal for unit tests.
     */
    internal fun handlePlaybackId(fileId: String, uri: String?) {
        LokiLogger.i(TAG, "Got file ID from state machine: $fileId (${uri ?: "uri unknown"})")
        latestFileId = fileId
        latestFileUri = uri
        // A tap is waiting on exactly this.
        tapFileId?.let { pending ->
            if (!pending.isCompleted && (uri == null || uri == tapUri)) pending.complete(fileId)
        }
        // The post-ad state (which clears isAd and moves currentStreamUri) lands over a second later,
        // so without this an armed watchdog still sees "stuck on the ad" and forces a redundant
        // advance, skipping the track that is just starting.
        leaveAdContext()
        // Cold-start: complete the deferred so coldStartPlay can proceed
        // with resolving the CDN URL and loading ExoPlayer.
        val deferred = coldStartFileId
        if (coldStartPending && deferred != null && !deferred.isCompleted) deferred.complete(fileId)
    }

    /**
     * An ad became current: play a local silent clip so the MediaSession stays alive and show the
     * skipping placeholder. Bumping [adEpoch] supersedes any watchdog armed for a previous ad.
     * Internal for unit tests.
     */
    internal fun handleAd(durationMs: Long) {
        leaveAdContext() // a new ad supersedes any watchdog armed for the previous one
        adSkipStartTs = System.currentTimeMillis()
        LokiLogger.i(TAG, "[AdTiming] onAd received (clip=${durationMs}ms) — T0")
        LokiLogger.i(TAG, "Ad — skipping with local silent clip (~${durationMs}ms)")
        _playback.value = _playback.value.copy(isAd = true, isPlaying = true, isPaused = false)
        viewModelScope.launch(Dispatchers.Main) {
            MusicPlaybackService.instance?.playSilentAd()
        }
    }

    internal fun handleRemoteSeek(positionMs: Long) {
        if (!isStreaming.value) return
        val duration = _playback.value.durationMs
        if (positionMs < 0 || (duration > 0 && positionMs > duration + SEEK_BOUNDS_TOLERANCE_MS)) {
            LokiLogger.w(TAG, "Ignoring out-of-range remote seek -> ${positionMs}ms (duration=${duration}ms)")
            return
        }
        LokiLogger.i(TAG, "Remote seek -> ${positionMs}ms")
        MusicPlaybackService.instance?.syncSeek(positionMs)
        _playback.value = _playback.value.copy(positionMs = positionMs)
    }

    /**
     * Attach the ViewModel's reactions to a freshly created PlayerConnect.
     *
     * These callbacks are what keeps the UI in sync with whatever Spfy is
     * doing on the account — track changes, pauses from other devices,
     * WebSocket reconnects, and file-id pushes that feed the cold-start
     * protocol.
     */
    private fun wirePlayerConnectCallbacks(pc: PlayerConnect) {
        pc.onPlaybackId { fileId, uri -> handlePlaybackId(fileId, uri) }

        pc.onExternalUrl { url, uri, name ->
            // External/RSS episode: no Spfy file id, no Widevine — just a direct https audio url.
            // Cache it by episode uri so resolveAndPlayEpisode can stream it straight when the echo lands
            // (onExternalUrl and onTrackChange race, exactly like onPlaybackId does).
            LokiLogger.i(TAG, "External/RSS episode audio for ${uri ?: name}: ${url.take(80)}")
            if (uri != null) externalUrlByUri[uri] = url
        }

        pc.onNextPlaybackId { fileId, uri, name ->
            // Whenever Spfy is in the order, so a fallback to it after a file source starts as fast (#1132).
            if (AppSettings.SOURCE_SPFY !in AppSettings.sourceOrder.value) return@onNextPlaybackId
            // Deduplicate — don't re-resolve if we already have this file ID cached
            if (fileId == nextCdnFileId && nextCdnUrl != null) return@onNextPlaybackId
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val resolver = cdnResolver ?: return@launch
                    // Double-check after coroutine dispatch
                    if (fileId == nextCdnFileId && nextCdnUrl != null) return@launch
                    LokiLogger.d(TAG, "Pre-resolving next Spfy CDN: $name ($fileId)")
                    val stream = resolver.resolveForFileId(fileId)
                    // Cache only — DRM items can't be pre-queued because each
                    // needs its own Widevine license session.
                    nextCdnUrl = stream.cdnUrl
                    nextCdnFileId = fileId
                    isNextReady.value = true
                    LokiLogger.i(TAG, "Next Spfy CDN pre-resolved: $name")
                } catch (e: Exception) {
                    LokiLogger.d(TAG, "Pre-resolve next CDN failed: ${e.message}")
                }
            }
        }

        pc.onAd { durationMs -> handleAd(durationMs) }

        pc.onSeek { positionMs -> handleRemoteSeek(positionMs) }

        // Another device set this phone's volume (0..65535); the library has already acked it.
        pc.onVolume { volume, _ -> setVolume(volume / 65535.0, MusicPlaybackService.instance) }

        // The library publishes the queue only when its revision actually changed, so this is told
        // about a new queue rather than re-deriving one from every position update.
        pc.onQueue { view ->
            val sess = session ?: return@onQueue
            viewModelScope.launch {
                try {
                    // Metadata only while someone is looking. A queue nobody has open costs nothing.
                    applyQueue(view, if (queueSheetVisible.value) Song(sess) else null)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LokiLogger.e(TAG, "onQueue", e)
                }
            }
        }

        // A remote-only relay guest shows the host's playback (RelayRemoteView), not this account's own.
        pc.onState { state ->
            if (engineOwnsPlayback || RelayJam.remoteOnly) return@onState
            val delta = if (lastCommandTs > 0) System.currentTimeMillis() - lastCommandTs else -1
            LokiLogger.i(TAG, "[Timing] WS onState arrived (${delta}ms after CMD '$lastCommandName')")
            viewModelScope.launch { updatePlaybackFromState(state) }
        }

        pc.onTrackChange { event -> if (!engineOwnsPlayback && !RelayJam.remoteOnly) handleTrackChange(event) }

        pc.onPlay { state -> if (!engineOwnsPlayback && !RelayJam.remoteOnly) handleRemotePlay(state.position_as_of_timestamp) }

        pc.onPause { state -> if (!engineOwnsPlayback && !RelayJam.remoteOnly) handleRemotePause(state.position_as_of_timestamp) }

        pc.onReconnected {
            offline.onDealerReconnected()
            viewModelScope.launch(Dispatchers.IO) { resyncAfterReconnect(pc) }
        }
    }

    /**
     * A track change from the client. While streaming it loads the next track; while idle it is a
     * passive push, except a state machine change that hands playback to this phone (#787).
     */
    private fun handleTrackChange(event: TrackChangeEvent) {
        val delta = if (lastCommandTs > 0) System.currentTimeMillis() - lastCommandTs else -1
        LokiLogger.i(TAG, "[Timing] WS onTrackChange arrived (${delta}ms after CMD '$lastCommandName') -> ${event.current?.uri} fileId=${event.currentFileId}")
        if (adSkipStartTs > 0 && event.current?.uri?.startsWith("spotify:ad:") == false) {
            LokiLogger.i(TAG, "[AdTiming] post-ad onTrackChange -> real track (+${System.currentTimeMillis() - adSkipStartTs}ms from T0)")
        }
        // Set latestFileId from cluster state so resolveAndPlay doesn't wait for onPlaybackId
        if (event.currentFileId != null) {
            latestFileId = event.currentFileId
            latestFileUri = event.current?.uri
        }
        // Only auto-resolve when we're already streaming (legit track changes
        // during active playback), OR when the user just tapped a track to
        // play (pendingUserPlay). Otherwise the very first WS push on init
        // runs a futile CDN resolve, eats retries on the fallback path, AND
        // resets _playback.value.positionMs to 0 — clobbering the saved
        // snapshot position. The one-shot pendingUserPlay flag distinguishes
        // a user-initiated play from a passive idle push.
        // We already started this one from the tap, so the echo is only confirmation. Loading it
        // again would cancel the in-flight resolve and start over, which is the delay we removed.
        if (event.current?.uri != null && event.current?.uri == earlyLoadedUri) {
            earlyLoadedUri = null
            LokiLogger.i(TAG, "[QueueTap] echo for a track already started, not loading it twice")
            return
        }
        // A pending tap only pulls the audio here while this phone is the one playing (#1152).
        val userPlay = pendingUserPlay && !controlsRemotePlayback()
        pendingUserPlay = false
        if (!isStreaming.value && !userPlay) {
            // A state machine pushed to this phone means the server has it playing, the way the
            // web player creates a fresh context and plays it on every replace_state: another
            // device handed playback over mid-track, paused or not. The client's engine already runs
            // from the handed-over position, so the audio is loaded there too. The cold start's own
            // transfer produces one of these as well and is already loading it (#787).
            if (event.source == TrackChangeSource.STATE_MACHINE && !coldStartPending) {
                LokiLogger.i(TAG, "[HandBack] state machine for this phone at ${event.positionMs}ms paused=${event.paused} -> ${event.current?.uri}")
                cancelRecoveryOfAnotherTrack(event.current?.uri)
                resolveJob?.cancel()
                resolveJob = viewModelScope.launch(Dispatchers.IO) { takeOverHandedPlayback(event) }
                return
            }
            LokiLogger.d(TAG, "Skipping resolveAndPlay: not streaming (idle WS push)")
            return
        }
        cancelRecoveryOfAnotherTrack(event.current?.uri)
        resolveJob?.cancel()
        resolveJob = viewModelScope.launch(Dispatchers.IO) {
            resolveAndPlay(event)
            if (queueSheetVisible.value) refreshQueue()
        }
    }

    /** Only a load of another track replaces the recovery; the same track's event is no reason to stop it. */
    private fun cancelRecoveryOfAnotherTrack(uri: String?) = recovery?.takeIf { it.first != uri }?.second?.cancel()

    /**
     * Re-establish state after the dealer WebSocket reconnects: pull the live state, refresh devices,
     * resume if we were playing, and re-fire any advance the disconnect interrupted so playback
     * self-heals after a network handover. Mirrors the web player resuming once the transport
     * re-registers.
     */
    private suspend fun resyncAfterReconnect(pc: PlayerConnect) {
        val wasPlaying = withContext(Dispatchers.Main) {
            MusicPlaybackService.instance?.isPlaying() == true
        }
        LokiLogger.i(TAG, "WebSocket reconnected, re-syncing state (wasPlaying=$wasPlaying)")
        if (wasPlaying) suppressRemotePause = true
        try {
            pc.getState()?.let { updatePlaybackFromState(it) }
            loadDevices()
            if (wasPlaying) fallbackResume()
            retryPendingAdvance()  // self-heal an advance the disconnect interrupted
        } catch (e: CancellationException) {
            // Cancelled by a newer call, not failed.
            throw e
        } catch (e: Exception) {
            LokiLogger.e(TAG, "Failed to re-sync after reconnect", e)
        } finally {
            suppressRemotePause = false
        }
    }

    /**
     * Handle a remote "play" event from Spfy Connect (lockscreen, browser,
     * other device). Public for unit tests so they can fire the event without
     * needing a real PlayerConnect.
     */
    internal fun handleRemotePlay(positionMs: Long) {
        // Listening along to a jam: the engine follows the jam's play itself, from its own audio.
        if (JamListenAlong.active.value) return
        // Another device playing is no reason to start the track preloaded here.
        if (!isStreaming.value && !preload.holds) {
            LokiLogger.i(TAG, "Spfy: play at ${positionMs}ms")
            MusicPlaybackService.instance?.syncPlay(positionMs)
        } else if (isStreaming.value && _playback.value.isPaused) {
            LokiLogger.i(TAG, "Remote play while streaming: resuming ExoPlayer")
            MusicPlaybackService.instance?.syncPlay(_playback.value.positionMs)
            _playback.value = _playback.value.copy(isPlaying = true, isPaused = false)
            startPositionTicker()
        }
    }

    /**
     * Handle a remote "pause" event from Spfy Connect. Public for unit tests.
     */
    internal fun handleRemotePause(positionMs: Long) {
        if (suppressRemotePause) {
            LokiLogger.d(TAG, "Spfy: pause suppressed (reconnecting)")
            return
        }
        if (JamListenAlong.active.value) return
        if (!isStreaming.value) {
            LokiLogger.i(TAG, "Spfy: pause at ${positionMs}ms")
            MusicPlaybackService.instance?.syncPause()
        } else {
            LokiLogger.i(TAG, "Remote pause while streaming: pausing ExoPlayer")
            MusicPlaybackService.instance?.syncPause()
            _playback.value = _playback.value.copy(isPlaying = false, isPaused = true)
            stopPositionTicker()
        }
    }

    /**
     * An end-of-track advance threw. The web player never tears the session down on a recoverable
     * transport error (a Wi-Fi/cell handover that times the request out) — it keeps the session,
     * reconnects the dealer, and resumes. We mirror that: keep the stream alive, show paused, and arm
     * [advancePendingReconnect] so [onReconnected] re-fires the advance once the dealer is back. Only a
     * genuinely lost session (no PlayerConnect) falls through to a hard stop. Public for the test rig.
     */
    internal fun handleAdvanceFailure(e: Throwable) {
        if (player != null) {
            LokiLogger.w(TAG, "End-of-track advance failed (likely transport drop: ${e.message}) — arming retry on reconnect")
            advancePendingReconnect = true
            _playback.value = _playback.value.copy(isPlaying = false, isPaused = true)
            stopPositionTicker()
            return
        }
        LokiLogger.e(TAG, "playbackEnded advance failed with no player, stopping", e)
        clearStream()
        _playback.value = _playback.value.copy(isPlaying = false, isPaused = true)
        stopPositionTicker()
    }

    /**
     * After the dealer reconnects, re-fire an advance that the disconnect interrupted (mirrors the web
     * player resuming its queue once the transport re-registers). No-op unless one is pending. Public
     * for the test rig.
     */
    internal suspend fun retryPendingAdvance() {
        if (!advancePendingReconnect) return
        advancePendingReconnect = false
        LokiLogger.i(TAG, "Reconnected — retrying the interrupted end-of-track advance")
        try {
            player?.forceAdvance()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Still no good — re-arm; the next reconnect will try again, exactly like the web player.
            LokiLogger.w(TAG, "Advance retry after reconnect failed (${e.message}) — re-arming")
            advancePendingReconnect = true
        }
    }

    /**
     * Repeat-one (loop): when the just-ended track is set to loop, replay it from 0 instead of
     * advancing. Spfy signals loop by pointing the state machine's `advance` back to the same track
     * (next == current), which the engine reports as "exhausted" — so the loop has to be driven here,
     * on ExoPlayer, where it's instant and gapless (the web player loops the same way: advance → same
     * state). Returns true if it handled the loop (caller should not advance). Public for the test rig.
     */
    internal fun maybeLoopRepeatTrack(): Boolean {
        if (_playback.value.repeatMode != "track") return false
        LokiLogger.i(TAG, "Repeat-track on — looping current track")
        MusicPlaybackService.instance?.syncPlay(0)
        _playback.value = _playback.value.copy(isPlaying = true, isPaused = false, positionMs = 0)
        startPositionTicker()
        // Re-arm KotifyClient's clock and report position 0 so Spfy keeps counting the loop.
        launchWithPlayer("repeatLoop") { it.localSeek(0) }
        return true
    }

    /**
     * A finished login always builds its own session (#847): adding a second account while the
     * first one is still live would otherwise adopt the running one and sign the same user in again.
     */
    fun onLoginComplete(cookies: Map<String, String>) {
        needsLogin.value = false; initError.value = null
        viewModelScope.launch { shutDownSession(); initialize(cookies) }
    }

    /**
     * Launch [block] on Dispatchers.IO with the current [Session] as its
     * receiver. If no session is live the launch is a no-op. Cancellation
     * propagates; all other exceptions are caught and logged against [tag]
     * so a single failed call can't crash the ViewModel.
     *
     * This replaces the boilerplate pattern of
     * `viewModelScope.launch(Dispatchers.IO) { try { val s = session ?: return@launch ... } catch ... }`
     * that appeared throughout the ViewModel.
     */
    private fun launchWithSession(
        tag: String,
        @StringRes errorMessage: Int? = null,
        @StringRes done: Int? = null,
        block: suspend (Session) -> Unit
    ): Job = launchWith(
        TAG,
        tag,
        { session },
        onFailure = { errorMessage?.let { _errorMessage.tryEmit(UiMessage(it)) } },
        block = { block(it); done?.let { id -> AppMessages.show(id) } },
    )

    /**
     * Same shape as [launchWithSession] but receives the live [PlayerConnect].
     * Used by transport commands (shuffle, repeat, volume, ...) that don't
     * need to touch the session object directly.
     */
    private fun launchWithPlayer(tag: String, block: suspend (PlayerConnect) -> Unit): Job =
        launchWith(TAG, tag, { player }, block = block)

    fun showLogin() { needsLogin.value = true }

    /** Backing out of an "add account" login: the session that is still running stays the active one (#847). */
    fun cancelLogin() { needsLogin.value = false }

    fun navigateTo(screen: Screen) = Navigator.navigateTo(screen)

    fun navigateToTab(screen: Screen) = Navigator.navigateToTab(screen)

    fun goBack(): Boolean = Navigator.goBack()

    // --- Playback ---

    // artist_uri -> resolved artist name. Artist-context autoplay is the one play origin whose cluster
    // metadata omits every artist-name key (verified live: 5 onState pushes + onTrackChange, all with
    // artistName=null, only artist_uri set), so the big player would show "Unknown". We resolve the
    // name from the URI once and reuse it for every later track from the same artist.
    private val artistNameCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val resolvingArtistUris = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * All credited artists joined for display, e.g. "Post Malone, Swae Lee". Spfy's cluster
     * metadata lists extra artists under indexed keys which KotifyClient collects into [artistNames];
     * falls back to the single [artistName] (also the show name for episodes). When a track was played
     * from an artist context, Spfy omits the name entirely and only ships [artistUri]; resolve that
     * to a name (cached, async) rather than showing "Unknown".
     */
    private fun PlayerTrack.displayArtist(): String {
        artistNames.takeIf { it.isNotEmpty() }?.let { return it.joinToString(", ") }
        artistName?.takeIf { it.isNotBlank() }?.let { return it }
        val uri = artistUri?.takeIf { it.startsWith("spotify:artist:") }
        if (uri != null) {
            artistNameCache[uri]?.let { return it }
            resolveArtistName(uri, this.uri)
        }
        return "Unknown"
    }

    /**
     * Resolve an artist name from its URI and cache it, then patch the currently-shown track so the
     * "Unknown" placeholder is replaced in place. Deduped per URI (and skipped once cached) so the
     * heavier artist-overview call fires at most once per artist. Patches only if [forTrackUri] is
     * still the track on screen, so a fast track change doesn't get another track's artist stamped on.
     */
    private fun resolveArtistName(artistUri: String, forTrackUri: String) {
        if (artistNameCache.containsKey(artistUri) || !resolvingArtistUris.add(artistUri)) return
        launchWithSession("resolveArtistName") { sess ->
            try {
                val id = artistUri.removePrefix("spotify:artist:")
                val name = Artist(sess).getArtist(id).name.takeIf { it.isNotBlank() } ?: return@launchWithSession
                artistNameCache[artistUri] = name
                withContext(Dispatchers.Main) { patchCurrentArtist(forTrackUri, name) }
            } finally {
                resolvingArtistUris.remove(artistUri)
            }
        }
    }

    /** Replace the on-screen artist with [name] if [forTrackUri] is still current and unresolved. */
    private fun patchCurrentArtist(forTrackUri: String, name: String) {
        val cur = _playback.value
        val t = cur.track ?: return
        if (t.uri != forTrackUri) return
        if (t.artist.isNotBlank() && t.artist != "Unknown") return
        _playback.value = cur.copy(track = t.copy(artist = name))
        // Mirror the resolved name onto the media-session card (both idle + streaming paths).
        val svc = MusicPlaybackService.instance
        if (isStreaming.value) {
            svc?.refreshStreamingMetadata(t.name, name)
        } else {
            svc?.setIdleMetadata(
                title = t.name, artist = name, albumArtUrl = t.albumArt, durationMs = t.durationMs, positionMs = cur.positionMs,
                playing = cur.isPlaying,
            )
        }
    }

    private suspend fun updatePlaybackFromState(state: PlayerStateData) {
        if (engineOwnsPlayback) return
        SessionHolder.playerState.value = state
        val track = state.track
        val imageUrl = normalizeSpfyImageUrl(
            track?.imageLargeUrl ?: track?.imageUrl ?: track?.imageSmallUrl
        )
        val trackInfo = if (track != null) {
            TrackInfo(
                uri = track.uri,
                uid = track.uid,
                name = track.name.ifBlank { "Unknown" },
                artist = track.displayArtist(),
                albumArt = imageUrl,
                albumName = track.albumName,
                durationMs = state.duration,
                isAutoplay = track.provider == "autoplay",
                isRecommended = track.isRecommendation,
            )
        } else null

        // When streaming locally, ExoPlayer is usually the source of truth for
        // play/pause. BUT during a remote pause transition Spfy's state push
        // can arrive BEFORE our posted `player.pause()` has actually paused
        // ExoPlayer on the main thread — so reading ExoPlayer here would still
        // see "playing" and we'd overwrite the paused state the onPause handler
        // just set. Guard against the race by treating EITHER ExoPlayer-paused
        // OR Spfy-reports-paused as "paused", never flipping back.
        // ExoPlayer-paused is playWhenReady, not isPlaying: a seek re-buffers, and a push landing in
        // that window would otherwise read the buffering as a pause that nothing ever lifts.
        val exoPlaying = if (isStreaming.value) {
            withContext(Dispatchers.Main) {
                MusicPlaybackService.instance?.playWhenReady() == true
            }
        } else false

        // A file source keeps Connect paused on purpose, so there Spfy's paused says nothing (#1140).
        val connectPaused = state.is_paused && AppSettings.preferredAudioSource.value == null && !warmHandoff
        val actuallyPlaying = if (isStreaming.value) (exoPlaying && !connectPaused) else state.isActuallyPlaying
        val actuallyPaused = if (isStreaming.value) (!exoPlaying || connectPaused) else state.is_paused

        // When streaming, the audio source of truth is ExoPlayer, not Spfy's state.
        // If Spfy's state says track B but we're still playing track A, keep showing track A.
        val stateTrackUri = track?.uri
        val isTrackMismatch = isStreaming.value && currentStreamUri != null && stateTrackUri != currentStreamUri

        // Remote seeks are applied explicitly via pc.onSeek (KotifyClient surfaces the inbound
        // connect-state seek_to command), exactly like the web player. The active local device owns
        // its clock, so while streaming the position is read straight from ExoPlayer (its currentTime)
        // and we never reconcile against the lagging cloud snapshot.
        val posMs = when {
            // A transition or a load in progress keeps the position the UI already shows: a track
            // change sets 0 itself, and a cold start loads at the saved position, which a cluster
            // frame in that window must not pull down to 0.
            isTrackMismatch || isStreamLoading.value -> _playback.value.positionMs
            isStreaming.value -> withContext(Dispatchers.Main) {
                MusicPlaybackService.instance?.getCurrentPosition()
            } ?: state.position_as_of_timestamp
            else -> {
                // Not streaming: interpolate the snapshot position only if a device is
                // actually playing right now. Spfy keeps is_playing=true even when no
                // device is active (idle state), so on init the snapshot can be hours
                // stale — interpolating against that would clamp the position to the end
                // of the track. isActuallyPlaying already accounts for has_active_device
                // and the position-vs-duration boundary, so it's the correct gate here.
                if (state.isActuallyPlaying) {
                    // The snapshot timestamp is server time, so advance it against the server clock.
                    val now = player?.serverNowMs() ?: System.currentTimeMillis()
                    state.positionAt(now).coerceAtMost(state.duration)
                } else {
                    state.position_as_of_timestamp
                }
            }
        }

        // Hold the optimistic track while the dealer is still describing the one we skipped away
        // from; without this the in-flight push reverts the UI for a frame before the real one lands.
        val optimisticHold = optimisticSkipFromUri != null &&
            stateTrackUri == optimisticSkipFromUri &&
            System.currentTimeMillis() - optimisticSkipAt < OPTIMISTIC_SKIP_WINDOW_MS
        if (!optimisticHold) optimisticSkipFromUri = null

        val pinDisplay = isTrackMismatch || optimisticHold
        val displayTrack = if (pinDisplay) _playback.value.track else trackInfo
        val displayDuration = if (pinDisplay) _playback.value.durationMs else state.duration

        stateOptions = state.shuffle_mode to state.repeat_mode
        if (optionsPending.value && stateOptions == pendingOptions) optionsPending.value = false
        smartShuffleAllowed = state.restrictions.canToggleSmartShuffle
        _playback.value = PlaybackUiState(
            track = displayTrack,
            isPlaying = actuallyPlaying,
            isPaused = actuallyPaused,
            positionMs = posMs,
            durationMs = displayDuration,
            isShuffling = if (optionsPending.value) _playback.value.isShuffling else state.is_shuffling,
            shuffleMode = if (optionsPending.value) _playback.value.shuffleMode else state.shuffle_mode,
            repeatMode = if (optionsPending.value) _playback.value.repeatMode else state.repeat_mode,
            canToggleShuffle = state.restrictions.canToggleShuffle,
            canSmartShuffle = smartShuffleAllowed && smartShuffleEligible == state.context_uri,
            canToggleRepeatContext = state.restrictions.canToggleRepeatContext,
            canToggleRepeatTrack = state.restrictions.canToggleRepeatTrack,
            volume = _playback.value.volume,
            // A real track state clears any in-progress ad-skip placeholder.
            isAd = false
        )
        refreshSmartShuffle(state.context_uri)

        // While we're idle (not streaming locally), push the cluster's
        // current track to the system media notification so the user sees
        // what would play if they tap the play button — both in the app
        // mini-player AND in the lockscreen / notification shade. The
        // service ignores this call if a media item is already loaded.
        if (displayTrack != null) {
            withContext(Dispatchers.Main) {
                val svc = MusicPlaybackService.instance
                if (!isStreaming.value) {
                    svc?.setIdleMetadata(
                        title = displayTrack.name,
                        artist = displayTrack.artist,
                        albumArtUrl = displayTrack.albumArt,
                        durationMs = displayDuration,
                        positionMs = posMs,
                        playing = actuallyPlaying,
                    )
                } else {
                    // Streaming locally: setIdleMetadata is a no-op once a media item is loaded, so a
                    // real name that arrives after playUrl (cold start plays with "Unknown") never reaches
                    // the notification. Push it explicitly — refreshStreamingMetadata only upgrades.
                    svc?.refreshStreamingMetadata(displayTrack.name, displayTrack.artist)
                }
            }
        }

        // Only update theme/liked/canvas for the track we're ACTUALLY displaying
        val displayUri = displayTrack?.uri
        if (!pinDisplay) {
            ThemeController.updateFromArt(imageUrl)
            if (displayUri != null) {
                checkLikedState(displayUri)
                canvas.fetch(displayUri)
            }
        }

        // Extract next track info for mini player swipe preview
        nextTrackPreview.value = state.next_tracks.firstOrNull()?.toTrackInfo()
        secondNextTrackPreview.value = state.next_tracks.getOrNull(1)?.toTrackInfo()
        // prev_tracks runs oldest-first, so the track we'd go back to is the LAST entry.
        prevTrackPreview.value = state.prev_tracks.lastOrNull()?.toTrackInfo()

        if (actuallyPlaying) {
            startPositionTicker()
        } else {
            stopPositionTicker()
        }

        // Detect playback transfer away — stop local ExoPlayer
        LokiLogger.d(TAG, "Transfer check: streaming=${isStreaming.value} hasActive=${state.has_active_device} isOurs=${state.is_active_device}")
        val wasForeignDeviceActive = foreignDeviceActive
        foreignDeviceActive = state.has_active_device && !state.is_active_device
        // A recovery has already cleared the stream, so the check below no longer sees it. Only the
        // transfer itself counts: a lagging push after a hand-back here still names the other device.
        if (foreignDeviceActive && !wasForeignDeviceActive) recovery?.second?.cancel()
        if (isStreaming.value && foreignDeviceActive) {
            LokiLogger.i(TAG, "Playback transferred to another device — stopping local stream")
            clearStream()
            stopPositionTicker()
            withContext(Dispatchers.Main) {
                MusicPlaybackService.instance?.stop()
            }
        }

        // Update active device indicator from state, only when the active device changed, so the
        // getDevices() network call fires once per switch, not on every push. Keyed on the device id
        // so a move from one foreign device to another counts as a switch too.
        val deviceIndicatorKey = state.is_active_device to state.active_device_id
        if (deviceIndicatorKey != lastDeviceIndicatorKey) {
            lastDeviceIndicatorKey = deviceIndicatorKey
            if (state.is_active_device) {
                activeDeviceName.value = android.os.Build.MODEL
            } else if (state.has_active_device) {
                // Another device is active, try to get its name
                loadDevices()
            } else {
                activeDeviceName.value = null
            }
        }

        playingContext.value = resolvePlayingContext(state.context_uri, track)
        lastContextUri = state.context_uri
    }

    /**
     * Map the current context URI (spotify:playlist:..., :album:..., :artist:...,
     * :collection:tracks) into a [PlayingContext] suitable for display. Playlist
     * names require an API lookup, which is cached and fired asynchronously —
     * the first emission uses the cached value (or a placeholder) and a
     * subsequent push updates the playingContext flow once the API returns.
     */
    /** A context named by fetching [contextUri]'s own name once; [type] stands in until it arrives. */
    private fun namedContext(type: String, contextUri: String, fetchName: suspend (Session, String) -> String): PlayingContext {
        val cached = contextNameCache[contextUri]
        if (cached == null && lastContextUri != contextUri) {
            launchWithSession("contextName") { sess ->
                val name = fetchName(sess, contextUri.substringAfterLast(":")).takeIf { it.isNotBlank() } ?: return@launchWithSession
                contextNameCache[contextUri] = name
                if (playingContext.value?.uri == contextUri) playingContext.value = PlayingContext(type, name, contextUri)
            }
        }
        return PlayingContext(type, cached ?: type, contextUri)
    }

    private fun resolvePlayingContext(
        contextUri: String?,
        track: kotify.api.playerstatus.PlayerTrack?
    ): PlayingContext? {
        if (contextUri == null) return null
        return when {
            // Played as its playlist, as the web player does, but it opens as the Liked Songs page.
            contextUri.endsWith(kotify.api.playlist.LIKED_SONGS_PLAYLIST_ID) ->
                PlayingContext("Liked Songs", "Liked Songs", "spotify:collection:tracks")
            contextUri.contains(":collection:tracks") -> PlayingContext("Liked Songs", "Liked Songs", contextUri)
            contextUri.contains(":playlist:") -> {
                val playlistId = contextUri.substringAfter(":playlist:")
                val cached = playlistNameCache[playlistId]
                if (cached == null && lastContextUri != contextUri) {
                    viewModelScope.launch(Dispatchers.IO) {
                        try {
                            val sess = session ?: return@launch
                            val info = kotify.api.playlist.Playlist(sess).getPlaylistMetadata(playlistId)
                            // What the service says this user may do, not who owns it: a
                            // collaborative playlist is editable by people who do not own it (#853).
                            val editable = info.canEditItems
                            playlistEditableCache[playlistId] = editable
                            val title = info.name.takeIf { it.isNotBlank() }
                            if (title != null) {
                                playlistNameCache[playlistId] = title
                                playingContext.value = PlayingContext("Playlist", title, contextUri, editable)
                            }
                        } catch (_: Exception) {}
                    }
                }
                PlayingContext("Playlist", cached ?: "Playlist", contextUri, playlistEditableCache[playlistId] == true)
            }
            // Named by their own uri, as the web player's EntityTitle does, not by the playing track:
            // autoplay plays tracks from elsewhere under the list that ran out (#907).
            contextUri.contains(":album:") -> namedContext("Album", contextUri) { sess, id -> kotify.api.album.Album(sess).getAlbum(id, limit = 1).name }
            contextUri.contains(":artist:") -> namedContext("Artist", contextUri) { sess, id -> Artist(sess).getArtist(id).name }
            // A single track played with no collection context (search result, shared link, home
            // shortcut) comes back with context_uri == the track's own uri. Spfy labels this
            // "Playing from Search"; without this branch the header fell back to the bare "Now playing"
            // placeholder. uri = null so the header isn't clickable (there's no context to open).
            contextUri.startsWith("spotify:track:") ->
                PlayingContext("Search", track?.displayArtist()?.takeIf { it != "Unknown" } ?: "Search", uri = null)
            else -> null
        }
    }

    /** The accent and canvas follow the track the host plays, not the one this phone last had. */
    internal fun showHostTrack(track: TrackInfo) {
        ThemeController.updateFromArt(track.albumArt)
        canvas.fetch(track.uri)
    }

    /** The header names [contextUri], which is not this account's own context in a relay jam (#1033). */
    internal fun showContext(contextUri: String?) {
        playingContext.value = resolvePlayingContext(contextUri, null)
        lastContextUri = contextUri
    }

    private fun startPositionTicker() = positionInterpolator.start()
    private fun stopPositionTicker() = positionInterpolator.stop()

    /**
     * While the infiniPlay owns playback, force the Spfy Connect session to repeat the current track so
     * the cloud never auto-advances the queue when the track's duration elapses (which would tear the
     * engine down and jump to the next song). Restores the prior repeat mode when the infiniPlay turns off.
     */
    private fun startInfiniPlayRepeatGuard() {
        if (infiniPlayRepeatObserverStarted) return
        infiniPlayRepeatObserverStarted = true
        viewModelScope.launch {
            infiniPlay.enabled.collect { on ->
                if (on && savedRepeatForInfiniPlay == null) {
                    savedRepeatForInfiniPlay = _playback.value.repeatMode
                    runCatching { player?.setRepeat("track") }
                    _playback.value = _playback.value.copy(repeatMode = "track")
                } else if (!on) {
                    savedRepeatForInfiniPlay?.let { prev ->
                        runCatching { player?.setRepeat(prev) }
                        _playback.value = _playback.value.copy(repeatMode = prev)
                        savedRepeatForInfiniPlay = null
                    }
                }
            }
        }
    }

    /**
     * Toggle the Eternal InfiniPlay for the currently-streaming track. Only meaningful while streaming a
     * track locally (it drives ExoPlayer seeks); a no-op otherwise. Logic only — no UI wired.
     */
    fun toggleInfiniPlay() {
        if (infiniPlay.isEnabled()) {
            infiniPlay.disable()
            return
        }
        val uri = currentStreamUri?.takeIf { it.startsWith("spotify:track:") }
        if (uri == null) {
            LokiLogger.i(TAG, "infiniPlay: not streaming a track, ignoring toggle")
            return
        }
        infiniPlay.enable(uri)
    }

    /**
     * In a jam as a controller, not a listener: the audio belongs on the host's device, so play never
     * claims this phone. Taking it over anyway dropped the account from the jam, and with nothing
     * active the server kept the phone paused under audio that played.
     */
    private fun jamControllerOnly(): Boolean = JamHolder.session.value?.let { it.active && !it.isListening } == true

    /** Another device plays, or the jam host does: commands go to it and nothing loads on the phone. */
    private fun controlsRemotePlayback(): Boolean = foreignDeviceActive || jamControllerOnly()

    fun togglePlayPause() = setPlaying(isPausedNow())

    /**
     * Play, or nothing when already playing; never the opposite (#1024). A toggle decides from the state
     * at the moment it runs, so one that changed in between (an echo, an optimistic flip, a tap)
     * turned a relay jam's pause into a play.
     */
    fun resumePlayback() {
        if (isPausedNow()) setPlaying(true)
    }

    /** Pause, or nothing when already paused; see [resumePlayback]. */
    fun pausePlayback() {
        if (!isPausedNow()) setPlaying(false)
    }

    /** [pausePlayback], returning once the pause has gone out (before joining a jam only to control it). */
    suspend fun pauseAndWait() {
        pausePlayback()
        commandJob?.join()
    }

    private fun isPausedNow(): Boolean = _playback.value.isPaused || !_playback.value.isPlaying

    private fun setPlaying(play: Boolean) {
        if (RelayJam.redirect(RelayCommand(if (play) RelayCommand.RESUME else RelayCommand.PAUSE))) return
        commandJob?.cancel()
        if (engineOwnsPlayback) {
            commandJob = viewModelScope.launch(Dispatchers.IO) { OfflinePlayer.togglePlayPause() }
            return
        }
        val action = if (play) "resume" else "pause"
        lastCommandTs = System.currentTimeMillis()
        lastCommandName = action
        LokiLogger.i(TAG, "[Timing] CMD $action sent")
        commandJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                // Tapped before the player registered: the tap waits for it rather than doing nothing.
                val p = player ?: SessionHolder.nextPlayer()
                val t0 = System.currentTimeMillis()
                if (controlsRemotePlayback()) {
                    // Another device holds playback, or this account is in a jam only to control the
                    // host's playback (CONTROL, all a Free account may take): act as a remote control. The local* state
                    // reports below describe THIS device, so they'd be ignored, and the cold-start path
                    // would claim the device and pull the audio over here. Moving playback to the phone
                    // stays an explicit action via the devices dialog (transferPlayback).
                    if (action == "resume") p.resume() else p.pause()
                    // Optimistic flip so the button responds now; the cluster push confirms it.
                    val resuming = action == "resume"
                    _playback.value = _playback.value.copy(isPlaying = resuming, isPaused = !resuming)
                    if (resuming) startPositionTicker() else stopPositionTicker()
                    LokiLogger.i(TAG, "[Timing] CMD $action (remote device) done in ${System.currentTimeMillis() - t0}ms")
                    return@launch
                }
                if (action == "resume") {
                    ensureService()
                    // `isStreaming` says we loaded a stream at some point, not that ExoPlayer still
                    // holds it: the service can be reclaimed or the player released while paused, and
                    // nothing clears the flag when that happens. Resuming on the flag alone flipped the
                    // UI to playing and reported the position to Spfy while `syncPlay` silently
                    // returned — a play button that did nothing, however many times it was tapped.
                    val canResumeLoaded = isStreaming.value &&
                        withContext(Dispatchers.Main) { MusicPlaybackService.instance?.hasLoadedMedia() == true }
                    if (canResumeLoaded) {
                        // Hot path: ExoPlayer is already loaded — flip the UI to playing
                        // and start audio locally + sync Spfy Connect.
                        _playback.value = _playback.value.copy(isPlaying = true, isPaused = false)
                        startPositionTicker()
                        withContext(Dispatchers.Main) { MusicPlaybackService.instance?.syncPlay(_playback.value.positionMs) }
                        // Local state report — never fails the way a command can, so no transfer/retry needed.
                        p.localResume(_playback.value.positionMs)
                    } else {
                        if (isStreaming.value) {
                            // The stream is gone underneath us; drop the claim so the cold start below
                            // reloads rather than trusting what it finds.
                            LokiLogger.w(TAG, "resume: streaming flag set but ExoPlayer has no media — cold starting")
                            isStreaming.value = false
                            currentStreamUri = null
                        }
                        // Cold start: nothing loaded in ExoPlayer yet. Mirror the Spfy
                        // web player's protocol — fetch track metadata directly (no WS,
                        // no Spfy state changes), claim the device with
                        // restore_paused=true, load ExoPlayer paused, and only then
                        // start Spfy+ExoPlayer in sync via the onReady callback.
                        preload.join()
                        if (!warmStart(p)) coldStartPlay()
                    }
                } else {
                    _playback.value = _playback.value.copy(isPlaying = false, isPaused = true)
                    stopPositionTicker()
                    if (isStreaming.value) {
                        withContext(Dispatchers.Main) { MusicPlaybackService.instance?.syncPause() }
                    }
                    // Local state report — never fails the way a command can, so no transfer/retry needed.
                    p.localPause(_playback.value.positionMs)
                }
                LokiLogger.i(TAG, "[Timing] CMD $action API done in ${System.currentTimeMillis() - t0}ms")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { LokiLogger.e(TAG, "togglePlayPause", e) }
        }
    }

    /**
     * Cold-start playback that mirrors the Spfy web player's protocol.
     *
     * The web player's HAR shows the file_id is NOT in the metadata API for most
     * accounts — it comes from the state machine after the transfer call. So the
     * actual sequence is:
     *
     *   1. transferPlaybackHere(restorePaused = true)
     *      → POST /connect-state/v1/connect/transfer with `restore_paused: "pause"`
     *      Spfy Connect claims this device as active WITHOUT emitting audio,
     *      and the dealer pushes a cluster_update with the next track + file_id
     *      via the WS state machine.
     *   2. The existing onTrackChange listener fires resolveAndPlay; it reads
     *      coldStartPending and calls playDrmUrl(startPlaying = false). ExoPlayer
     *      buffers the track and prepares its Widevine session, but stays paused.
     *   3. wireServiceControls.onReady sees coldStartPending, seeks ExoPlayer to
     *      the saved position, syncPlay()s locally, and tells Spfy to resume.
     *      Local audio and remote state start together — no ghost playback on
     *      any other device.
     *
     * On any failure we reset state and fall back to a plain resume, so the user
     * still gets audio, just slower.
     */
    /** The resolver reports every stream it resolves to the player, for the playback telemetry. */
    private fun spfyResolver(sp: SpfyPlayback) = SpfyCdnResolver(sp).also { r ->
        r.onResolved = { info -> player?.reportStreamResolved(info) }
    }

    private suspend fun coldStartPlay() {
        val p = player ?: return
        if (cdnResolver == null) {
            LokiLogger.w(TAG, "[ColdStart] CdnResolver not initialized, falling back to resume")
            fallbackResume()
            return
        }

        // Capture the saved resume position NOW, before we kick off any async work
        // that could overwrite _playback.value via WS state pushes. The transfer
        // call below triggers cluster_update pushes that updatePlaybackFromState
        // happily writes back into _playback.value.positionMs.
        val savedPositionAtEntry = _playback.value.positionMs

        coldStartPending = true
        // transferPlaybackHere(restore_paused=true) makes Spfy push a *paused* cluster state.
        // That echo would hit handleRemotePause and syncPause() ExoPlayer mid-start — the stream we
        // are about to play — leaving audio silent even though onReady flips the UI to "playing", so
        // the user has to tap play a second time. The paused state is our own protocol artifact, not a
        // real remote pause, so suppress it for the cold-start window (same guard reconnect uses).
        // Cleared on success in onReady and on every failure path via resetColdStart().
        suppressRemotePause = true
        isStreamLoading.value = true
        // CompletableDeferred that gets completed when onPlaybackId fires with
        // the current track's file id. Set up BEFORE the transfer call so we
        // don't miss the push.
        val fileIdDeferred = kotlinx.coroutines.CompletableDeferred<String>()
        coldStartFileId = fileIdDeferred

        LokiLogger.i(TAG, "[ColdStart] transfer to self with restore_paused=pause")
        val transferred = try {
            p.transferPlaybackHere(restorePaused = true)
        } catch (e: CancellationException) {
            resetColdStart()
            throw e
        } catch (e: Exception) {
            LokiLogger.e(TAG, "[ColdStart] transferPlaybackHere failed", e)
            false
        }
        if (!transferred) {
            LokiLogger.w(TAG, "[ColdStart] transfer to self not confirmed, falling back to resume")
            resetColdStart()
            fallbackResume()
            return
        }

        // An episode resolves on its own uri, and an external one never pushes a file id to wait for.
        val episode = _playback.value.track?.takeIf { it.uri.startsWith("spotify:episode:") }
        if (episode != null) {
            coldStartFileId = null
            LokiLogger.i(TAG, "[ColdStart] episode ${episode.uri}, resolving it directly")
            try {
                resumeLoader.loadEpisodeAt(episode, savedPositionAtEntry, "ColdStart")
            } catch (e: Exception) {
                LokiLogger.e(TAG, "[ColdStart] episode load failed, falling back to resume", e)
                resetColdStart()
                currentStreamUri = null
                isStreaming.value = false
                fallbackResume()
            }
            return
        }

        // Wait for Spfy's state machine to push the file id via onPlaybackId.
        // Capped at 5s — typically arrives in <1s on a fast connection. If we
        // already have a cached latestFileId from an earlier session it'll arrive
        // even sooner because the cluster snapshot includes it.
        val fileId = kotlinx.coroutines.withTimeoutOrNull(5_000L) { fileIdDeferred.await() }
        coldStartFileId = null
        if (fileId == null) {
            LokiLogger.w(TAG, "[ColdStart] timed out waiting for file id, falling back to resume")
            resetColdStart()
            fallbackResume()
            return
        }

        // Read the current track from the snapshot (updatePlaybackFromState has
        // updated it during the transfer's WS state pushes). Fall back to the
        // saved snapshot track if needed.
        val track = _playback.value.track
        if (track == null || track.uri.isBlank()) {
            LokiLogger.w(TAG, "[ColdStart] no track in playback state after transfer, falling back")
            resetColdStart()
            fallbackResume()
            return
        }
        LokiLogger.i(TAG, "[ColdStart] file id=$fileId for ${track.uri} — resolving CDN")
        try {
            resumeAt(fileId, track, savedPositionAtEntry, "ColdStart")
        } catch (e: Exception) {
            LokiLogger.e(TAG, "[ColdStart] CDN/playDrmUrl failed, falling back to resume", e)
            resetColdStart()
            currentStreamUri = null
            isStreaming.value = false
            fallbackResume()
        }
    }

    /**
     * Another device handed playback to this phone: a state machine track change arrived while
     * idle. The server already counts this phone as the player and the client's engine runs from
     * the handed-over position, so only the audio is missing: load it there, playing or paused as
     * the state says. Unlike the cold start there is no transfer to make and no paused echo to
     * suppress, and onReady must not send a resume for a player the server already has playing (#787).
     */
    /**
     * Loads [track] where it stood, then looks the next track up: these loads skip resolveAndPlay, which
     * does that, so on a file source the next button spun until the track changed (#1134).
     */
    internal suspend fun resumeAt(fileId: String, track: TrackInfo, positionMs: Long, tag: String, startPlaying: Boolean = true) =
        resumeLoader.loadAt(fileId, track, positionMs, tag, startPlaying).also { preResolveNextTrack() }

    private suspend fun takeOverHandedPlayback(event: TrackChangeEvent) {
        preload.cancel()
        val current = event.current ?: return
        val fileId = event.currentFileId ?: latestFileId?.takeIf { latestFileUri == current.uri }
        // An episode resolves on its own uri; an external one has no file id at all.
        val isEpisode = current.uri.startsWith("spotify:episode:")
        if (fileId == null && !isEpisode) {
            LokiLogger.w(TAG, "[HandBack] no file id for ${current.uri}, leaving it to the play button")
            return
        }
        val position = event.positionMs ?: _playback.value.positionMs
        val paused = event.paused == true
        val art = normalizeSpfyImageUrl(current.imageLargeUrl ?: current.imageUrl)
        val name = current.name.ifBlank { "Unknown" }
        val track = TrackInfo(
            uri = current.uri, uid = current.uid, name = name, artist = current.displayArtist(), albumArt = art,
            albumName = current.albumName,
            durationMs = if (current.durationMs > 0) current.durationMs else _playback.value.durationMs
        )
        isStreamLoading.value = true
        // A paused load never reaches onReady, so nothing is left pending for it.
        handBackPending = !paused
        _playback.value = _playback.value.copy(track = track, positionMs = position, isPlaying = !paused, isPaused = paused)
        DownloadActions.armCapture(current.uri, track.durationMs)
        ThemeController.updateFromArt(art)
        checkLikedState(current.uri)
        canvas.fetch(current.uri)
        try {
            if (isEpisode) {
                resumeLoader.loadEpisodeAt(track, position, "HandBack", startPlaying = !paused)
            } else {
                resumeAt(checkNotNull(fileId), track, position, "HandBack", startPlaying = !paused)
            }
            if (paused) isStreamLoading.value = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LokiLogger.e(TAG, "[HandBack] loading failed, the play button cold starts it", e)
            handBackPending = false
            currentStreamUri = null
            isStreaming.value = false
            isStreamLoading.value = false
        }
    }

    /**
     * Whether a ready stream should hand Spfy Connect a resume. Only when we loaded audio without
     * issuing a transport command: playTrack already starts Connect by itself, and a downloaded copy
     * reaches STATE_READY in ~250ms, well before the cluster has switched tracks. Resuming into that
     * window restarts whatever was playing before, which then runs on and advances — on the web
     * player too — and drags this device onto the next track a moment later.
     */
    internal fun shouldResumeConnectOnReady(): Boolean =
        AppSettings.preferredAudioSource.value == null && !pendingUserPlay

    /** Connect's first state: playing here resumes it, anything else preloads the track it shows. */
    private suspend fun afterFirstState(state: PlayerStateData) {
        if (state.is_active_device && state.isActuallyPlaying) {
            preload.cancel()
            settleStartPlaying(state)
        } else if (!(state.has_active_device && state.isActuallyPlaying)) {
            warmUp()
        }
    }

    /** Preloads the shown track where it stands, from a file source only ([Preload]). */
    private fun warmUp() {
        val track = _playback.value.track ?: return
        val idle = !isStreaming.value && !engineOwnsPlayback && track.uri.startsWith("spotify:track:")
        if (idle) preload.start(track, _playback.value.positionMs)
    }

    /**
     * Plays what [warmUp] loaded at once, then claims Connect as the cold start does: a paused transfer
     * and a resume. Its echoes are for the track already playing, so none of them reloads or pauses it.
     */
    private suspend fun warmStart(p: PlayerConnect): Boolean {
        val uri = preload.uri?.takeIf { it == _playback.value.track?.uri } ?: return false
        val svc = MusicPlaybackService.instance ?: return false
        if (!withContext(Dispatchers.Main) { svc.hasLoadedMedia() }) return false
        LokiLogger.i(TAG, "[Warm] playing the preloaded $uri, then claiming Connect")
        commitStream(uri, preload.provider)
        earlyLoadedUri = uri
        suppressRemotePause = true
        warmHandoff = true
        withContext(Dispatchers.Main) { svc.syncPlay(_playback.value.positionMs) }
        _playback.value = _playback.value.copy(isPlaying = true, isPaused = false)
        startPositionTicker()
        try {
            if (p.transferPlaybackHere(restorePaused = true)) fallbackResume() else LokiLogger.w(TAG, "[Warm] transfer not confirmed")
        } finally {
            suppressRemotePause = false
            warmHandoff = false
        }
        preResolveNextTrack()
        return true
    }

    /** Reset the transient cold-start handoff flags. Variant fields (file id, stream state) stay inline. */
    private fun resetColdStart() {
        coldStartPending = false
        coldStartFileId = null
        suppressRemotePause = false
        isStreamLoading.value = false
    }

    /** Hand control back to Spfy Connect (resume) — a state report that can't meaningfully fail. */
    private suspend fun fallbackResume() {
        try { player?.resume() } catch (_: Exception) {}
    }

    /**
     * Refill the auto-recovery retry budget when a track reaches STATE_READY — but ONLY when the ready
     * track differs from the one being recovered. A recovery reload of the same failing track also
     * reaches READY (it buffers a few seconds, then fails again at the same spot); refilling there
     * pinned recovery to mirror #1 forever, so the track never escalated mirrors or skipped. Refilling
     * only on a genuinely different (healthy) track restores the escalate-then-skip progression.
     */
    internal fun refillRetryBudgetOnReady(readyUri: String?) {
        if (readyUri != null && readyUri != recoveringUri) {
            playbackErrorRetries = 0
            recoveringUri = null
        }
    }

    /**
     * Auto-recover from a transient ExoPlayer/DRM error (most commonly
     * `ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED` — a throttled Widevine license). Rather than going
     * silent until the user taps play, re-resolve the SAME track and reload it at [positionMs], up to
     * [MAX_PLAYBACK_ERROR_RETRIES] times. A fresh resolve also rebuilds the license headers with a
     * current access token, which is what clears a transient throttle. Spfy-CDN / podcast path only;
     * the lossless (third-party) path keeps the old hand-back-to-Spfy behaviour. The retry budget
     * resets on the next successful [MusicPlaybackService.onReady], so an unplayable track can't loop.
     */
    internal suspend fun recoverFromPlaybackError(failedUri: String?, positionMs: Long, failedTrack: TrackInfo? = _playback.value.track) {
        // Nothing to reload locally, or lossless mode: hand back to Spfy (previous behaviour).
        // A Spfy stream retries on Spfy wherever it stood in the order (#1132).
        if (failedUri == null || (AppSettings.preferredAudioSource.value != null && streamProvider.value != SPFY_CDN_PROVIDER)) {
            fallbackResume()
            return
        }
        // A recovery cancelled during a failed attempt must not touch the budget or send the skip.
        currentCoroutineContext().ensureActive()
        // Mark the track under recovery so a same-track reload's onReady doesn't refill the budget.
        // A cancelled recovery leaves its count behind, and that count is not this track's.
        if (recoveringUri != failedUri) playbackErrorRetries = 0
        recoveringUri = failedUri
        if (playbackErrorRetries >= MAX_PLAYBACK_ERROR_RETRIES) {
            // Every mirror we tried still failed — the track is genuinely unplayable right now. Don't
            // sit in silence on it; skip forward to the next track (local advance, uncapped). Falls
            // back to a plain Spfy resume only if there's no live player to advance.
            playbackErrorRetries = 0
            recoveringUri = null
            val pc = player
            if (pc != null) {
                LokiLogger.w(TAG, "All CDN mirrors failed for $failedUri — skipping to next track")
                try {
                    // The skip publishes its own track change, which cancels this recovery mid-advance.
                    withContext(NonCancellable) { pc.localNext() }
                    currentCoroutineContext().ensureActive()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    LokiLogger.e(TAG, "skip-on-exhaustion failed: ${e.message}")
                    fallbackResume()
                }
            } else {
                fallbackResume()
            }
            return
        }
        playbackErrorRetries++
        val attempt = playbackErrorRetries
        delay(400L * attempt) // brief backoff so a transient license throttle can clear
        LokiLogger.i(TAG, "Auto-recovering $failedUri @${positionMs}ms (attempt $attempt/$MAX_PLAYBACK_ERROR_RETRIES)")
        val recovered = try {
            reloadFailedTrack(failedUri, failedTrack, positionMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LokiLogger.e(TAG, "Auto-recovery attempt $attempt failed: ${e.message}")
            false
        }
        // The re-resolve couldn't produce audio (missing resolver/file id, or it threw) — retry within
        // budget; when the budget is spent the guard above hands back to Spfy.
        if (!recovered) recoverFromPlaybackError(failedUri, positionMs, failedTrack)
    }

    /**
     * Reload the given track/episode at [positionMs] with a freshly-resolved stream. Returns false
     * (rather than throwing) when it can't produce audio — no resolver, or no file id for a hosted item
     * — so the caller can retry within budget. A network/license throw from the resolver propagates.
     */
    private suspend fun reloadFailedTrack(failedUri: String, track: TrackInfo?, positionMs: Long): Boolean {
        val title = track?.name?.ifBlank { "Unknown" } ?: "Unknown"
        val artist = track?.artist?.ifBlank { "Unknown" } ?: "Unknown"
        val art = normalizeSpfyImageUrl(track?.albumArt)

        // External/RSS episode: replay the direct url (no DRM) from where it stopped.
        externalUrlByUri[failedUri]?.let { externalUrl ->
            withContext(Dispatchers.Main) { MusicPlaybackService.instance?.stop() }
            playUrlAt = System.currentTimeMillis()
            withContext(Dispatchers.Main) {
                MusicPlaybackService.instance?.playUrl(
                    externalUrl, title, artist, art,
                    startPlaying = true, headers = emptyMap(), startPositionMs = positionMs
                )
                commitStream(failedUri, "Podcast (RSS)")
            }
            LokiLogger.i(TAG, "Auto-recovered external episode $failedUri @${positionMs}ms")
            return true
        }

        // Hosted track / episode: re-resolve a fresh CDN url + license and reload at position. Prefer
        // the per-uri media self-resolve (authoritative for the failed uri) so a state-machine advance
        // can't leave us reloading the wrong file; latestFileId covers hosted episodes.
        val resolver = cdnResolver ?: return false
        val fileId = safeMediaFileId(failedUri)
            ?: latestFileId
            ?: resolver.fetchFileIdFromMetadata(failedUri)
            ?: return false
        // Rotate to a DIFFERENT CDN mirror each retry (mirror index = attempt count). storage-resolve
        // returns several edges; retrying the same dead one is what left a bad track stuck in silence.
        val stream = resolver.resolveForFileId(fileId, mirrorIndex = playbackErrorRetries)
        // The resolve may not honour cancellation; a recovery the app moved past must not load.
        currentCoroutineContext().ensureActive()
        withContext(Dispatchers.Main) { MusicPlaybackService.instance?.stop() }
        playUrlAt = System.currentTimeMillis()
        withContext(Dispatchers.Main) {
            MusicPlaybackService.instance?.playDrmUrl(
                stream.cdnUrl, stream.certificate, title, artist, art,
                startPlaying = true, startPositionMs = positionMs, pssh = stream.pssh,
            )
            // Committed with the load, on the thread that handles a transfer away: a cancel between
            // the two would leave audio that no state push stops, because nothing claims the stream.
            commitStream(failedUri, SPFY_CDN_PROVIDER)
        }
        LokiLogger.i(TAG, "Auto-recovered $failedUri via mirror #$playbackErrorRetries at ${positionMs}ms")
        return true
    }

    private fun commitStream(uri: String, provider: String?) {
        // The preload's own load: kept as the preload's until it is played.
        if (preload.loading) {
            preload.provider = provider
            return
        }
        RecentPlays.trackPlayed(uri)
        preload.uri = null
        currentStreamUri = uri
        isStreaming.value = true
        streamProvider.value = provider
    }

    internal fun clearStream() {
        isStreaming.value = false
        streamProvider.value = null
        currentStreamUri = null
    }

    /**
     * Which playback-cache entry to fill while this stream plays, or null to cache nothing.
     *
     * Keyed by source as well as uri: the same track is Opus from YouTube Music and FLAC from Qobuz,
     * and one key for both let a download recorded as one source be written from the other's cached
     * bytes. A local copy caches nothing at all — it is already a file on disk, and the caching data
     * source is HTTP-only, so handing it a content:// uri fails to open rather than fails to cache.
     */
    private fun cacheKeyFor(trackUri: String, info: StreamInfo): String? =
        cacheKeyFor(trackUri, info.provider)

    private fun cacheKeyFor(trackUri: String, provider: String?): String? {
        if (provider == AudioSourceResolver.LOCAL_PROVIDER) return null
        DownloadActions.standDownCapture()
        return PlaybackCache.keyFor(trackUri, AudioSourceResolver.sourceOf(trackUri) ?: AppSettings.preferredAudioSource.value)
    }

    /**
     * Show [to] as the playing track right now, before the dealer confirms it.
     *
     * Records which track we left so a state push still describing it can be held off — without that
     * guard the push lands between the tap and the confirmation and snaps the UI back for a frame.
     * The window is a backstop: if the skip never lands, truth wins after [OPTIMISTIC_SKIP_WINDOW_MS]
     * rather than leaving the wrong track on screen forever.
     */
    private fun applyOptimisticSkip(to: TrackInfo?) {
        val target = to ?: return
        optimisticSkipFromUri = _playback.value.track?.uri
        optimisticSkipAt = System.currentTimeMillis()
        _playback.value = _playback.value.copy(
            track = target,
            positionMs = 0,
            durationMs = target.durationMs
        )
        // The accent palette is as much of the "did it react" impression as the title is.
        ThemeController.updateFromArt(target.albumArt)
    }

    fun skipNext() {
        if (RelayJam.redirect(RelayCommand(RelayCommand.NEXT))) return
        if (engineOwnsPlayback) {
            commandJob?.cancel()
            commandJob = viewModelScope.launch(Dispatchers.IO) { OfflinePlayer.next() }
            return
        }
        // The state machine walks the server's queue. Jump to the visible row only when a local
        // edit (a removal, a move, an earlier unconfirmed skip) has put a different row first.
        val machineNextQid = latestQueueView.entries.firstOrNull()?.track?.qid
        val next = popQueueEntryForSkip()
        if (next == null && (pendingQueueRemovals.isNotEmpty() || pendingQueueSkips.isNotEmpty())) {
            AppMessages.show(R.string.queue_update_pending)
            return
        }
        val jumpQid = next?.qid?.takeIf { it != machineNextQid }
        val skipRequest = ++queueSkipRequest
        applyOptimisticSkip(next ?: nextTrackPreview.value)
        skippedBack.value = false
        val previousCommand = commandJob
        previousCommand?.cancel()
        lastCommandTs = System.currentTimeMillis()
        lastCommandName = "skipNext"
        LokiLogger.i(TAG, "[Timing] CMD skipNext sent")
        commandJob = viewModelScope.launch(Dispatchers.IO) {
            var accepted = false
            try {
                // Kotify restores the old queue during cancellation. Finish that cleanup before
                // publishing the next command's queue, even when another Next supersedes this one.
                withContext(NonCancellable) { previousCommand?.join() }
                ensureActive()
                val p = player ?: return@launch
                val t0 = System.currentTimeMillis()
                accepted = when {
                    jumpQid != null -> p.skipToTrack(jumpQid)
                    // Another device holds playback: a local state report would describe this idle
                    // phone, so tell the active device to skip instead.
                    foreignDeviceActive -> p.skipNext()
                    // Local advance (state report, never skip-capped); the new track loads via
                    // onPlaybackId. USER_SKIP walks the skip_next edge, as the web player's forward
                    // button does, which differs from a natural end on radio, autoplay and smart shuffle.
                    else -> p.localNext(kotify.api.playerstatus.AdvanceReason.USER_SKIP)
                }
                if (next != null && !accepted) AppMessages.show(R.string.error_skip_queue)
                LokiLogger.i(TAG, "[Timing] CMD skipNext API done in ${System.currentTimeMillis() - t0}ms")
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                LokiLogger.e(TAG, "skipNext", e)
                if (next != null) AppMessages.show(R.string.error_skip_queue)
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { settleQueueSkip(skipRequest, accepted) }
            }
        }
    }

    /** True when the track changes, false when the current one restarts instead. */
    fun skipPrevious(forceTrackChange: Boolean = false): Boolean {
        if (RelayJam.redirect(RelayCommand(RelayCommand.PREVIOUS))) return false
        if (engineOwnsPlayback) {
            commandJob?.cancel()
            commandJob = viewModelScope.launch(Dispatchers.IO) { OfflinePlayer.previous() }
            return false
        }
        // If we're more than 3s into the track, restart it instead of going to previous.
        // (Same threshold KotifyClient's localPrevious uses; restarting also seeks ExoPlayer.)
        if (!forceTrackChange && _playback.value.positionMs > PREV_RESTART_THRESHOLD_MS) {
            seekTo(0)
            return false
        }
        val pos = _playback.value.positionMs
        applyOptimisticSkip(prevTrackPreview.value)
        skippedBack.value = true
        commandJob?.cancel()
        lastCommandTs = System.currentTimeMillis()
        lastCommandName = "skipPrevious"
        LokiLogger.i(TAG, "[Timing] CMD skipPrevious sent")
        commandJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val p = player ?: return@launch
                val t0 = System.currentTimeMillis()
                if (foreignDeviceActive) {
                    p.skipPrevious()
                } else if (forceTrackChange) {
                    p.localPreviousTrack()
                } else {
                    // Local go-to-previous (state report, never skip-capped) — prev track loads via onPlaybackId.
                    p.localPrevious(pos)
                }
                LokiLogger.i(TAG, "[Timing] CMD skipPrevious API done in ${System.currentTimeMillis() - t0}ms")
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { LokiLogger.e(TAG, "skipPrevious", e) }
        }
        return true
    }

    fun seekTo(positionMs: Long) {
        if (RelayJam.redirect(RelayCommand(RelayCommand.SEEK, positionMs = positionMs))) return
        // Reflect the target immediately; ExoPlayer's getCurrentPosition() catches up once the
        // posted seek lands, and the position ticker then reads it straight from the player.
        _playback.value = _playback.value.copy(positionMs = positionMs)
        if (engineOwnsPlayback) {
            viewModelScope.launch(Dispatchers.IO) { OfflinePlayer.seekTo(positionMs) }
            return
        }
        // Seek ExoPlayer on main thread
        viewModelScope.launch(Dispatchers.Main) {
            MusicPlaybackService.instance?.syncSeek(positionMs)
        }
        launchWithPlayer("seek") { p ->
            // A remote device needs a real seek command; for this device a state report is enough. A file
            // source keeps Connect paused, and a report to that only echoes a pause back (#1140).
            if (foreignDeviceActive) p.seek(positionMs.toInt()) else if (AppSettings.preferredAudioSource.value == null) p.localSeek(positionMs)
        }
    }

    /**
     * The context the smart shuffle lookup last said yes to. The web player asks per context and
     * keeps the answer for a day (the library caches it); the ui only needs to know whether the one
     * playing now qualifies, so a state whose context differs reads as not eligible until the lookup
     * for it has answered.
     */
    private var smartShuffleEligible: String? = null
    private var smartShuffleAsked: String? = null

    /** The last state's own say on the mode, kept so a late lookup answer can be combined with it. */
    private var smartShuffleAllowed = false

    private fun refreshSmartShuffle(contextUri: String?) {
        if (contextUri == null || contextUri == smartShuffleAsked) return
        smartShuffleAsked = contextUri
        launchWithPlayer("smartShuffle") { pc ->
            val eligible = pc.canSmartShuffle(contextUri)
            LokiLogger.i(TAG, "Smart shuffle eligible=$eligible for $contextUri (state allows it: $smartShuffleAllowed)")
            if (smartShuffleAsked != contextUri) return@launchWithPlayer
            smartShuffleEligible = if (eligible) contextUri else null
            _playback.value = _playback.value.copy(canSmartShuffle = smartShuffleAllowed && eligible)
        }
    }

    /**
     * The web player's cycle: off, on, smart, off, over the modes the server allows right now. Off is
     * there unless shuffle is on and may not be toggled; on unless smart is on and may not be left;
     * smart while it is on, or when the state allows the mode and the context is eligible. Nothing
     * while the server disallows the control; the buttons are greyed, and a notification tap lands
     * here too.
     */
    fun toggleShuffle() {
        if (engineOwnsPlayback) {
            OfflinePlayer.toggleShuffle()
            return
        }
        val p = _playback.value
        val modes = buildList {
            if (p.shuffleMode == "off" || p.canToggleShuffle) add("off")
            if (if (p.shuffleMode == "smart") p.canSmartShuffle else p.shuffleMode == "on" || p.canToggleShuffle) add("on")
            if (p.shuffleMode == "smart" || p.canSmartShuffle) add("smart")
        }
        val next = modes.getOrNull((modes.indexOf(p.shuffleMode) + 1) % modes.size) ?: return
        if (next == p.shuffleMode) return
        val was = p.shuffleMode
        changeOptions(
            "shuffle",
            { copy(shuffleMode = next, isShuffling = next != "off") },
            { copy(shuffleMode = was, isShuffling = was != "off") },
        ) { pc -> pc.setShuffle(next) }
    }

    /** The web player's cycle: off, context, track, off, skipping a mode the server disallows. */
    fun cycleRepeat() {
        if (engineOwnsPlayback) {
            OfflinePlayer.cycleRepeat()
            return
        }
        val p = _playback.value
        val was = p.repeatMode
        val next = when (was) {
            "off" -> when {
                p.canToggleRepeatContext -> "context"
                p.canToggleRepeatTrack -> "track"
                else -> return
            }
            "context" -> if (p.canToggleRepeatTrack) "track" else "off"
            else -> "off"
        }
        changeOptions("repeat", { copy(repeatMode = next) }, { copy(repeatMode = was) }) { pc -> pc.setRepeat(next) }
    }

    /** The shuffle and repeat the cluster last reported, untouched by any optimistic paint. */
    private var stateOptions = "off" to "off"

    /** What the newest request asked for; a cluster frame reporting exactly that confirms it. */
    private var pendingOptions: Pair<String, String>? = null

    /** Counts requests, so an older one that comes back late neither paints back nor ends the phase. */
    private var optionsRequest = 0

    private fun optionsOf(p: PlaybackUiState) = p.shuffleMode to p.repeatMode

    /**
     * Paints [apply] at once, sends the command, and paints [restore] unless it is confirmed. The
     * command's acknowledgement is one confirmation; a cluster frame carrying the requested values is
     * the other, and it ends the pending phase on its own, since an acknowledgement can go missing
     * for half a minute while the change itself has long landed. Every tap is a request of its own;
     * the newest one is the one that counts.
     */
    private fun changeOptions(
        tag: String,
        apply: PlaybackUiState.() -> PlaybackUiState,
        restore: PlaybackUiState.() -> PlaybackUiState,
        send: suspend (PlayerConnect) -> Boolean,
    ) {
        if (player == null) return
        val request = ++optionsRequest
        _playback.value = _playback.value.apply()
        pendingOptions = optionsOf(_playback.value)
        optionsPending.value = true
        launchWithPlayer(tag) { pc ->
            try {
                if (!send(pc) && request == optionsRequest && stateOptions != pendingOptions) {
                    LokiLogger.w(TAG, "$tag: set_options not confirmed by the cluster, painting back")
                    _playback.value = _playback.value.restore()
                }
            } catch (e: Exception) {
                if (request == optionsRequest) _playback.value = _playback.value.restore()
                throw e
            } finally {
                if (request == optionsRequest) {
                    pendingOptions = null
                    optionsPending.value = false
                }
            }
        }
    }

    // The notification's shuffle, repeat and like buttons render this state and nothing else, so one
    // change repaints them, whether it came from a tap here, a tap on the notification, or the cluster.
    // The first value is skipped: it is the empty default, and a repaint would promote the service.
    private data class NotificationButtons(
        val shuffleMode: String,
        val repeatMode: String,
        val liked: Boolean,
        val canToggleShuffle: Boolean,
        val canToggleRepeat: Boolean,
    )

    init {
        offline.start()
        viewModelScope.launch {
            combine(_playback, currentTrackLiked) { p, liked ->
                NotificationButtons(
                    p.shuffleMode, p.repeatMode, liked,
                    p.canToggleShuffle, p.canToggleRepeatContext || p.canToggleRepeatTrack,
                )
            }
                .distinctUntilChanged()
                .drop(1)
                .collect { b ->
                    MusicPlaybackService.instance?.let {
                        it.shuffleMode = b.shuffleMode
                        it.repeatMode = b.repeatMode
                        it.isLiked = b.liked
                        it.canToggleShuffle = b.canToggleShuffle
                        it.canToggleRepeat = b.canToggleRepeat
                        it.updateNotification()
                    }
                }
        }
    }

    fun setVolume(volume: Double, context: Context? = null) {
        context?.let {
            val am = it.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val maxVol = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            val newVol = (volume * maxVol).toInt()
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, newVol, 0)
        }
        _playback.value = _playback.value.copy(volume = volume)
    }

    fun setSpfyVolume(volumePercent: Double) {
        _playback.value = _playback.value.copy(volume = volumePercent)
        launchWithPlayer("setSpfyVolume") { it.setVolume(volumePercent) }
    }

    /** URI-only entry point (search results, home shortcuts) — no uid/metadata, the WS echo enriches it. */
    fun playTrack(trackUri: String, contextUri: String? = null) =
        playTrack(TrackInfo(uri = trackUri, name = "", artist = "", albumArt = null), contextUri)

    /**
     * Play a tapped track via the Connect "play" command, then let the WS onTrackChange echo drive
     * local playback (known-good path). The track's uid + index (carried by playlist/album rows) are
     * forwarded so a context with the same track more than once starts on the exact tapped occurrence,
     * matching the JS skip_to.
     */
    fun playTrack(track: TrackInfo, contextUri: String? = null, trackIndex: Int? = null, wholeContext: Boolean = false) {
        if (RelayJam.redirect(RelayCommand(RelayCommand.PLAY, uri = track.uri, contextUri = contextUri))) return
        userPlayJob?.cancel()
        userPlayJob = viewModelScope.launch(Dispatchers.IO) { startUserPlayback(track, contextUri, trackIndex, wholeContext) }
    }

    /** Every download, from the files (#580, #895). */
    fun playAllDownloads(shuffle: Boolean) {
        userPlayJob?.cancel()
        val tracks = Downloads.rows.value.map { it.toTrackInfo() }
        userPlayJob = viewModelScope.launch(Dispatchers.IO) { startDownloadsPlayback(tracks, shuffle) }
    }

    /** [wholeContext]: play the list as the web player's play button does, naming no track, so the session's shuffle picks (#262). */
    internal suspend fun startUserPlayback(track: TrackInfo, contextUri: String?, trackIndex: Int? = null, wholeContext: Boolean = false) {
        preload.cancel()
        // A re-tap of the recovering track gets no track change to load it, so its recovery carries
        // on. Playing a whole list names no track; the track change it causes decides.
        if (!wholeContext) cancelRecoveryOfAnotherTrack(track.uri)
        if (track.uri.startsWith(LocalFiles.URI_PREFIX)) {
            startLocalPlayback(track)
            return
        }
        if (localPlayback.value) leaveLocalPlayback()
        if (isOffline.value) {
            // No Connect to echo anything back: the offline engine plays it, with the list the row
            // came from as the queue, and its state is mirrored into the playback state (#789, #791).
            if (!OfflinePlayer.playFromDownloads(track, contextUri)) LokiLogger.w(TAG, "No downloaded copy of ${track.uri} to play offline")
            return
        }
        // The tap only sends the command when another device plays; its echo loads nothing here (#1152).
        val pc = player ?: return
        val remote = controlsRemotePlayback()
        // Honor the resulting onTrackChange even if we're starting from idle (no local audio yet).
        pendingUserPlay = !remote
        if (!remote) ensureService()
        coroutineScope {
            // Instant tap-to-play (always on): self-resolve the tapped track's audio and start
            // ExoPlayer NOW, in parallel with the Connect play command, instead of waiting for the WS
            // echo. Only for the Spfy-CDN source + a track URI, and not during a cold-start handoff.
            // On success it sets currentStreamUri so the echo's resolveAndPlay short-circuits; on
            // failure it does nothing and the echo path plays as usual. Runs as a child of this scope
            // so a rapid re-tap (which cancels userPlayJob) cancels it too.
            if (!remote && !wholeContext && shouldInstantTap(track.uri)) {
                launch(Dispatchers.IO) { optimisticTapPlay(track) }
            }
            try {
                val play = suspend {
                    if (wholeContext && contextUri != null) pc.playContext(contextUri) else pc.playTrack(track.uri, contextUri, track.uid, trackIndex)
                }
                try { play() } catch (e: Exception) {
                    if (e.message?.contains("PLAYER_COMMAND_REJECTED") == true) {
                        LokiLogger.i(TAG, "Command rejected, transferring playback here and retrying")
                        pc.transferPlaybackHere(); delay(500)
                        play()
                    } else throw e
                }
                delay(500); refreshState()
            } catch (e: CancellationException) {
                // A second tap cancels the first one's job, and that is not a failure.
                throw e
            } catch (e: Exception) {
                // No echo follows a failed command, so a left-over flag would load the next passive change.
                pendingUserPlay = false
                isStreamLoading.value = false; LokiLogger.e(TAG, "playTrack", e)
            }
        }
    }

    /**
     * Gate for optimistic tap-to-play (always on): we're on the Spfy-CDN source (the only one that
     * resolves by file id), it's a track URI, and no cold-start handoff is in flight. Extracted so the
     * call site keeps a simple condition.
     */
    private fun shouldInstantTap(trackUri: String): Boolean =
        AppSettings.preferredAudioSource.value == null &&
            trackUri.startsWith("spotify:track:") && !coldStartPending

    /**
     * EXPERIMENTAL (Mode 2): resolve the tapped track's audio via track-playback/v1/media and start
     * ExoPlayer immediately, without waiting for the WS command echo. Mirrors the Spfy-CDN branch of
     * [resolveAndPlay]. Best-effort: any failure logs and returns, leaving the echo path to play the
     * track the normal way. On success it commits currentStreamUri so the echo's resolveAndPlay
     * short-circuits instead of double-loading.
     */
    private suspend fun optimisticTapPlay(track: TrackInfo) {
        val t0 = System.currentTimeMillis()
        try {
            val trackUri = track.uri
            val title = track.name.ifBlank { "Unknown" }
            val artist = track.artist.ifBlank { "Unknown" }
            val art = normalizeSpfyImageUrl(track.albumArt)
            // Hand the capture over here as well as in resolveAndPlay: the echo for a tapped track
            // short-circuits on currentStreamUri, which this path has already committed, so
            // resolveAndPlay's own hand-over never runs and the outgoing track would go unsaved while
            // the buffer filled with the new one under the old track's uri. Save before the state
            // overwrite below, which is what still knows how far the outgoing track got.
            DownloadActions.autoSaveIfListenedThrough(viewModelScope, _playback.value.track, _playback.value.positionMs)
            // Reflect the tapped track in the UI immediately (echo's onState corrects any stale metadata).
            _playback.value = _playback.value.copy(track = track.copy(albumArt = art), positionMs = 0)
            DownloadActions.armCapture(trackUri, track.durationMs)
            ThemeController.updateFromArt(art)
            checkLikedState(trackUri)
            canvas.fetch(trackUri)
            // A downloaded copy wins here too. This path plays a full second before the echo reaches
            // resolveAndPlay, so leaving the check to the echo means the CDN always gets there first
            // and a downloaded track streams anyway.
            if (playDownloaded(trackUri, title, artist, art)) {
                LokiLogger.i(TAG, "[InstantTap] downloaded copy started in ${System.currentTimeMillis() - t0}ms")
                return
            }
            // No downloaded copy: audio follows the server push, as the web player only resolves what the
            // state machine holds. The outgoing track stops now though (#845): the web player goes quiet the
            // moment the new track is in state. A re-tap of the streaming track is left alone, its echo
            // short-circuits on currentStreamUri and would not reload.
            if (trackUri != currentStreamUri) {
                isStreamLoading.value = true; stopPositionTicker()
                withContext(Dispatchers.Main) { MusicPlaybackService.instance?.stop() }
            }
            LokiLogger.i(TAG, "[InstantTap] no downloaded copy for $trackUri, audio follows the echo")
        } catch (e: Exception) {
            LokiLogger.w(TAG, "[InstantTap] optimistic play failed (${e.message}); echo path will handle it")
        }
    }

    // Tracks pending playlist picker. Always treated as a list so the same
    // picker dialog covers single-track adds (from TrackRow) and bulk adds
    // (from the album/playlist detail header).
    val pendingPlaylistTrackUris = MutableStateFlow<List<String>>(emptyList())
    val showPlaylistPicker = MutableStateFlow(false)
    val duplicateAdd = MutableStateFlow<DuplicateAdd?>(null)

    fun showPlaylistPickerForTrack(trackUri: String) { showPlaylistPickerForTracks(listOf(trackUri)) }

    fun showPlaylistPickerForTracks(trackUris: List<String>) {
        if (trackUris.isEmpty()) return
        pendingPlaylistTrackUris.value = trackUris
        showPlaylistPicker.value = true
    }

    fun skipToQueueIndex(index: Int) {
        if (RelayJam.remoteOnly) return
        if (engineOwnsPlayback) {
            viewModelScope.launch(Dispatchers.IO) { OfflinePlayer.jumpTo(index) }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val p = player ?: return@launch
                val track = _queue.value.getOrNull(index) ?: return@launch
                val uid = track.uid
                if (uid != null) {
                    LokiLogger.i(TAG, "QUEUE SKIP: index=$index, name=${track.name}, uri=${track.uri}, qid=${track.qid ?: uid}")
                    // Armed before the command so the file id cannot land before we are listening.
                    val fileIdDeferred = kotlinx.coroutines.CompletableDeferred<String>()
                    tapUri = track.uri
                    tapFileId = fileIdDeferred
                    val sentAt = System.currentTimeMillis()
                    // The row becomes the playing track at the tap, as a skip does; the library trims
                    // the queue the same instant, so the sheet moves with the tap and not with the echo.
                    applyOptimisticSkip(track)
                    // The qid names the exact entry, which is what tells a hand-queued row from a context row.
                    p.skipToTrack(track.qid ?: uid)
                    startTappedTrack(track, fileIdDeferred, sentAt)
                } else {
                    LokiLogger.w(TAG, "No UID for queue track, falling back to local advance")
                    val steps = minOf(index + 1, MAX_LOCAL_WALK)
                    if (index + 1 > MAX_LOCAL_WALK) {
                        LokiLogger.w(TAG, "Capped no-uid queue walk to $MAX_LOCAL_WALK of ${index + 1} steps; tap the row again to advance further")
                    }
                    repeat(steps) { p.localNext(); delay(300) }
                }
            } catch (e: Exception) { LokiLogger.e(TAG, "skipToQueueIndex", e) }
        }
    }

    fun addToQueue(trackUri: String) { addAllToQueue(listOf(trackUri)) }

    /**
     * Queue multiple tracks in a single Connect call. Used by the detail
     * header's "Add to Queue" action.
     */
    fun addAllToQueue(trackUris: List<String>) {
        if (trackUris.isEmpty()) return
        if (trackUris.all { RelayJam.redirect(RelayCommand(RelayCommand.ADD_TO_QUEUE, uri = it)) }) return
        viewModelScope.launch {
            try {
                val pc = player ?: return@launch
                queueWrite { pc.addToQueue(trackUris) }
                _errorMessage.tryEmit(UiMessage(R.string.added_to_queue))
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                LokiLogger.e(TAG, "addAllToQueue", e)
                _errorMessage.tryEmit(UiMessage(R.string.error_add_queue))
            }
        }
    }

    /** In-app EQ on: our screen owns the curve. Off: hand the user to their external EQ app. */
    fun openEqualizer(context: android.content.Context) {
        if (AppSettings.eqInApp) {
            navigateTo(Screen.EQUALIZER)
            return
        }
        try {
            context.startActivity(
                android.content.Intent(android.media.audiofx.AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)
                    .putExtra(android.media.audiofx.AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
                    .putExtra(
                        android.media.audiofx.AudioEffect.EXTRA_CONTENT_TYPE,
                        android.media.audiofx.AudioEffect.CONTENT_TYPE_MUSIC
                    )
            )
        } catch (e: Exception) {
            // No system EQ panel on this device; our own screen is the only thing we can offer.
            LokiLogger.w(TAG, "No external EQ panel: ${e.message}")
            navigateTo(Screen.EQUALIZER)
        }
    }

    fun openQueue() {
        _queueSheetVisible.value = true
        refreshQueue()
    }

    fun closeQueue() { _queueSheetVisible.value = false }

    fun openLyrics() {
        // The lyrics screen (via LyricsViewModel) fetches on its own from LaunchedEffect(track?.uri).
        navigateTo(Screen.LYRICS)
    }

    // Confined to Main. Hide entries until a fresh snapshot confirms the drained batch.
    internal val pendingQueueRemovals = linkedSetOf<String>()
    internal val pendingQueueSkips = linkedSetOf<String>()
    internal var queueSkipConfirmed = false
    internal var queueSkipRequest = 0L
    private var queueRemovalJob: Job? = null
    internal var queueReadGeneration = 0L
    internal val queueEditMutex = kotlinx.coroutines.sync.Mutex()
    internal var latestQueueView = kotify.api.playerstatus.QueueView.EMPTY

    /** Hide immediately and drain rapid swipes without overlapping queue read/write pairs. */
    fun removeFromQueue(track: TrackInfo) {
        if (engineOwnsPlayback) {
            OfflinePlayer.remove(track)
            AppMessages.show(R.string.removed_from_queue)
            return
        }
        val qid = track.qid ?: return
        val pc = player ?: return
        if (!pendingQueueRemovals.add(qid)) return
        queueReadGeneration++
        val before = _queue.value
        _queue.value = before.filterNot { it.qid == qid }
        if (before.take(_queuedCount.value).any { it.qid == qid }) _queuedCount.value -= 1
        AppMessages.show(R.string.removed_from_queue)
        if (queueRemovalJob?.isActive == true) return
        queueRemovalJob = viewModelScope.launch { drainQueueRemovals(pc) }
    }

    /** Move a queue entry to [toDisplayedIndex], the position the drag ended on; see [planQueueMove]. */
    fun moveQueueEntry(track: TrackInfo, toDisplayedIndex: Int) {
        if (engineOwnsPlayback) {
            OfflinePlayer.move(track, toDisplayedIndex)
            return
        }
        val pc = player ?: return
        val list = _queue.value
        val queued = _queuedCount.value
        val plan = when (val planned = planQueueMove(list, queued, track, toDisplayedIndex)) {
            is QueueMovePlan.Skip -> {
                LokiLogger.w(TAG, "Queue move: ${planned.reason}")
                return
            }
            is QueueMovePlan.Move -> planned
        }
        LokiLogger.i(TAG, "Queue move: ${track.name} ${plan.from} -> ${plan.target} (server ${plan.rawTarget}), queued=$queued")
        val anchorQid = list[plan.target].qid ?: return
        val placeAfterAnchor = plan.target > plan.from
        _queue.value = list.toMutableList().apply { add(plan.target, removeAt(plan.from)) }
        queueReadGeneration++

        viewModelScope.launch {
            val moved = try {
                sendQueueMove(pc, plan.qid, anchorQid, placeAfterAnchor)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LokiLogger.e(TAG, "moveQueueEntry ${track.name}", e)
                false
            }
            LokiLogger.i(TAG, "Queue move ${track.name} to ${plan.target} (server ${plan.rawTarget}): $moved")
            // Only resync when the server disagrees, so a good drag does not rebuild the list.
            if (!moved) refreshQueue()
        }
    }

    /** Decorated metadata by uri, so a queue that has been seen once costs no request to show again. */
    internal val decoratedByUri = mutableMapOf<String, kotify.api.song.DecoratedTrack>()

    /** Seed the queue, or resync it after a write the server disagreed with. */
    fun refreshQueue() {
        launchWithSession("refreshQueue") { sess ->
            val generation = withContext(Dispatchers.Main) { queueReadGeneration }
            val state = player?.getState() ?: return@launchWithSession
            withContext(Dispatchers.Main) {
                // A read started before a swipe or its confirmation must not undo that edit.
                if (generation == queueReadGeneration) {
                    applyQueue(kotify.api.playerstatus.queueViewOf(state), Song(sess))
                }
            }
        }
    }

    // Playback-context bridges: these read PlayerConnect / playingContext (playback-owned), then hand
    // off to DetailViewModel via DetailRoutes to open the resolved page.
    fun openAlbumFromCurrentTrack() {
        launchWithPlayer("openAlbumFromCurrentTrack") { pc ->
            val state = pc.getState() ?: return@launchWithPlayer
            val track = state.track ?: return@launchWithPlayer
            if (openShowOf(track)) return@launchWithPlayer
            val albumUri = track.albumUri?.takeIf { it.isNotBlank() }
                ?: state.context_uri?.takeIf { it.contains(":album:") }
            if (albumUri != null) {
                val albumId = albumUri.removePrefix("spotify:album:")
                DetailRoutes.openAlbum(albumId)
            } else {
                LokiLogger.w(TAG, "No album URI on current track")
            }
        }
    }

    /**
     * An episode has a show where a track has its artist and album, carried as `album_uri`, so both
     * lines under the title open it. False for anything that is not an episode with a show.
     */
    private fun openShowOf(track: kotify.api.playerstatus.PlayerTrack): Boolean {
        if (!track.uri.startsWith("spotify:episode:")) return false
        val showUri = track.albumUri?.takeIf { it.startsWith("spotify:show:") } ?: return false
        DetailRoutes.openShow(spfyId(showUri))
        return true
    }

    fun navigateToContext() {
        val ctx = playingContext.value ?: return
        val uri = ctx.uri ?: return
        when {
            uri.contains(":playlist:") -> DetailRoutes.openPlaylist(uri.substringAfter(":playlist:"))
            uri.contains(":album:") -> DetailRoutes.openAlbum(uri.substringAfter(":album:"))
            uri.contains(":artist:") -> DetailRoutes.openArtist(uri.substringAfter(":artist:"))
            uri.contains(":collection:tracks") -> DetailRoutes.openLikedSongs()
            uri.contains(":show:") -> DetailRoutes.openShow(uri.substringAfter(":show:"))
        }
    }

    fun openArtistFromCurrentTrack() {
        launchWithPlayer("openArtistFromCurrentTrack") { pc ->
            val state = pc.getState() ?: return@launchWithPlayer
            val track = state.track ?: return@launchWithPlayer
            if (openShowOf(track)) return@launchWithPlayer
            val artistUri = track.artistUri?.takeIf { it.isNotBlank() }
            if (artistUri != null) {
                val artistId = artistUri.removePrefix("spotify:artist:")
                DetailRoutes.openArtist(artistId)
            }
        }
    }

    fun likeSong(trackId: String) {
        if (_playback.value.track?.uri?.startsWith(LocalFiles.URI_PREFIX) == true) return
        launchWithSession("likeSong", R.string.error_like, R.string.added_to_liked_songs) { sess ->
            Song(sess).likeSong(trackId)
            likedChanged("spotify:track:$trackId", true)
        }
    }

    fun unlikeSong(trackId: String) {
        if (_playback.value.track?.uri?.startsWith(LocalFiles.URI_PREFIX) == true) return
        launchWithSession("unlikeSong", R.string.error_like, R.string.removed_from_liked_songs) { sess ->
            Song(sess).unlikeSong(trackId)
            likedChanged("spotify:track:$trackId", false)
        }
    }

    internal fun checkLikedState(trackUri: String): Job? {
        if (trackUri.startsWith(LocalFiles.URI_PREFIX)) return null
        if (lastLikeCheckUri.getAndSet(trackUri) == trackUri) return null
        // isLiked is the track-library check; it doesn't apply to podcast episodes (a different API).
        if (!trackUri.startsWith("spotify:track:")) {
            currentTrackLiked.value = false
            return null
        }
        return launchWithSession("checkLikedState") { sess ->
            val trackId = trackUri.removePrefix("spotify:track:")
            val liked = Song(sess).isLiked(trackId)
            // The track changed while asking: drop the answer, and let the track be asked about again
            // if it comes back, since the heart never got it.
            if (_playback.value.track?.uri == trackUri) {
                currentTrackLiked.value = liked
            } else {
                lastLikeCheckUri.compareAndSet(trackUri, null)
            }
        }
    }

    private suspend fun refreshState() {
        try {
            val state = player?.getState() ?: return
            updatePlaybackFromState(state)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { LokiLogger.e(TAG, "refreshState", e) }
    }

    /** Persist the canvas toggle (via AppSettings) and clear the current URL when turning it off. */
    fun setCanvasEnabled(enabled: Boolean, context: Context) {
        AppSettings.setCanvasEnabled(enabled, context)
        if (!enabled) canvasUrl.value = null
    }

    fun startService(context: Context) {
        ThemeController.setContext(context)
        serviceContext = context.applicationContext
        val intent = Intent(context, MusicPlaybackService::class.java)
        context.startForegroundService(intent)
    }

    /** What [ensureService] starts the player service with; set on the first start. */
    private var serviceContext: Context? = null

    /**
     * The player service, started again when it is gone. Android stops it while playback sits paused
     * in the background, and every play path reached it through `instance?.`, so after a long pause a
     * tap on play was swallowed without a trace and the cold start waited forever for a player that
     * did not exist. Its callbacks are wired again too, or onReady would never reach this model.
     */
    /** The playback service, started again if it was gone; for engines that play without a Connect stream. */
    suspend fun ensurePlaybackService(): MusicPlaybackService? = ensureService()

    private suspend fun ensureService(): MusicPlaybackService? {
        MusicPlaybackService.instance?.let { return it }
        val ctx = serviceContext ?: return null
        LokiLogger.w(TAG, "The player service was gone, starting it again")
        val started = runCatching { withContext(Dispatchers.Main) { startService(ctx) } }
            .onFailure { LokiLogger.e(TAG, "Could not start the player service again", it) }
            .isSuccess
        if (!started) return null
        MusicPlaybackService.serviceReady.first { it }
        withContext(Dispatchers.Main) { wireServiceControls() }
        return MusicPlaybackService.instance
    }

    fun updateAudioOutput(context: Context) {
        val output = detectActiveAudioOutput(context)
        audioOutputName.value = output.name
        audioOutputType.value = output.type
    }

    fun wireServiceControls() {
        val svc = MusicPlaybackService.instance ?: return
        wireTransportCallbacks(svc)
        wireNotificationButtonCallbacks(svc)
        wirePlaybackLifecycleCallbacks(svc)
    }

    /**
     * Audio focus moved, so report it to Spfy — and *only* report it.
     *
     * Both directions deliberately leave [_playback] and ExoPlayer alone, because the echo does that
     * work already: Spfy pushes the new state straight back, and [handleRemotePause]/[handleRemotePlay]
     * are what pause and resume the local player. Two earlier attempts got this wrong from opposite
     * sides. Driving the local player from here re-requested audio focus and took it back off the app
     * that had asked for it. Then merely pre-setting `isPaused = false` here was just as bad: the echo
     * arrives, [handleRemotePlay] finds the flag already cleared, its `isPaused` guard fails and the
     * audio never restarts — Spfy shows playing while the phone stays silent.
     *
     * Internal for the test rig.
     */
    private var pausedByFocusLoss = false

    internal fun handleAudioFocusPaused() {
        if (!isStreaming.value) return
        // Decided per loss: a permanent loss or an unplugged headphone never sees a regain, so a
        // value left over from one of those must not speak for the next loss.
        pausedByFocusLoss = !_playback.value.isPaused
        if (!pausedByFocusLoss) return
        launchWithPlayer("focusPaused") { p -> p.localPause(_playback.value.positionMs) }
    }

    /** Only a focus loss that paused us may resume us; a pause the user chose stays. */
    internal fun handleAudioFocusResumed() {
        if (!isStreaming.value || !pausedByFocusLoss) return
        pausedByFocusLoss = false
        launchWithPlayer("focusResumed") { p -> p.localResume(_playback.value.positionMs) }
    }

    /** Play / pause / skip / seek — forwarded through KotifyClient's local-device transport (uncapped). */
    private fun wireTransportCallbacks(svc: MusicPlaybackService) {
        // Explicit, not a toggle: a media session event that lands late (an earbud or focus echo of our
        // own change) would otherwise flip the state back, and in a relay jam that flip reaches the host.
        svc.onPlay = { resumePlayback() }
        svc.onPause = { pausePlayback() }
        svc.onAudioFocusPaused = { handleAudioFocusPaused() }
        svc.onAudioFocusResumed = { handleAudioFocusResumed() }
        // Same functions the on-screen buttons call, so a remote device gets its commands here too.
        svc.onSkipNext = { skipNext() }
        svc.onSkipPrevious = { skipPrevious() }
        svc.onSeek = { posMs -> seekTo(posMs) }
    }

    /** Like / shuffle / repeat buttons shown in the notification, plus their saved preferences. */
    private fun wireNotificationButtonCallbacks(svc: MusicPlaybackService) {
        val (left, right) = AppSettings.savedNotificationButtons(svc)
        svc.notificationLeftButton = left
        svc.notificationRightButton = right

        svc.onLikeToggle = lambda@{
            val track = _playback.value.track ?: return@lambda
            val trackId = track.uri.removePrefix("spotify:track:")
            if (currentTrackLiked.value) unlikeSong(trackId) else likeSong(trackId)
        }
        svc.onShuffleToggle = { toggleShuffle() }
        svc.onRepeatToggle = { cycleRepeat() }
    }

    /**
     * When the 1s silent ad clip ends, KotifyClient's engine normally advances off the ad on its own.
     * But if it stalls (COMMAND_FAILED, a slow post-ad reveal, a dealer drop) nothing advances and we're
     * stuck ON the ad until the user manually skips. Mirror the normal-track fallback: if we're STILL on
     * the ad after the grace window (isAd set AND no real track has taken over), force the advance —
     * the same local advance a manual skip does.
     */
    private fun armAdAdvanceWatchdog() {
        val armedEpoch = adEpoch
        val armedUri = currentStreamUri
        viewModelScope.launch(Dispatchers.IO) {
            try {
                delay(AD_ADVANCE_WATCHDOG_MS)
                if (adWatchdogShouldFire(armedEpoch, armedUri)) {
                    LokiLogger.w(TAG, "Ad advance didn't fire (still on the ad) — forcing local advance")
                    player?.forceAdvance()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { handleAdvanceFailure(e) }
        }
    }

    /**
     * True only when the ad this watchdog was armed for is still the current one and nothing has
     * advanced off it. [currentStreamUri] alone can't tell ads apart (the silent clip never sets it,
     * so it stays on the pre-ad track for the whole break), hence the [adEpoch] check: without it a
     * watchdog armed for the first of two back-to-back ads fires while the second is legitimately
     * playing and forces an advance the engine already made, eating a real track. Internal for tests.
     */
    internal fun adWatchdogShouldFire(armedEpoch: Long, armedUri: String?): Boolean =
        adEpoch == armedEpoch && _playback.value.isAd && currentStreamUri == armedUri

    /** Current ad generation; see [adWatchdogShouldFire]. Internal for tests. */
    internal fun currentAdEpoch(): Long = adEpoch

    /**
     * Whether the end-of-track grace should force an advance. It must not when anything else already
     * advanced: a new stream committed, audio is playing, or the ad epoch moved.
     *
     * That last test carries the weight. An ad break can span the whole grace window, and the other
     * two miss it entirely, because the silent clip never sets [currentStreamUri] (so it still reads
     * as the outgoing track) and the clip has already ended (so nothing is playing). The epoch moves
     * on every ad and on every real track's audio, so a change means the advance happened without us.
     * Observed live: a track ended at 15:01:42.5, two ads ran, the post-ad track's stream committed
     * 16ms after the grace expired, and the forced advance ate it. Internal for tests.
     */
    internal fun graceAdvanceShouldFire(endedUri: String?, armedEpoch: Long, exoPlaying: Boolean): Boolean {
        val newTrackLoaded = currentStreamUri != null && currentStreamUri != endedUri
        return !newTrackLoaded && !exoPlaying && adEpoch == armedEpoch
    }

    /**
     * The ad context ended: bump the generation so any watchdog armed for it can no longer fire.
     * Called both when a new ad supersedes the old one and when a real track's audio is announced.
     * Internal for tests.
     */
    internal fun leaveAdContext() { adEpoch++ }

    /**
     * ExoPlayer lifecycle events — track transitions, errors, end-of-track,
     * and the crucial onReady that completes the cold-start handoff.
     */
    private fun wirePlaybackLifecycleCallbacks(svc: MusicPlaybackService) {
        svc.onTrackTransition = transition@{
            // Listening along to a jam plays no Spfy stream, so there is nothing of Spfy's to pre-resolve.
            if (JamListenAlong.active.value) return@transition
            // ExoPlayer auto-advanced to the pre-buffered next track. The
            // WebSocket will push the new state; just pre-resolve the next one.
            viewModelScope.launch(Dispatchers.IO) {
                try { preResolveNextTrack() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { LokiLogger.e(TAG, "svc trackTransition", e) }
            }
        }
        svc.onPlaybackError = onError@{ errorCode ->
            if (JamListenAlong.active.value) {
                // The YouTube stream failed: the engine's next check loads the jam's track again. A
                // recovery here would resolve it from Spfy, which drops the account from the jam.
                LokiLogger.w(TAG, "ExoPlayer error $errorCode while listening along, left to the engine")
                JamListenAlong.playbackFailed()
                return@onError
            }
            // Preloaded and never played: dropped, and the play button cold starts it as before. Recovering
            // would resume Connect, which starts the music wherever it last played.
            if (preload.holds && !isStreaming.value) {
                LokiLogger.w(TAG, "[Warm] ExoPlayer error $errorCode on the preloaded track, dropped")
                preload.uri = null
                return@onError
            }
            if (engineOwnsPlayback) {
                LokiLogger.w(TAG, "ExoPlayer error $errorCode while offline, treating the track as ended")
                clearStream()
                viewModelScope.launch(Dispatchers.IO) { OfflinePlayer.ended() }
                return@onError
            }
            // Capture what was playing BEFORE clearing state — the recovery re-resolves this exact
            // track at this position. DRM license failures in particular are usually transient (a
            // throttled license endpoint), so we retry rather than going silent until the user taps.
            val failedUri = currentStreamUri
            val failedPos = _playback.value.positionMs
            val failedTrack = _playback.value.track
            LokiLogger.e(TAG, "ExoPlayer error: $errorCode on ${failedUri ?: "?"} @${failedPos}ms — attempting auto-recovery")
            clearStream()
            recovery?.second?.cancel()
            val job = viewModelScope.launch(Dispatchers.IO) { recoverFromPlaybackError(failedUri, failedPos, failedTrack) }
            recovery = failedUri to job
        }
        svc.onPlaybackEnded = onEnded@{
            // The YouTube copy ending is no reason to advance anything on Spfy; the jam's next track
            // reaches the engine through the cluster.
            if (JamListenAlong.active.value) return@onEnded
            // A relay guest: Kotify held at the end, and the host's next track is played instead.
            if (RelayJam.trackEnded()) return@onEnded
            if (engineOwnsPlayback) {
                viewModelScope.launch(Dispatchers.IO) { offline.trackEnded() }
                return@onEnded
            }
            // The silent ad clip ending is not a real track end: KotifyClient's engine clocks the
            // ad out and drives the post-ad advance itself. Forcing an advance here would skip a
            // real track. Ignore — the next real track's setMediaItem replaces the clip.
            if (_playback.value.isAd) {
                if (adSkipStartTs > 0) LokiLogger.i(TAG, "[AdTiming] silent clip ended (+${System.currentTimeMillis() - adSkipStartTs}ms from T0)")
                LokiLogger.d(TAG, "Silent ad clip ended — engine drives the post-ad advance")
                armAdAdvanceWatchdog()
                return@onEnded
            }
            if (maybeLoopRepeatTrack()) return@onEnded
            // Snapshot the URI that JUST ended. If a new track gets loaded
            // (currentStreamUri changes) before our timer fires, Spfy
            // already auto-advanced naturally — do NOT force-skip, that would
            // skip a song ahead and the audio/UI desync.
            //
            // Spfy's natural onTrackChange typically lands 0.9-1.5s after
            // ExoPlayer's STATE_ENDED. A 1s window was racing it by 50-150ms
            // and causing a double-skip when the natural advance arrived just
            // after the forced skipNext. AUTO_ADVANCE_GRACE_MS gives generous
            // headroom; the silent fallback only fires when Spfy Connect
            // genuinely fails to advance.
            val endedUri = currentStreamUri
            val armedEpoch = adEpoch
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    LokiLogger.i(TAG, "ExoPlayer ended — waiting ${AUTO_ADVANCE_GRACE_MS}ms for auto-advance...")
                    delay(AUTO_ADVANCE_GRACE_MS)
                    val exoPlaying = withContext(Dispatchers.Main) {
                        MusicPlaybackService.instance?.isPlaying() == true
                    }
                    if (!graceAdvanceShouldFire(endedUri, armedEpoch, exoPlaying)) {
                        val why = "stream=$currentStreamUri exoPlaying=$exoPlaying adEpoch=$adEpoch/$armedEpoch"
                        LokiLogger.d(TAG, "Auto-advance fired naturally ($why)")
                    } else {
                        // Advance locally (no skip command) so a slightly-late auto-advance (e.g. the
                        // post-ad track) resolves without burning a Free skip and hitting the cap.
                        LokiLogger.w(TAG, "Auto-advance didn't fire (still on $endedUri), forcing local advance")
                        player?.forceAdvance()
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { handleAdvanceFailure(e) }
            }
        }
        svc.onReady = {
            // Listening along: the engine's stream is ready, so its spinner stops; nothing else is ours to do.
            if (JamListenAlong.active.value) isStreamLoading.value = false else onStreamReady()
        }
    }

    /** ExoPlayer reached STATE_READY for the current stream. */
    private fun onStreamReady() {
        val now = System.currentTimeMillis()
        val playUrlToReady = if (playUrlAt > 0) now - playUrlAt else -1L
        val cmdToReady = if (lastCommandTs > 0) now - lastCommandTs else -1L
        LokiLogger.i(TAG, "[Timing-CDN] ExoPlayer ready — playUrl→ready=${playUrlToReady}ms, cmd→ready=${cmdToReady}ms")
        if (currentStreamUri?.startsWith("spotify:ad:") == false) logAdSkipDone()
        // A track reached STATE_READY — maybe refill the transient-error retry budget.
        refillRetryBudgetOnReady(currentStreamUri)

        if (coldStartPending) {
            // Cold-start sync: ExoPlayer was loaded with startPositionMs and
            // playWhenReady=true, so by the time onReady fires audio is already
            // producing at the right position. We just need to:
            //   1. Tell Spfy Connect to resume (so other clients show us playing)
            //   2. Update the UI playing state and start the position ticker
            //   3. Hide the loading spinner
            val pos = MusicPlaybackService.instance?.getCurrentPosition() ?: _playback.value.positionMs
            LokiLogger.i(TAG, "[ColdStart] ExoPlayer producing at ${pos}ms — resuming Spfy Connect")
            coldStartPending = false
            // Cold start done: audio is producing and we're about to resume Connect, so real
            // remote pauses (e.g. from another device) must apply again.
            suppressRemotePause = false
            _playback.value = _playback.value.copy(isPlaying = true, isPaused = false, positionMs = pos)
            startPositionTicker()
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    fallbackResume()
                } finally {
                    isStreamLoading.value = false
                }
            }
        } else {
            // Offline the index may not have known the length; the open file does.
            if (engineOwnsPlayback) OfflinePlayer.durationKnown(MusicPlaybackService.instance?.loadedDurationMs() ?: 0L)
            // A stream loaded without playWhenReady (a paused hand-back) is ready but silent; the
            // state is paused and stays paused, so Connect is told nothing.
            if (MusicPlaybackService.instance?.playWhenReady() == false) {
                isStreamLoading.value = false
                return
            }
            _playback.value = _playback.value.copy(isPlaying = true, isPaused = false)
            startPositionTicker()
            // A hand-back is already playing as far as the server knows; resuming it again would
            // only report a state we are not in.
            val resumeConnect = shouldResumeConnectOnReady() && !handBackPending && !localPlayback.value
            if (handBackPending) {
                handBackPending = false
                isStreamLoading.value = false
            }
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    if (resumeConnect) player?.resume()
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * Media-endpoint file id, gated to what the account can actually license. The media endpoint
     * returns the highest offered quality (often MP4_256, format 11), but a FREE account can only get
     * a Widevine license for MP4_128 (format 10) — handing its CDM a premium file id yields
     * ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED mid-track. Return the media file id only for premium
     * accounts or a free-safe MP4_128; otherwise null so the caller relies on the connect-state file
     * id (the account's entitled quality). Fixes the regression from self-resolving the echo path via
     * the media endpoint.
     */
    internal suspend fun safeMediaFileId(trackUri: String): String? {
        val entries = cdnResolver?.resolveMediaEntries(trackUri).orEmpty()
        if (entries.isEmpty()) return null
        // Premium: take the highest quality the manifest offers (first entry). Free: the CDM can only
        // license MP4_128, so pick the free-safe format-10 (or 12=128-dual) entry the manifest also
        // carries; if it offers only premium formats, return null so we rely on the connect-state id.
        if (_account.value.isPremium) return entries.first().first
        val free = entries.firstOrNull { it.second == "10" || it.second == "12" }
        if (free == null) {
            LokiLogger.i(TAG, "No free-tier (MP4_128) media file id for $trackUri; deferring to connect-state")
        }
        return free?.first
    }

    /** Diagnostic: log the final ad-skip delta once the post-ad real track's audio is producing. */
    private fun logAdSkipDone() {
        if (adSkipStartTs <= 0) return
        LokiLogger.i(TAG, "[AdTiming] post-ad audio PRODUCING (+${System.currentTimeMillis() - adSkipStartTs}ms from T0) — skip done")
        adSkipStartTs = 0L
    }

    /** Test seam: set the account's premium flag so [safeMediaFileId] can be exercised. */
    internal fun setPremiumForTest(premium: Boolean) { _account.value = _account.value.copy(isPremium = premium) }

    /**
     * Test seam: simulate being inside the cold-start window (or reconnect) where [suppressRemotePause]
     * is held, so [handleRemotePause] must ignore the self-inflicted restore_paused echo.
     */
    internal fun setSuppressRemotePauseForTest(suppress: Boolean) { suppressRemotePause = suppress }

    /**
     * Test seam: simulate another Connect device holding playback, so [togglePlayPause] must issue a
     * remote command instead of a local state report / cold start.
     */
    internal fun setForeignDeviceActiveForTest(active: Boolean) { foreignDeviceActive = active }

    /**
     * Test seam: await the in-flight transport command. [togglePlayPause] and friends launch on
     * [Dispatchers.IO], so assertions would otherwise race the coroutine.
     */
    internal suspend fun awaitCommandForTest() {
        commandJob?.join()
    }

    /** Poll every 100ms up to [maxAttempts] times, returning as soon as [ready] is true (or attempts run
     *  out). Used to wait briefly for a state-machine file id / external url that races onTrackChange. */
    private suspend fun pollFor(maxAttempts: Int, ready: () -> Boolean) {
        for (i in 1..maxAttempts) {
            delay(100)
            if (ready()) return
        }
    }

    /**
     * The file id to resolve [trackUri] with. [eventFileId] is the state machine's own answer and wins.
     * [latestFileId] only stands in when it is known to be this track's: taken unconditionally it is
     * whatever song was last seen, and the pre-resolved-CDN check then compares that id against itself
     * and can never fail. Measured live on 2026-09-01 — a change to Sugar carried no file id and loaded
     * Heartwave's audio under Sugar's name.
     */
    internal fun fileIdForTrack(eventFileId: String?, trackUri: String): String? =
        eventFileId ?: latestFileId?.takeIf { latestFileUri == null || latestFileUri == trackUri }

    /**
     * Acquire the Spfy-CDN [SpfyStream] for [trackUri]: reuse the pre-resolved next-track CDN URL
     * when its file id matches, else wait for the state-machine file id (up to ~1.5s), self-resolve if
     * still absent, and resolve mirrors. Throws if the resolver is uninitialised or no file id is
     * available — the caller's try/catch falls through to the third-party CDN on any throw.
     */
    private suspend fun resolveSpfyCdnStream(
        event: kotify.api.playerstatus.TrackChangeEvent,
        trackUri: String
    ): SpfyStream {
        val resolver = cdnResolver ?: throw IllegalStateException("CdnResolver not initialized")

        // Match on the file id, NOT the track URI. Spotify relinks tracks: the local state machine and
        // the cluster routinely name the same recording with different URIs (verified live — three
        // diverging pairs each loaded the identical song). Requiring the URIs to be equal treated that
        // as a mismatch, discarded a valid pre-resolved id and dropped playback to the third-party CDN.
        // The file id itself identifies the audio, so it is the thing worth checking.
        val currentFileId = fileIdForTrack(event.currentFileId, trackUri)
        val cachedCdnUrl = if (currentFileId != null && nextCdnFileId == currentFileId) nextCdnUrl else null
        return if (cachedCdnUrl != null) {
            LokiLogger.i(TAG, "SpfyCDN: Using pre-resolved CDN URL (fileId=$currentFileId)")
            nextCdnUrl = null
            nextCdnFileId = null
            resolver.buildStreamForCachedUrl(cachedCdnUrl, currentFileId)
        } else {
            // Same pairing rule as above: a file id from the state machine is only ours if it was
            // issued for this track.
            var fileId = currentFileId
            if (fileId == null) {
                // Wait for onPlaybackId — the state machine pushes the account's ENTITLED file id
                // (MP4_128 on free). Give it real time before self-resolving, because the media
                // endpoint below only offers premium MP4_256 on many accounts, which a free CDM
                // can't license. Cheap: only runs when the cluster hasn't supplied a file id yet.
                LokiLogger.d(TAG, "SpfyCDN: Waiting for state-machine file ID...")
                // Wait for this track's id. The id of the track that was loading when the user skipped
                // is still there and satisfied a plain null check at once, so the skip played that one.
                pollFor(15) { fileIdForTrack(null, trackUri) != null }
                fileId = fileIdForTrack(null, trackUri)
            }
            // Still null: self-resolve. Use the media endpoint only when the file id is
            // licensable for this account (see safeMediaFileId), else metadata/4/track.
            if (fileId == null) {
                LokiLogger.i(TAG, "SpfyCDN: No file ID from state machine, self-resolving...")
                fileId = safeMediaFileId(trackUri) ?: resolver.fetchFileIdFromMetadata(trackUri)
                if (fileId != null) {
                    LokiLogger.i(TAG, "SpfyCDN: Got file ID from self-resolve: $fileId")
                    latestFileId = fileId
                    latestFileUri = trackUri
                }
            }
            if (fileId == null) {
                throw IllegalStateException("No file ID available")
            }
            LokiLogger.i(TAG, "SpfyCDN: Resolving fileId=$fileId")
            val resolved = resolver.resolveForFileId(fileId)
            LokiLogger.i(TAG, "SpfyCDN: Resolved ${resolved.mirrorCount} mirrors")
            resolved
        }
    }

    /**
     * Start a tapped queue row as soon as its file id arrives, rather than waiting for the dealer to
     * echo back a track change we caused ourselves.
     *
     * Cold start solved the same problem the same way: wait on a deferred the file id completes, not
     * on the echo. If the id does not turn up we fall through and the echo handles it as before, so
     * the slow path is still there for when this one cannot help.
     */
    private suspend fun startTappedTrack(
        track: TrackInfo,
        fileIdDeferred: kotlinx.coroutines.CompletableDeferred<String>,
        sentAt: Long,
    ) {
        val fileId = kotlinx.coroutines.withTimeoutOrNull(TAP_FILE_ID_TIMEOUT_MS) { fileIdDeferred.await() }
        tapUri = null
        tapFileId = null
        if (fileId == null) {
            LokiLogger.w(TAG, "[QueueTap] no file id in ${TAP_FILE_ID_TIMEOUT_MS}ms, leaving it to the echo")
            return
        }
        LokiLogger.i(
            TAG,
            "[QueueTap] file id for ${track.name} after ${System.currentTimeMillis() - sentAt}ms, " +
                "loading without waiting for the echo"
        )
        earlyLoadedUri = track.uri
        val event = kotify.api.playerstatus.TrackChangeEvent(
            previous = _playback.value.track?.uri,
            current = kotify.api.playerstatus.PlayerTrack(
                uri = track.uri,
                uid = track.uid,
                provider = null,
                name = track.name,
                artistName = track.artist,
                artistUri = null,
                albumName = track.albumName,
                albumUri = null,
                durationMs = track.durationMs,
                isExplicit = false,
                imageUrl = track.albumArt,
                imageSmallUrl = track.albumArt,
                imageLargeUrl = track.albumArt,
                contextUri = playingContext.value?.uri,
            ),
            currentFileId = fileId,
        )
        recovery?.second?.cancel()
        resolveJob?.cancel()
        resolveJob = viewModelScope.launch(Dispatchers.IO) { resolveAndPlay(event) }
    }

    private suspend fun resolveAndPlay(event: kotify.api.playerstatus.TrackChangeEvent) {
        preload.cancel()
        val resolveStart = System.currentTimeMillis()
        val current = event.current ?: return
        val trackUri = current.uri
        LokiLogger.i(TAG, "[Timing] resolveAndPlay start for $trackUri (${resolveStart - lastCommandTs}ms after CMD)")
        if (trackUri.startsWith("spotify:ad:")) {
            // KotifyClient owns ad handling (lifecycle reporting + audio
            // suppression). The app must not skip or play ads — just ignore.
            LokiLogger.i(TAG, "[Ad] ignoring ad track in resolveAndPlay: $trackUri")
            return
        }
        if (trackUri == currentStreamUri) {
            isStreamLoading.value = false
            // The instant-tap path already loaded this track and armed its capture from the tapped row,
            // which carries no duration on the Search and home-feed paths. This echo is the first thing
            // that knows the real length, and armCapture stands a too-long capture down rather than
            // letting it fill a 69MB buffer it can never complete. It leaves a valid one armed.
            DownloadActions.armCapture(trackUri, current.durationMs)
            return
        }
        // NOTE: do NOT set currentStreamUri here. We commit to it on success only,
        // otherwise a failed resolve poisons the cache and the next attempt at
        // the same track short-circuits the equality check above and never loads.

        val title = current.name.ifBlank { "Unknown" }
        val artist = current.displayArtist()

        isStreamLoading.value = true
        isNextReady.value = false
        stopPositionTicker()
        // A real track is loading — the queue moved on, so any advance we'd armed for a reconnect
        // retry is now satisfied. Clear it so a later reconnect can't double-advance past this track.
        advancePendingReconnect = false

        // Don't stop the old song — let it keep playing until the new one is ready.
        // ExoPlayer's setMediaItem() in playUrl/playDrmUrl will seamlessly replace it.
        // Pause Spfy so it doesn't advance while we resolve the stream
        // Skip for Spfy CDN — we want Spfy to keep showing us as "playing"
        if (AppSettings.preferredAudioSource.value != null) {
            try { player?.pause() } catch (_: Exception) {}
        }
        // The outgoing track is still in state here, which is the one moment we know how far it got.
        DownloadActions.autoSaveIfListenedThrough(viewModelScope, _playback.value.track, _playback.value.positionMs)

        val art = normalizeSpfyImageUrl(current.imageLargeUrl ?: current.imageUrl)

        // Update UI with new track info immediately — audio will follow in ~100ms
        val newTrack = TrackInfo(
            uri = trackUri, uid = current.uid, name = title, artist = artist, albumArt = art,
            albumName = current.albumName,
            durationMs = if (current.durationMs > 0) current.durationMs else _playback.value.durationMs
        )
        _playback.value = _playback.value.copy(track = newTrack, positionMs = 0)
        // Then hand the capture buffer to the incoming track. Ordered after the save above, which
        // still needs the outgoing track's samples, and after newTrack, whose duration decides
        // whether the buffer can hold it at all.
        DownloadActions.armCapture(trackUri, newTrack.durationMs)
        ThemeController.updateFromArt(art)
        checkLikedState(trackUri)
        canvas.fetch(trackUri)

        // Podcast episodes always resolve through Spfy — they are not on the third-party music CDNs
        // (Qobuz/Deezer/YouTube), so we must never fall back to that chain for them. Hosted episodes
        // carry a Spfy file id (Widevine, same as a track); external/RSS episodes carry a direct
        // https url surfaced via onExternalUrl. resolveAndPlayEpisode handles both and returns.
        if (trackUri.startsWith("spotify:episode:")) {
            resolveAndPlayEpisode(trackUri, event, title, artist, art, resolveStart)
            return
        }

        // Both fast paths skip resolving entirely; sharing one exit keeps this function's returns down.
        if (playDownloaded(trackUri, title, artist, art) || playPreResolved(trackUri, title, artist, art)) {
            return
        }

        playInOrder(event, trackUri, title, artist, art, resolveStart)
    }

    /** [trackUri] from the first source in the user's order that has it, else on to the next track. */
    internal suspend fun playInOrder(
        event: TrackChangeEvent, trackUri: String, title: String, artist: String, art: String?, resolveStart: Long,
    ) {
        val order = AppSettings.sourceOrder.value
        LokiLogger.i(TAG, "Resolving stream for $trackUri (sources=$order)")
        // Each source in the user's order until one has it (#1132). Only sources they switched on are
        // asked, so a chosen source is still never swapped for one they did not pick (#480).
        for ((index, source) in order.withIndex()) {
            val played = when (source) {
                AppSettings.SOURCE_SPFY -> playFromSpfyCdn(event, trackUri, title, artist, art, resolveStart, last = index == order.lastIndex)
                else -> resumeLoader.playFromSource(event, trackUri, source, title, artist, art)
            }
            // A lookup cancelled by a skip stops here: it must not clear the new track's spinner, ask the
            // next source, or stop the playing song and count a miss for a track nobody waits for.
            currentCoroutineContext().ensureActive()
            if (played) {
                isStreamLoading.value = false
                // Spfy's stream pre-resolves on its own; a file source's next track is looked up here, or
                // the next button spins for good.
                if (source != AppSettings.SOURCE_SPFY) preResolveNextTrack()
                return
            }
        }
        noSourceHasIt(trackUri)
    }

    /**
     * Spfy's own Widevine stream. False when it failed and a later source is to be tried; the last
     * source in the order owns the outcome, and recovers as Spfy always did: a fresh resolve, then a skip.
     */
    private suspend fun playFromSpfyCdn(
        event: TrackChangeEvent, trackUri: String, title: String, artist: String, art: String?, resolveStart: Long, last: Boolean,
    ): Boolean {
        try {
            val stream = resolveSpfyCdnStream(event, trackUri)
            // DRM: must stop old player to close the Widevine session cleanly.
            // Unlike non-DRM, we can't seamlessly replace — each track needs its own license.
            withContext(Dispatchers.Main) {
                MusicPlaybackService.instance?.stop()
            }
            playUrlAt = System.currentTimeMillis()
            val coldStart = coldStartPending
            withContext(Dispatchers.Main) {
                MusicPlaybackService.instance?.playDrmUrl(
                    stream.cdnUrl, stream.certificate, title, artist, art,
                    startPlaying = !coldStart,
                    pssh = stream.pssh,
                )
            }
            commitStream(trackUri, SPFY_CDN_PROVIDER)
            isStreamLoading.value = false
            LokiLogger.i(TAG, "[Timing] resolveAndPlay DRM loaded in ${System.currentTimeMillis() - resolveStart}ms (${System.currentTimeMillis() - lastCommandTs}ms total from CMD)")
            preResolveNextTrack()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!last) {
                LokiLogger.w(TAG, "Spfy CDN failed for $trackUri: ${e.message}, trying the next source")
                return false
            }
            LokiLogger.w(TAG, "Spfy CDN failed for $trackUri: ${e.message} — recovering")
            isStreamLoading.value = false
            recoverFromPlaybackError(trackUri, 0L, TrackInfo(uri = trackUri, name = title, artist = artist, albumArt = art))
            return true
        }
    }

    /** Every source in the order missed the track: stop, and move on rather than sit in silence. */
    private suspend fun noSourceHasIt(trackUri: String) {
        LokiLogger.e(TAG, "Stream resolve failed: no source in ${AppSettings.sourceOrder.value} has $trackUri")
        MusicPlaybackService.instance?.stop()
        isStreaming.value = false
        streamProvider.value = null
        isStreamLoading.value = false
        skipUnmatchedTrack(trackUri)
    }

    /** Plays the stream pre-resolved for this track, if there is one. */
    private suspend fun playPreResolved(trackUri: String, title: String, artist: String, art: String?): Boolean {
        val url = nextStreamUrl ?: return false
        if (nextTrackInfo?.uri != trackUri) return false
        LokiLogger.i(TAG, "Using pre-resolved stream for $trackUri")
        // Don't resume Spfy yet — onReady callback will sync after ExoPlayer buffers
        playUrlAt = System.currentTimeMillis()
        MusicPlaybackService.instance?.playUrl(
            url, title, artist, art, headers = nextStreamHeaders,
            cacheKey = cacheKeyFor(trackUri, nextStreamProvider)
        )
        commitStream(trackUri, nextStreamProvider)
        isStreamLoading.value = false
        nextStreamUrl = null
        nextTrackInfo = null
        nextStreamProvider = null
        nextStreamHeaders = emptyMap()
        preResolveNextTrack()
        return true
    }

    /**
     * A downloaded copy still resolves and licenses like a stream (about 10 KB, no audio), so the
     * server sees what it sees for the web player and the telemetry stays truthful.
     */
    private suspend fun licenseLocalCopy(trackUri: String) {
        val resolver = cdnResolver ?: return
        val fileId = fileIdForTrack(null, trackUri) ?: return
        try {
            val stream = resolver.resolveForFileId(fileId)
            if (stream.pssh == null) return
            val ms = resolver.license(stream)
            player?.reportStreamResolved(
                kotify.api.playerstatus.StreamInfo(
                    fileId, stream.cdnUrls, msResolveLatency = stream.msResolveLatency, msLicenseLatency = ms
                )
            )
            LokiLogger.i(TAG, "Licensed downloaded copy of $trackUri in ${ms}ms")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LokiLogger.w(TAG, "Licensing downloaded copy of $trackUri failed: ${e.message}")
        }
    }

    /**
     * Plays a downloaded copy. Runs before the Spfy branch, which returns without ever reaching the
     * resolver, so a downloaded track plays from disk whatever the selected source is.
     */
    private suspend fun playDownloaded(trackUri: String, title: String, artist: String, art: String?): Boolean {
        val local = AudioSourceResolver.localOrNull(trackUri, title, artist) as? StreamResult.Success
            ?: return false
        withContext(Dispatchers.Main) { MusicPlaybackService.instance?.stop() }
        playUrlAt = System.currentTimeMillis()
        val coldStart = coldStartPending
        withContext(Dispatchers.Main) {
            // Nothing to record: the file is already on disk, so recording it would pay a ~69MB buffer
            // and a memcpy of every decoded buffer to re-derive what we are playing from.
            MusicPlaybackService.instance?.stopCapture()
            MusicPlaybackService.instance?.playUrl(local.info.url, title, artist, art, startPlaying = !coldStart)
        }
        commitStream(trackUri, AudioSourceResolver.LOCAL_PROVIDER)
        isStreamLoading.value = false
        LokiLogger.i(TAG, "Playing downloaded copy of $trackUri")
        viewModelScope.launch(Dispatchers.IO) { licenseLocalCopy(trackUri) }
        preResolveNextTrack()
        return true
    }

    /**
     * Downloads whatever is playing. Progress and the result are reported through the notification,
     * since there is nowhere else to put them while the user is on another screen.
     */
    fun downloadCurrentTrack(context: android.content.Context) { downloadTrack(_playback.value.track ?: return, context) }

    fun downloadTrack(track: TrackInfo, context: android.content.Context) = DownloadActions.downloadTrack(viewModelScope, track, context)
    fun cancelDownload(id: Int) = DownloadActions.cancel(id)
    fun downloadTracks(
        tracks: List<TrackInfo>,
        context: android.content.Context,
        contextUri: String? = null,
        contextName: String? = null,
        contextType: String? = null,
        contextImageUrl: String? = null,
    ) = DownloadActions.downloadTracks(viewModelScope, tracks, context, contextUri, contextName, contextType, contextImageUrl)
    fun removeDownload(trackUri: String) = DownloadActions.removeDownload(viewModelScope, trackUri)

    /**
     * Skip rather than sit in silence, bounded by the playback-error budget so a run of unmatched
     * tracks cannot race through the queue. The budget resets on the next successful onReady.
     */
    private suspend fun skipUnmatchedTrack(trackUri: String) {
        if (playbackErrorRetries >= MAX_PLAYBACK_ERROR_RETRIES) {
            LokiLogger.w(TAG, "[Source] $MAX_PLAYBACK_ERROR_RETRIES unmatched in a row, stopping")
            playbackErrorRetries = 0
            return
        }
        playbackErrorRetries++
        val pc = player ?: return
        LokiLogger.w(TAG, "[Source] no match for $trackUri, skipping ($playbackErrorRetries/$MAX_PLAYBACK_ERROR_RETRIES)")
        try {
            pc.localNext()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LokiLogger.e(TAG, "[Source] skip failed: ${e.message}")
        }
    }

    /**
     * Resolve + play an episode via soundfinder (`soundfinder/v1/unauth/episode`), the web player's
     * episode path. Passthrough episodes stream their direct DRM-free url (no Widevine); hosted
     * episodes resolve the Widevine file id with the corrected v2 seektable PSSH. Returns true if
     * playback started; false (after logging) to fall back to the state-machine path.
     */
    internal suspend fun resolveEpisodeViaSoundfinder(
        trackUri: String, title: String, artist: String, art: String?, resolveStart: Long
    ): Boolean {
        val resolver = cdnResolver ?: return false
        val episodeId = trackUri.removePrefix("spotify:episode:")
        return try {
            val ep = resolver.resolveEpisode(episodeId)
            val coldStart = coldStartPending
            val passthroughUrl = ep?.passthroughUrl?.takeIf { ep.isPassthrough }
            val fileId = ep?.fileId
            when {
                // Passthrough: the show's original DRM-free url, streamed as-is.
                passthroughUrl != null -> {
                    withContext(Dispatchers.Main) { MusicPlaybackService.instance?.stop() }
                    playUrlAt = System.currentTimeMillis()
                    withContext(Dispatchers.Main) {
                        MusicPlaybackService.instance?.playUrl(passthroughUrl, title, artist, art, startPlaying = !coldStart, headers = emptyMap())
                    }
                    commitStream(trackUri, "Podcast")
                    LokiLogger.i(TAG, "[Episode] passthrough (direct, no DRM) for $trackUri in ${System.currentTimeMillis() - resolveStart}ms")
                    true
                }
                // Hosted: Widevine file id -> CDN + v2 PSSH + license, played like a track.
                fileId != null -> {
                    latestFileId = fileId
                    val stream = resolver.resolveForFileId(fileId)
                    withContext(Dispatchers.Main) { MusicPlaybackService.instance?.stop() }
                    playUrlAt = System.currentTimeMillis()
                    withContext(Dispatchers.Main) {
                        MusicPlaybackService.instance?.playDrmUrl(
                            stream.cdnUrl, stream.certificate, title, artist, art,
                            startPlaying = !coldStart, pssh = stream.pssh,
                        )
                    }
                    commitStream(trackUri, SPFY_CDN_PROVIDER)
                    LokiLogger.i(TAG, "[Episode] soundfinder hosted DRM loaded in ${System.currentTimeMillis() - resolveStart}ms")
                    true
                }
                else -> false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LokiLogger.e(TAG, "[Episode] soundfinder path failed for $trackUri, falling back", e)
            false
        }
    }


    /**
     * Resolve + play a podcast episode. Two shapes, both fed from the same connect-state/track-playback
     * state machine (never third-party):
     *  - **Hosted** (Spfy-hosted): carries a Spfy file id (via onPlaybackId / cluster state) →
     *    Widevine CDN, identical to a track.
     *  - **External/RSS**: no file id; a direct https audio url surfaced via onExternalUrl → streamed
     *    as-is, no DRM.
     * onPlaybackId / onExternalUrl race onTrackChange, so we wait briefly for either to arrive. On
     * failure we stop cleanly — we do NOT fall back to the third-party music CDN (wrong for podcasts).
     */
    internal suspend fun resolveAndPlayEpisode(
        trackUri: String,
        event: kotify.api.playerstatus.TrackChangeEvent,
        title: String,
        artist: String,
        art: String?,
        resolveStart: Long
    ) {
        try {
            // Primary path: resolve the episode directly via soundfinder (what the web player does).
            // Passthrough episodes hand back a direct DRM-free url (skip Widevine entirely); hosted
            // episodes carry a Widevine file id we resolve with the corrected v2 seektable PSSH. This
            // avoids racing the state machine and fixes DRM_LICENSE_ACQUISITION_FAILED on podcasts.
            if (resolveEpisodeViaSoundfinder(trackUri, title, artist, art, resolveStart)) return

            // Only this episode's id: the last one seen may be the track that was still loading (#712).
            var fileId = fileIdForTrack(event.currentFileId, trackUri)
            var externalUrl = externalUrlByUri[trackUri]
            if (fileId == null && externalUrl == null) {
                // Either callback can land just after onTrackChange — give them a moment.
                pollFor(8) { fileIdForTrack(null, trackUri) != null || externalUrlByUri[trackUri] != null }
                fileId = fileIdForTrack(null, trackUri)
                externalUrl = externalUrlByUri[trackUri]
            }

            // External/RSS: direct https url, no DRM. Stream it as-is.
            if (fileId == null && externalUrl != null) {
                val coldStart = coldStartPending
                withContext(Dispatchers.Main) { MusicPlaybackService.instance?.stop() }
                playUrlAt = System.currentTimeMillis()
                withContext(Dispatchers.Main) {
                    MusicPlaybackService.instance?.playUrl(
                        externalUrl, title, artist, art, startPlaying = !coldStart, headers = emptyMap()
                    )
                }
                commitStream(trackUri, "Podcast (RSS)")
                LokiLogger.i(TAG, "[Episode] streaming external/RSS url for $trackUri")
                return
            }

            // Hosted: Spfy file id → Widevine, exactly like a track.
            if (fileId != null) {
                val resolver = cdnResolver ?: throw IllegalStateException("CdnResolver not initialized")
                latestFileId = fileId
                val stream = resolver.resolveForFileId(fileId)
                val coldStart = coldStartPending
                withContext(Dispatchers.Main) { MusicPlaybackService.instance?.stop() }
                playUrlAt = System.currentTimeMillis()
                withContext(Dispatchers.Main) {
                    MusicPlaybackService.instance?.playDrmUrl(
                        stream.cdnUrl, stream.certificate, title, artist, art,
                        startPlaying = !coldStart, pssh = stream.pssh,
                    )
                }
                commitStream(trackUri, SPFY_CDN_PROVIDER)
                LokiLogger.i(TAG, "[Episode] hosted DRM loaded in ${System.currentTimeMillis() - resolveStart}ms")
                return
            }

            // Neither shape resolved — fail cleanly. No third-party fallback for podcasts.
            LokiLogger.e(TAG, "[Episode] no audio for $trackUri (no file id, no external url)")
            withContext(Dispatchers.Main) { MusicPlaybackService.instance?.stop() }
            isStreaming.value = false
            streamProvider.value = null
        } catch (e: Exception) {
            LokiLogger.e(TAG, "[Episode] resolve failed for $trackUri", e)
            isStreaming.value = false
        } finally {
            isStreamLoading.value = false
            // Every path above returns from inside the try, so this is the one place they all pass.
            preResolveNextTrack()
        }
    }

    /**
     * Spfy lists this phone as playing when the session comes up. With nothing audible here that is left
     * over from a process that was killed, and a start comes up paused, as the official phone apps do (#1032).
     */
    internal suspend fun settleStartPlaying(state: PlayerStateData) {
        val audible = withContext(Dispatchers.Main) { MusicPlaybackService.instance?.isPlaying() == true }
        if (audible) {
            resolveCurrentTrack(state)
        } else {
            LokiLogger.i(TAG, "Spfy still lists this phone as playing after a start, pausing")
            pausePlayback()
        }
    }

    private fun resolveCurrentTrack(state: PlayerStateData) {
        val track = state.track ?: return
        val uri = track.uri
        if (uri == currentStreamUri) return
        // Podcast episodes never resolve via the third-party music CDN this path uses. If an episode is
        // already playing on the active device at init, let the state-machine callbacks + resolveAndPlay
        // drive it (they carry the file id / external url) rather than doing a futile third-party lookup.
        if (uri.startsWith("spotify:episode:")) {
            LokiLogger.d(TAG, "resolveCurrentTrack: skipping third-party resolve for episode $uri")
            return
        }
        // NOTE: do NOT set currentStreamUri here. Setting it before the resolve
        // succeeds poisons future attempts: if the resolve fails (rate limit, no
        // CDN match, network error) the URI sticks and the next time the user
        // tries to play this track, resolveAndPlay's `if (trackUri == currentStreamUri)`
        // short-circuits and nothing ever loads. Set it on success only.
        isStreamLoading.value = true
        isNextReady.value = false
        val startPositionMs = state.position_as_of_timestamp
        _playback.value = _playback.value.copy(positionMs = startPositionMs)
        stopPositionTicker()

        val shouldPlay = state.isActuallyPlaying
        val trackId = uri.removePrefix("spotify:track:")
        val title = track.name.ifBlank { null }
        val artist = track.artistName?.ifBlank { null }
        val searchQuery = listOfNotNull(artist, title).joinToString(" ").takeIf { it.isNotBlank() }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val art = normalizeSpfyImageUrl(track.imageLargeUrl ?: track.imageUrl)

                val result = AudioSourceResolver.byQuery(uri, searchQuery, title, artist, track.durationMs)
                when (result) {
                    is StreamResult.Success -> {
                        playUrlAt = System.currentTimeMillis()
                        MusicPlaybackService.instance?.playUrl(
                            result.info.url,
                            title ?: "Unknown",
                            artist ?: "Unknown",
                            art,
                            startPlaying = shouldPlay,
                            // The lossless relays gate their stream on an API key they hand back with
                            // the url, so a request without it is turned away (#504). Every other
                            // resolve path passes these on; this one adopting what was already playing
                            // was the one that did not, which is why a cold start into a lossless
                            // track failed where tapping the same track worked.
                            headers = result.info.headers,
                        )
                        commitStream(uri, result.info.provider)
                        LokiLogger.i(TAG, "Initial stream: ${result.info.provider} (playing=$shouldPlay)")
                    }
                    is StreamResult.Failure -> {
                        LokiLogger.e(TAG, "resolveCurrentTrack: stream resolution failed: ${result.message}")
                        isStreaming.value = false
                        streamProvider.value = null
                    }
                }
            } catch (e: Exception) {
                LokiLogger.e(TAG, "resolveCurrentTrack failed", e)
            } finally {
                isStreamLoading.value = false
            }
            preResolveNextTrack()
        }
    }

    private suspend fun preResolveNextTrack() {
        // Skip pre-resolution for Spfy CDN — file IDs only come at play time from the state machine
        if (AppSettings.preferredAudioSource.value == null) {
            isNextReady.value = true
            return
        }

        try {
            val state = player?.getState() ?: return
            val nextTrack = state.next_tracks.firstOrNull() ?: return
            val nextUri = nextTrack.uri
            if (nextUri.startsWith("spotify:ad:")) {
                // Don't pre-resolve ads — KotifyClient handles them.
                LokiLogger.i(TAG, "[Ad] not pre-resolving ad URI in preResolveNextTrack: $nextUri")
                return
            }
            // An episode only ever resolves through spfy, on the boundary, so there is nothing to
            // look up ahead on a third-party source.
            if (nextUri.startsWith("spotify:episode:")) {
                isNextReady.value = true
                return
            }

            val title = nextTrack.name ?: "Unknown"
            val artist = nextTrack.artistName ?: "Unknown"
            val art = normalizeSpfyImageUrl(nextTrack.imageUrl)
            val searchQuery = listOfNotNull(artist.takeIf { it != "Unknown" }, title.takeIf { it != "Unknown" })
                .joinToString(" ").takeIf { it.isNotBlank() }

            LokiLogger.i(TAG, "Pre-resolving next: $title by $artist")
            val result = AudioSourceResolver.byQuery(nextUri, searchQuery, title, artist, nextTrack.durationMs)
            if (result is StreamResult.Success) {
                val info = result.info
                val key = info.decryptionKey
                // Deezer is encrypted — pre-register it with the proxy so the
                // enqueued URL is a plaintext localhost URL (no headers). Other
                // sources keep their request headers (anandserver X-API-Key).
                val playable: String?
                val headers: Map<String, String>
                if (key != null) {
                    playable = MusicPlaybackService.instance?.proxyUrlForDeezer(info.url, key, info.headers)
                    headers = emptyMap()
                } else {
                    playable = info.url
                    headers = info.headers
                }
                if (playable != null) {
                    nextStreamUrl = playable
                    nextStreamHeaders = headers
                    nextTrackInfo = TrackInfo(uri = nextUri, name = title, artist = artist, albumArt = art)
                    nextStreamProvider = info.provider
                    MusicPlaybackService.instance?.setNextMetadata(title, artist, art)
                    isNextReady.value = true
                    LokiLogger.i(TAG, "Next track pre-resolved: ${info.provider}")
                }
            } else {
                // Nothing is loading any more: the track resolves, or is skipped, when it comes (#1142).
                isNextReady.value = true
            }
        } catch (e: CancellationException) {
            // Cancelled by a newer call, not failed.
            throw e
        } catch (e: Exception) {
            LokiLogger.e(TAG, "preResolveNextTrack failed", e)
            isNextReady.value = true
        }
    }

    /**
     * The app came back to the foreground. Everything shown since it left is whatever the dealer
     * pushed last, so pull the live state and device list once. Not for the first start: initialize
     * fetches both itself. After auth loss there is nothing to sync against.
     */
    fun resyncOnForeground() {
        if (!isInitialized.value) return
        launchWithPlayer("resyncOnForeground") { pc ->
            // A socket that went half-open in the background answers no pong and gets reconnected.
            pc.probeDealer()
            refreshState()
            loadDevices()
        }
    }

    // --- Devices ---

    fun loadDevices() {
        launchWithPlayer("loadDevices") { pc ->
            val devicesInfo = pc.getDevices()
            LokiLogger.i(TAG, "Devices: ${devicesInfo.devices.keys}, activeId=${devicesInfo.activeDeviceId}")
            // is_active already accounts for the hobs_ spelling; the hobs_ copies are the same
            // devices again, so they are dropped from the list but still count for the name.
            _devices.value = devicesInfo.devices.values.filter { !it.id.startsWith("hobs_") }
            activeDeviceName.value = devicesInfo.devices.values.firstOrNull { it.is_active }?.name
            LokiLogger.i(TAG, "Active device name: ${activeDeviceName.value}")
        }
    }

    fun transferPlayback(deviceId: String) {
        transferError.value = null
        launchWithPlayer("transferPlayback") { pc ->
            if (isOurDevice(deviceId)) {
                // A plain transfer would make this phone active with nothing loaded in ExoPlayer.
                // The cold start claims the device and loads the track, as the play button does.
                showDevices.value = false
                coldStartPlay()
                return@launchWithPlayer
            }
            val confirmed = try {
                pc.transferPlaybackTo(deviceId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoActiveDeviceException) {
                LokiLogger.w(TAG, "Transfer to $deviceId: device is gone from the cluster")
                false
            }
            if (!confirmed) {
                LokiLogger.w(TAG, "Transfer to $deviceId not confirmed")
                transferError.value = UiMessage(R.string.transfer_failed)
                return@launchWithPlayer
            }
            // The cluster push that confirmed the transfer already went through onState; only the
            // device list and the active device name come from getDevices.
            loadDevices()
            showDevices.value = false
        }
    }

    // --- Playlist Management ---

    /**
     * Save any entity to the library by its type. Albums, artists and playlists each land somewhere
     * different, and a caller holding a feed item should not have to know which.
     */
    fun saveToLibrary(type: String, id: String, onSaved: (() -> Unit)? = null) {
        when (type) {
            "artist" -> followArtist(id, onSaved)
            "album" -> launchWithSession("saveAlbum", R.string.error_save_library, R.string.added_to_library) { sess ->
                kotify.api.album.Album(sess).saveToLibrary(id)
                onSaved?.invoke()
            }
            else -> savePlaylist(id, onSaved)
        }
    }

    /** The mirror of [saveToLibrary], so a caller can undo a save without holding the library list. */
    fun removeFromLibrary(type: String, id: String, onDone: (() -> Unit)? = null) {
        launchWithSession("removeFromLibrary", R.string.error_save_library, R.string.removed_from_library) { sess ->
            when (type) {
                "artist" -> Artist(sess).unfollow(id)
                "album" -> kotify.api.album.Album(sess).removeFromLibrary(id)
                else -> kotify.api.playlist.Playlist(sess).deletePlaylist(id, username)
            }
            onDone?.invoke()
        }
    }

    /** [onSaved] runs once the server has taken it, for a caller that shows the library. */
    fun followArtist(artistId: String, onSaved: (() -> Unit)? = null) {
        launchWithSession("followArtist", R.string.error_follow, R.string.added_to_library) { sess ->
            Artist(sess).follow(artistId)
            onSaved?.invoke()
        }
    }

    fun savePlaylist(playlistId: String, onSaved: (() -> Unit)? = null) {
        launchWithSession("savePlaylist", R.string.error_save_library, R.string.added_to_library) { sess ->
            // Playlists live in the rootlist, not the generic library (which rejects PLAYLIST uris),
            // so saveToLibrary needs the current username.
            kotify.api.playlist.Playlist(sess).saveToLibrary(playlistId, username)
            onSaved?.invoke()
        }
    }

    override fun onCleared() {
        super.onCleared()
        stopPositionTicker()
        // Kill everything — disconnect player and clear the process-level holder.
        val p = SessionHolder.player
        SessionHolder.clear()
        if (p != null) {
            Thread {
                kotlinx.coroutines.runBlocking {
                    try { p.disconnect() } catch (_: Exception) {}
                }
            }.start()
        }
    }

    companion object {
        // What a Spfy Widevine stream is committed as; [recoverFromPlaybackError] tells it from a file by it.
        const val SPFY_CDN_PROVIDER = "Spotify CDN"

        // Init outlives the Activity that starts it. In viewModelScope a teardown mid-init abandoned
        // the session, and the next ViewModel cleared the holder and re-ran the whole cascade, so a
        // slow init could never finish (issue #612).
        private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile private var initJob: Job? = null

        /** SharedPreferences file name for all persisted settings. */

        /** Delay before re-reading true state to repaint the notification after a button command. */

        /** How long a tap waits for its file id before giving up and letting the echo do it. */
        private const val TAP_FILE_ID_TIMEOUT_MS = 3_000L

        /** How long to wait after ExoPlayer's STATE_ENDED before falling back to
         *  a forced player.skipNext(). Spfy's natural onTrackChange reliably
         *  lands within ~1.5s; 5s gives generous headroom so we don't double-skip
         *  when the natural advance arrives just past a tighter timeout. */
        private const val AUTO_ADVANCE_GRACE_MS = 5000L

        /** How long to wait after the 1s silent ad clip ends for the engine to advance off the ad on
         *  its own before we force it. The post-ad track normally lands ~2-3s after the ad started
         *  (~1-2s after the clip ends), so this gives headroom without racing the natural advance —
         *  but still unsticks a stalled ad automatically instead of leaving the user to skip manually. */
        private const val AD_ADVANCE_WATCHDOG_MS = 3000L

        // Slack allowed when bounds-checking a remote seek target against the track duration, so a
        // seek to the very end isn't rejected on rounding/boundary jitter.
        private const val SEEK_BOUNDS_TOLERANCE_MS = 1000L

        /** How many times to auto-re-resolve + reload a track (rotating CDN mirrors) after a transient
         *  ExoPlayer/DRM error before skipping to the next track. See [recoverFromPlaybackError]. */
        private const val MAX_PLAYBACK_ERROR_RETRIES = 3

        /**
         * How much of a track counts as having listened to it, for the keep-what-I-played setting.
         *
         * Deliberately below CAPTURE_COMPLETE_FRACTION in MusicPlaybackService (0.99), which answers
         * a different question: this is intent, that is capability. Raising this to match would stop
         * a non-DRM track played to 92% from being kept, which works today because the playback cache
         * serves it whole and never needs the capture. The gap is only dead for DRM tracks, where the
         * capture is the sole source — those log and skip rather than save something truncated.
         */

        /** If skipPrevious is invoked after this many ms into the current track,
         *  restart the track instead of going to the previous one. Matches the
         *  behavior most music players use. */
        private const val PREV_RESTART_THRESHOLD_MS = 3000L

        /**
         * How long an optimistic skip outranks the dealer's view. Long enough to cover a slow
         * confirmation, short enough that a skip which never lands corrects itself rather than
         * stranding the UI on a track that isn't playing.
         */
        private const val OPTIMISTIC_SKIP_WINDOW_MS = 8000L

        /** Cap on best-effort localNext() steps when a queue row has no uid (skipToTrack impossible).
         *  Deep no-uid jumps become approximate; we log when capped so the user can tap again. */
        private const val MAX_LOCAL_WALK = 5
    }
}
