package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.logic.playback.MusicPlaybackService
import io.mockk.coVerify
import io.mockk.every
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** #1153: a play for this phone with no player service must not show playing in silence. */
class ServiceLossTest {

    private val rig = PlaybackTestRig()

    @Before
    fun setUp() = rig.install()

    @After
    fun tearDown() = rig.uninstall()

    @Test
    fun aPlayThatCannotBringTheServiceBack_reportsThePause() {
        rig.seedStreaming(positionMs = 30_000, isPaused = true)
        rig.vm.currentStreamUri = "spotify:track:test"
        every { MusicPlaybackService.instance } returns null

        rig.vm.handleRemotePlay(42_000, forThisDevice = true)

        coVerify(timeout = 2_000, exactly = 1) { rig.player.localPause(42_000) }
        assertTrue(rig.vm._playback.value.isPaused)
        assertTrue("the claim stays, so the next play retries", rig.vm.isStreaming.value)
    }

    @Test
    fun aPlayForAnotherDevice_leavesThePhoneAlone() {
        rig.seedStreaming(positionMs = 30_000, isPaused = true)
        rig.vm.currentStreamUri = "spotify:track:test"
        every { MusicPlaybackService.instance } returns null

        rig.vm.handleRemotePlay(42_000, forThisDevice = false)

        coVerify(exactly = 0) { rig.player.localPause(any()) }
    }

    @Test
    fun withTheServiceAlive_theResumeIsUnchanged() {
        rig.seedStreaming(positionMs = 30_000, isPaused = true)

        rig.vm.handleRemotePlay(30_000)

        verify(exactly = 1) { rig.service.syncPlay(30_000) }
    }

    /** #1264: a play on another device must not touch an idle phone's player. */
    @Test
    fun aPlayForAnotherDevice_onAnIdlePhone_doesNotTouchThePlayer() {
        rig.vm.handleRemotePlay(5_000, forThisDevice = false)

        verify(exactly = 0) { rig.service.syncPlay(any()) }
    }
}
