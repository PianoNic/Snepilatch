package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.logic.playback.AudioSourceResolver
import ch.snepilatch.app.logic.shared.AppSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotify.api.playerstatus.TrackChangeEvent
import kotify.cdn.StreamResult
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A skip cancels the lookup, but the lossless helpers swallow the cancel and report a miss. The
 * abandoned track then stopped the playing song and counted a miss.
 */
class SourceOrderCancelTest {

    private val rig = PlaybackTestRig()

    @Before
    fun setUp() {
        rig.install()
        mockkObject(AudioSourceResolver)
    }

    @After
    fun tearDown() {
        unmockkObject(AudioSourceResolver)
        AppSettings.sourceOrder.value = listOf(AppSettings.SOURCE_SPFY)
        AppSettings.preferredAudioSource.value = null
        rig.uninstall()
    }

    @Test
    fun aMissReportedAfterTheLookupWasCancelled_endsTheLookupThere() = runBlocking {
        rig.seedStreaming()
        AppSettings.sourceOrder.value = listOf(AppSettings.SOURCE_LOSSLESS, AppSettings.SOURCE_YTM)
        AppSettings.preferredAudioSource.value = AppSettings.SOURCE_LOSSLESS
        coEvery { AudioSourceResolver.fromTrack(any(), any(), AppSettings.SOURCE_LOSSLESS) } coAnswers {
            currentCoroutineContext().cancel()
            StreamResult.Failure("not found", null)
        }
        coEvery { AudioSourceResolver.fromTrack(any(), any(), AppSettings.SOURCE_YTM) } returns
            StreamResult.Failure("not found", null)

        launch {
            rig.vm.playInOrder(TrackChangeEvent(null, null, null), "spotify:track:t", "Title", "Artist", null, 0L)
        }.join()

        coVerify(exactly = 0) { AudioSourceResolver.fromTrack(any(), any(), AppSettings.SOURCE_YTM) }
        verify(exactly = 0) { rig.service.stop() }
        assertTrue(rig.vm.isStreaming.value)
        coVerify(exactly = 0) { rig.player.localNext() }
    }

    /** The issue's own case: lossless is the only source, so the miss would go straight to "no source has it". */
    @Test
    fun aMissFromTheOnlySource_afterACancel_doesNotStopTheSongOrClearTheSpinner() = runBlocking {
        rig.seedStreaming()
        rig.vm.isStreamLoading.value = true
        AppSettings.sourceOrder.value = listOf(AppSettings.SOURCE_LOSSLESS)
        AppSettings.preferredAudioSource.value = AppSettings.SOURCE_LOSSLESS
        coEvery { AudioSourceResolver.fromTrack(any(), any(), AppSettings.SOURCE_LOSSLESS) } coAnswers {
            currentCoroutineContext().cancel()
            StreamResult.Failure("not found", null)
        }

        launch {
            rig.vm.playInOrder(TrackChangeEvent(null, null, null), "spotify:track:t", "Title", "Artist", null, 0L)
        }.join()

        verify(exactly = 0) { rig.service.stop() }
        coVerify(exactly = 0) { rig.player.localNext() }
        assertTrue("the spinner belongs to the track that replaced this one", rig.vm.isStreamLoading.value)
    }

    @Test
    fun aStreamFoundAfterTheLookupWasCancelled_isNotLoaded() = runBlocking {
        rig.seedStreaming()
        rig.vm.isStreamLoading.value = true
        AppSettings.sourceOrder.value = listOf(AppSettings.SOURCE_LOSSLESS)
        AppSettings.preferredAudioSource.value = AppSettings.SOURCE_LOSSLESS
        coEvery { AudioSourceResolver.fromTrack(any(), any(), AppSettings.SOURCE_LOSSLESS) } coAnswers {
            currentCoroutineContext().cancel()
            StreamResult.Success(mockk(relaxed = true))
        }

        launch {
            rig.vm.playInOrder(TrackChangeEvent(null, null, null), "spotify:track:t", "Title", "Artist", null, 0L)
        }.join()

        verify(exactly = 0) { rig.service.playUrl(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertTrue(rig.vm.isStreamLoading.value)
    }
}
