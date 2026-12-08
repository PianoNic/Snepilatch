package ch.snepilatch.app.viewmodel

import android.content.Context
import androidx.lifecycle.viewModelScope
import ch.snepilatch.app.logic.download.DownloadFolder
import ch.snepilatch.app.logic.download.Downloads
import ch.snepilatch.app.logic.download.LocalFiles
import ch.snepilatch.app.logic.playback.MusicPlaybackService
import ch.snepilatch.app.logic.playback.RecentPlays
import ch.snepilatch.app.logic.shared.AccountStore
import ch.snepilatch.app.logic.shared.AppSettings
import ch.snepilatch.app.logic.shared.LokiLogger
import ch.snepilatch.app.logic.shared.SessionResume
import ch.snepilatch.app.logic.shared.StartupCache
import ch.snepilatch.app.logic.shared.loadCookies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The one [PlaybackViewModel] of the process, whether an Activity or [HeadlessStart] made it.
 *
 * A play press from headphones while the app is closed cannot open the Activity: Android blocks an
 * activity start from the background (#1258). It may start the player service, so the session is
 * built and played without a screen, and the Activity opened later takes over the same ViewModel
 * instead of building a second session.
 */
object LivePlayback {
    @Volatile var vm: PlaybackViewModel? = null
        private set

    @Volatile private var headless: PlaybackViewModel? = null

    fun register(vm: PlaybackViewModel) {
        this.vm = vm
        vm.addCloseable { if (this.vm === vm) this.vm = null }
        StartupCache.follow(vm.viewModelScope, vm.playback)
        vm.viewModelScope.launch {
            vm.playback.map { it.track }.distinctUntilChangedBy { it?.uri }.collect { LyricsCache.prefetch(it) }
        }
    }

    /** For the Activity's ViewModel factory: the headless one if there is one, else a new one. */
    fun adopt(): PlaybackViewModel = (headless ?: PlaybackViewModel()).also {
        headless = null
        if (vm !== it) register(it)
    }

    internal fun startHeadless(): PlaybackViewModel = vm ?: PlaybackViewModel().also {
        headless = it
        register(it)
    }
}

/** The stores the session and the screens read, loaded once per process by whichever start comes first. */
object AppStores {
    private val lock = Mutex()
    private var loaded = false

    suspend fun load(context: Context) = lock.withLock {
        if (loaded) return@withLock
        AppSettings.load(context)
        AccountStore.init(context)
        SessionResume.init(context)
        withContext(Dispatchers.IO) {
            Downloads.init(context)
            DownloadFolder.load(context)
            LocalFiles.load(context)
            RecentPlays.load(context)
        }
        loaded = true
    }
}

/** Starts the session and plays, with no Activity; see [LivePlayback]. */
object HeadlessStart {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun play(context: Context) {
        val app = context.applicationContext
        scope.launch {
            val cookies = withContext(Dispatchers.IO) { loadCookies(app) } ?: return@launch
            AppStores.load(app)
            val vm = LivePlayback.startHeadless()
            if (!vm.isInitialized.value) {
                StartupCache.init(app)
                vm._playback.value = StartupCache.restore(cookies, vm._playback.value)
                vm.startService(app)
                vm.initialize(cookies)
            }
            vm.isInitialized.first { it || vm.needsLogin.value || vm.initError.value != null }
            if (!vm.isInitialized.value) {
                LokiLogger.w(TAG, "Session did not start without the app open: nothing to play")
                return@launch
            }
            MusicPlaybackService.serviceReady.first { it }
            vm.wireServiceControls()
            LokiLogger.i(TAG, "Session up without the app open: playing")
            vm.resumePlayback()
        }
    }

    private const val TAG = "HeadlessStart"
}
