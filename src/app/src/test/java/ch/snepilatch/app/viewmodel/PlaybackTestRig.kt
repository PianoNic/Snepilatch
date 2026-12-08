package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.PlaybackUiState
import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.playback.MusicPlaybackService
import ch.snepilatch.app.logic.shared.SessionHolder
import ch.snepilatch.app.logic.shared.WebLoginStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotify.api.playerconnect.PlayerConnect

/**
 * Test rig for [PlaybackViewModel] playback logic. Wires up:
 *  - a mocked [MusicPlaybackService.instance] so handler calls can be observed
 *  - the Main dispatcher swapped for an unconfined test dispatcher so the
 *    ViewModel's coroutines run synchronously
 *
 * Tests grab the rig in `@Before` (call [install]) and tear it down in
 * `@After` (call [uninstall]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackTestRig {
    val testDispatcher = UnconfinedTestDispatcher()
    val testScope = TestScope(testDispatcher)
    lateinit var service: MusicPlaybackService
        private set
    lateinit var vm: PlaybackViewModel
        private set

    /** Stand-in for the Connect player, so transport commands can be observed with `coVerify`. */
    lateinit var player: PlayerConnect
        private set

    /** How often the login WebView's store was wiped; the real wipe needs android.webkit. */
    var webLoginClears = 0
        private set
    private val realWebLoginClear = WebLoginStore.clear

    fun install() {
        webLoginClears = 0
        WebLoginStore.clear = { webLoginClears++ }
        Dispatchers.setMain(testDispatcher)
        service = mockk(relaxed = true)
        mockkObject(MusicPlaybackService.Companion)
        every { MusicPlaybackService.instance } returns service
        player = mockk(relaxed = true)
        SessionHolder.player = player
        vm = PlaybackViewModel(queueIoDispatcher = testDispatcher)
    }

    fun uninstall() {
        WebLoginStore.clear = realWebLoginClear
        unmockkObject(MusicPlaybackService.Companion)
        SessionHolder.player = null
        Dispatchers.resetMain()
    }

    /**
     * Put the VM into "streaming locally" state so handleRemote* exercise the
     * streaming branches. The default state is "not streaming".
     */
    fun seedStreaming(positionMs: Long = 0L, isPaused: Boolean = false, hasLoadedMedia: Boolean = true) {
        vm.isStreaming.value = true
        vm.thisDeviceActive = true // a phone that streams is the one Spfy names, unless a test says otherwise
        // Streaming and "ExoPlayer still holds the media" are separate facts; resume checks the second
        // one. Default to loaded so this stays "we are playing normally", and pass false for the case
        // where the service lost the media while the flag stayed set.
        every { service.hasLoadedMedia() } returns hasLoadedMedia
        vm._playback.value = PlaybackUiState(
            track = TrackInfo(uri = "spotify:track:test", name = "Test", artist = "Tester", albumArt = null, durationMs = 200_000),
            isPlaying = !isPaused,
            isPaused = isPaused,
            positionMs = positionMs,
            durationMs = 200_000
        )
    }
}
