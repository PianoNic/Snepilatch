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
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * #1317: the song after an ad break can be the one that played before it. Its uri still matched the
 * loaded stream, though the ad's silent clip had replaced it, so nothing loaded and it stayed silent.
 */
class SameTrackNewPlayTest {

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
    fun theSameSongAsANewPlay_isLoadedAgain() {
        change(newPlay = true)
        coVerify(timeout = 3_000, exactly = 1) { AudioSourceResolver.fromTrack(any(), any(), any()) }
        awaitStream()

        change(newPlay = true)
        coVerify(timeout = 3_000, exactly = 2) { AudioSourceResolver.fromTrack(any(), any(), any()) }
    }

    @Test
    fun anEchoOfTheLoadedSong_isNotLoadedAgain() {
        change(newPlay = true)
        awaitStream()

        change(newPlay = false)
        Thread.sleep(ECHO_SETTLE_MS)
        coVerify(exactly = 1) { AudioSourceResolver.fromTrack(any(), any(), any()) }
    }

    private fun awaitStream() {
        val end = System.currentTimeMillis() + 3_000
        while (rig.vm.currentStreamUri != SONG && System.currentTimeMillis() < end) Thread.sleep(10)
        assertEquals(SONG, rig.vm.currentStreamUri)
    }

    private fun change(newPlay: Boolean) = onTrackChange.captured(
        TrackChangeEvent(
            previous = "spotify:ad:x",
            current = PlayerTrack(
                uri = SONG, uid = null, provider = null, name = "Song", artistName = "Artist",
                artistUri = null, albumName = null, albumUri = null, durationMs = 200_000L, isExplicit = false,
                imageUrl = null, imageSmallUrl = null, imageLargeUrl = null, contextUri = null,
            ),
            currentFileId = null,
            newPlay = newPlay,
        )
    )

    private companion object {
        const val SONG = "spotify:track:new"
        const val ECHO_SETTLE_MS = 300L
    }
}
