package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.logic.playback.AudioSourceResolver
import ch.snepilatch.app.logic.shared.AppSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkObject
import kotify.api.playerstatus.PlayerTrack
import kotify.api.playerstatus.TrackChangeEvent
import kotify.cdn.StreamInfo
import kotify.cdn.StreamResult
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * #1301: a track change played from a third-party source sent Spfy a pause while the stream resolved.
 * Spfy applied it after Kotify had advanced, which left the new track paused and stopped playback at
 * the next track end. The web player sends nothing on a track change.
 */
class NoPauseOnTrackChangeTest {

    private val rig = PlaybackTestRig()
    private val onTrackChange = slot<(TrackChangeEvent) -> Unit>()

    @Before
    fun setUp() {
        rig.install()
        mockkObject(AudioSourceResolver)
        every { AudioSourceResolver.localOrNull(any(), any(), any()) } returns null
        coEvery { AudioSourceResolver.fromTrack(any(), any(), any()) } returns
            StreamResult.Success(StreamInfo(url = "https://ytm/track", provider = "ytm", mimeType = "audio/mp4"))
        AppSettings.sourceOrder.value = listOf(AppSettings.SOURCE_YTM)
        AppSettings.preferredAudioSource.value = AppSettings.SOURCE_YTM
        coEvery { rig.player.getState() } returns null
        every { rig.player.onTrackChange(capture(onTrackChange)) } just runs
        rig.vm.adoptRunningSession()
        rig.seedStreaming()
    }

    @After
    fun tearDown() {
        unmockkObject(AudioSourceResolver)
        AppSettings.sourceOrder.value = listOf(AppSettings.SOURCE_SPFY)
        AppSettings.preferredAudioSource.value = null
        rig.uninstall()
    }

    @Test
    fun aThirdPartyTrackChange_sendsSpfyNoPause() {
        onTrackChange.captured(
            TrackChangeEvent(
                previous = "spotify:track:old",
                current = PlayerTrack(
                    uri = "spotify:track:new", uid = null, provider = null, name = "Song", artistName = "Artist",
                    artistUri = null, albumName = null, albumUri = null, durationMs = 200_000L, isExplicit = false,
                    imageUrl = null, imageSmallUrl = null, imageLargeUrl = null, contextUri = null,
                ),
                currentFileId = null,
            )
        )

        coVerify(timeout = 3_000) { AudioSourceResolver.fromTrack(any(), any(), AppSettings.SOURCE_YTM) }
        coVerify(exactly = 0) { rig.player.pause() }
    }
}
