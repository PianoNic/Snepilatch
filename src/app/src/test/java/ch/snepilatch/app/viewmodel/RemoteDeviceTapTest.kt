package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.playback.AudioSourceResolver
import ch.snepilatch.app.logic.playback.engine.SpfyCdnResolver
import ch.snepilatch.app.logic.playback.engine.SpfyStream
import ch.snepilatch.app.logic.shared.AppSettings
import ch.snepilatch.app.logic.shared.JamHolder
import ch.snepilatch.app.logic.shared.SessionHolder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import kotify.api.jam.JamSession
import kotify.api.playerstatus.PlayerTrack
import kotify.api.playerstatus.TrackChangeEvent
import kotify.api.playerstatus.TrackChangeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/**
 * Issue #1152: a track tapped while another Connect device plays started on that device and on the
 * phone as well. The phone is only a remote then, as it already is for pause, next and seek.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteDeviceTapTest {

    private val rig = PlaybackTestRig()
    private val resolver = mockk<SpfyCdnResolver>(relaxed = true)
    private val onTrackChange = slot<(TrackChangeEvent) -> Unit>()
    private val tapped = "spotify:track:tapped"

    @Before
    fun setUp() {
        rig.install()
        mockkObject(AudioSourceResolver)
        every { AudioSourceResolver.localOrNull(any(), any(), any()) } returns null
        AppSettings.preferredAudioSource.value = null
        coEvery { resolver.resolveForFileId(any(), any()) } answers {
            SpfyStream(cdnUrl = "cdn/${firstArg<String>()}", mirrorCount = 1, pssh = null)
        }
        SessionHolder.cdnResolver = resolver
        coEvery { rig.player.getState() } returns null
        every { rig.player.onTrackChange(capture(onTrackChange)) } just runs
        rig.vm.adoptRunningSession()
    }

    @After
    fun tearDown() {
        unmockkObject(AudioSourceResolver)
        SessionHolder.cdnResolver = null
        JamHolder.clear()
        rig.uninstall()
    }

    @Test
    fun tapWithForeignDeviceActive_sendsPlayAndLoadsNothingHere() {
        rig.vm.setForeignDeviceActiveForTest(true)

        tap()
        onTrackChange.captured(echo())

        coVerify(exactly = 1) { rig.player.playTrack(tapped, null, null, null) }
        assertNothingLoadsHere()
        assertFalse("a remote tap must not show the phone loading", rig.vm.isStreamLoading.value)
    }

    @Test
    fun tapAsJamController_sendsPlayAndLoadsNothingHere() {
        JamHolder.session.value = JamSession(
            sessionId = "s", joinSessionToken = "t", joinSessionUri = "u", sessionOwnerId = "host",
            members = emptyList(), isSessionOwner = false, isListening = false, isControlling = true,
            active = true, queueOnlyMode = false, isPaused = false, hostActiveDeviceId = null,
            initialSessionType = null, hostDevice = null,
        )

        tap()
        onTrackChange.captured(echo())

        coVerify(exactly = 1) { rig.player.playTrack(tapped, null, null, null) }
        assertNothingLoadsHere()
    }

    /** The guard is for taps only: a device handing playback to this phone still loads it here. */
    @Test
    fun handBackWhileForeignDeviceStillMarkedActive_loadsAudioHere() {
        rig.vm.setForeignDeviceActiveForTest(true)

        onTrackChange.captured(echo().copy(source = TrackChangeSource.STATE_MACHINE))

        coVerify(timeout = 3_000, exactly = 1) { resolver.resolveForFileId("file-tapped", any()) }
    }

    @Test
    fun failedTap_leavesNoPendingPlayForTheNextPassiveChange() {
        coEvery { rig.player.playTrack(any(), any(), any(), any()) } throws IllegalStateException("offline")

        tap()
        onTrackChange.captured(echo())

        assertNothingLoadsHere()
    }

    private fun tap() = runBlocking {
        rig.vm.startUserPlayback(TrackInfo(uri = tapped, name = "Tapped", artist = "Someone", albumArt = null), contextUri = null)
    }

    private fun assertNothingLoadsHere() {
        Thread.sleep(500) // the echo resolves on Dispatchers.IO
        coVerify(exactly = 0) { resolver.resolveForFileId(any(), any()) }
        verify(exactly = 0) { rig.service.playUrl(any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { rig.service.playDrmUrl(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    private fun echo() = TrackChangeEvent(
        previous = null,
        current = PlayerTrack(
            uri = tapped, uid = null, provider = null, name = "Tapped", artistName = "Someone", artistUri = null,
            albumName = null, albumUri = null, durationMs = 200_000L, isExplicit = false,
            imageUrl = null, imageSmallUrl = null, imageLargeUrl = null, contextUri = null,
        ),
        currentFileId = "file-tapped",
    )
}
