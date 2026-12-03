package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.playback.MusicPlaybackService
import ch.snepilatch.app.logic.playback.OfflinePlayer
import ch.snepilatch.app.logic.shared.AppSettings
import io.mockk.coVerify
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #1195: unplugged headphones or a permanent focus loss pause ExoPlayer. A Spfy stream learns of it
 * from Connect's pause echo; the offline engine, a local file and a file source get no echo, so the
 * app has to show the pause itself, or it shows playing over silence and ignores play.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OutputLostWithoutEchoTest {

    private val rig = PlaybackTestRig()
    private lateinit var localFile: (String, String, String) -> String?
    private lateinit var service: () -> MusicPlaybackService?

    private val track =
        TrackInfo(uri = "spotify:track:one", name = "One", artist = "A", albumArt = null, durationMs = 100_000L)

    @Before
    fun setUp() {
        rig.install()
        localFile = OfflinePlayer.localFile
        service = OfflinePlayer.service
        OfflinePlayer.localFile = { _, _, _ -> "content://tree/Music/file.opus" }
        OfflinePlayer.service = { rig.service }
        every { rig.service.getCurrentPosition() } returns 30_000L
    }

    @After
    fun tearDown() {
        AppSettings.preferredAudioSource.value = null
        OfflinePlayer.clear()
        OfflinePlayer.localFile = localFile
        OfflinePlayer.service = service
        rig.uninstall()
    }

    @Test
    fun offlineEngine_showsPausedAndResumes() {
        rig.vm.isOffline.value = true
        startEngine()

        loseFocus(permanent = true)

        assertPausedByTheEngine()
        rig.vm.resumePlayback()
        verify(timeout = 2_000) { rig.service.syncPlay(any()) }
        assertTrue(awaitUntil { rig.vm.playback.value.isPlaying })
    }

    @Test
    fun localFile_showsPausedAndResumes() {
        rig.vm.localPlayback.value = true
        startEngine()

        loseFocus(permanent = true)

        assertPausedByTheEngine()
        rig.vm.resumePlayback()
        verify(timeout = 2_000) { rig.service.syncPlay(any()) }
        assertTrue(awaitUntil { rig.vm.playback.value.isPlaying })
    }

    /** Connect may be playing here (after any resume), so the pause still goes to it, as on main. */
    @Test
    fun fileSource_showsPausedAndStillReportsThePause() {
        AppSettings.preferredAudioSource.value = "lossless"
        playStream(provider = "Qobuz")

        loseFocus(permanent = true)

        assertPausedAndStill()
        coVerify(timeout = 1_000, exactly = 1) { rig.player.localPause(10_000L) }
        rig.vm.resumePlayback()
        verify(timeout = 2_000) { rig.service.syncPlay(any()) }
        assertTrue(awaitUntil { rig.vm.playback.value.isPlaying })
    }

    /** A source order that fell back to Spfy's stream still keeps Connect paused (#1140). */
    @Test
    fun fileSourceFallenBackToSpfy_showsPaused() {
        AppSettings.preferredAudioSource.value = "lossless"
        playStream(provider = PlaybackViewModel.SPFY_CDN_PROVIDER)

        loseFocus(permanent = true)

        assertPausedAndStill()
        coVerify(timeout = 1_000, exactly = 1) { rig.player.localPause(10_000L) }
    }

    /** No regain follows a permanent loss, so a later one must not resume Connect. */
    @Test
    fun fileSource_permanentLossThenRegain_doesNotResume() {
        AppSettings.preferredAudioSource.value = "lossless"
        playStream(provider = "Qobuz")
        loseFocus(permanent = true)

        rig.vm.handleAudioFocusResumed()

        coVerify(exactly = 0) { rig.player.localResume(any()) }
    }

    /** playUrl clears playWhenReady until the track is prepared; a transient loss then is still transient. */
    @Test
    fun transientLossWhileBufferingAFileSource_leavesTheStateAlone() {
        AppSettings.preferredAudioSource.value = "lossless"
        playStream(provider = "Qobuz")

        loseFocus(permanent = false, playWhenReady = false)

        assertTrue(rig.vm.playback.value.isPlaying)
        assertFalse(rig.vm.playback.value.isPaused)
    }

    /** The echo still does the work for Spfy's own stream; nothing here changed. */
    @Test
    fun spfyStream_permanentLoss_onlyReportsThePause() {
        playStream(provider = PlaybackViewModel.SPFY_CDN_PROVIDER)

        loseFocus(permanent = true)

        assertLeftForTheEcho()
    }

    @Test
    fun spfyStream_transientLoss_onlyReportsThePause() {
        playStream(provider = PlaybackViewModel.SPFY_CDN_PROVIDER)

        loseFocus(permanent = false)

        assertLeftForTheEcho()
    }

    private fun startEngine() {
        runBlocking { OfflinePlayer.play(listOf(track), 0) }
        assertTrue(awaitUntil { rig.vm.playback.value.isPlaying })
    }

    /** A stream that plays with its ticker running, as after a play echo. */
    private fun playStream(provider: String) {
        rig.seedStreaming(positionMs = 10_000L, isPaused = true)
        rig.vm.streamProvider.value = provider
        rig.vm.handleRemotePlay(10_000L)
    }

    /** A permanent loss or an unplug clears playWhenReady; a transient one keeps it, unless a track is loading. */
    private fun loseFocus(permanent: Boolean, playWhenReady: Boolean = !permanent) {
        every { rig.service.playWhenReady() } returns playWhenReady
        rig.vm.handleAudioFocusPaused(permanent)
    }

    private fun assertLeftForTheEcho() {
        coVerify(timeout = 1_000, exactly = 1) { rig.player.localPause(10_000L) }
        assertTrue(rig.vm.playback.value.isPlaying)
        assertFalse(rig.vm.playback.value.isPaused)
    }

    /** The engine's state shows the pause; what goes to Connect is the one report main already sent. */
    private fun assertPausedByTheEngine() {
        assertPausedAndStill()
        coVerify(timeout = 1_000, exactly = 1) { rig.player.localPause(any()) }
        coVerify(exactly = 0) { rig.player.pause() }
    }

    private fun assertPausedAndStill() {
        assertTrue(awaitUntil { rig.vm.playback.value.isPaused })
        assertFalse(rig.vm.playback.value.isPlaying)
        val position = rig.vm.playback.value.positionMs
        every { rig.service.getCurrentPosition() } returns 90_000L
        rig.testDispatcher.scheduler.advanceTimeBy(2_000)
        rig.testDispatcher.scheduler.runCurrent()
        assertEquals("the ticker must stop with the audio", position, rig.vm.playback.value.positionMs)
    }

    private fun awaitUntil(timeoutMs: Long = 2_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }
}
