package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.PlaybackUiState
import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.shared.SessionHolder
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** #1167: a pause or skip that cancels a cold start must not leave its flags behind. */
class ColdStartCancelTest {

    private val rig = PlaybackTestRig()

    @Before
    fun setUp() {
        rig.install()
        SessionHolder.cdnResolver = mockk(relaxed = true)
        coEvery { rig.player.transferPlaybackHere(any()) } returns true
        rig.vm._playback.value = PlaybackUiState(
            track = TrackInfo(uri = "spotify:track:test", name = "Test", artist = "Tester", albumArt = null),
            isPaused = true,
        )
    }

    @After
    fun tearDown() {
        SessionHolder.cdnResolver = null
        rig.uninstall()
    }

    @Test
    fun aCancelWhileWaitingForTheFileId_clearsTheFlags() = runBlocking {
        val job = launch(Dispatchers.Default) { rig.vm.coldStart() }
        withTimeout(2_000) { rig.vm.isStreamLoading.first { it } }

        job.cancelAndJoin()

        assertFalse(rig.vm.isStreamLoading.value)
        rig.vm.isStreaming.value = true
        rig.vm.handleRemotePause(0)
        verify(exactly = 1) { rig.service.syncPause() } // remote pauses apply again
    }

    @Test
    fun anOlderCancelledColdStart_leavesTheNewerOnesFlags() = runBlocking {
        val first = launch(Dispatchers.Default) { rig.vm.coldStart() }
        withTimeout(2_000) { rig.vm.isStreamLoading.first { it } }
        rig.vm.coldStartGen.incrementAndGet() // a second tap's cold start took over

        first.cancelAndJoin()

        assertTrue(rig.vm.isStreamLoading.value)
    }
}
