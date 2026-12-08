package ch.snepilatch.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayStartTest {

    @Test
    fun aPlayPressedOnTheWatchStartsEvenThoughConnectIsPaused() {
        assertTrue(startsPlaying(streaming = false, userPlay = true, paused = true))
    }

    @Test
    fun theNextTrackPlaysWhileTheWatchStreamsThoughConnectIsPaused() {
        assertTrue(startsPlaying(streaming = true, userPlay = false, paused = true))
    }

    @Test
    fun theEchoOfTheWatchsOwnPauseConnectDoesNotPauseTheTrack() {
        // A skip: the next track loads playing, Connect is paused for the file source, its echo arrives.
        var playing = startsPlaying(streaming = true, userPlay = false, paused = true)
        val pauseConnectEcho = { connectMovesPlayer(playsFileSource = true) { playing = false } }
        assertFalse(pauseConnectEcho())
        assertTrue(playing)
    }

    @Test
    fun withNoFileSourceLoadedAConnectPauseApplies() {
        var playing = true
        assertTrue(connectMovesPlayer(playsFileSource = false) { playing = false })
        assertFalse(playing)
    }

    @Test
    fun aBigRotaryEventMovesTheVolumeOneStepOnly() {
        assertEquals(VolumeStep(1, 0f), volumeStep(travel = 0f, pixels = 500f, perStep = 64f))
        assertEquals(VolumeStep(-1, 0f), volumeStep(travel = 0f, pixels = -500f, perStep = 64f))
    }

    @Test
    fun smallRotaryEventsAddUpToOneStep() {
        val first = volumeStep(travel = 0f, pixels = 40f, perStep = 64f)
        assertEquals(0, first.direction)
        assertEquals(1, volumeStep(first.travel, pixels = 30f, perStep = 64f).direction)
    }

    @Test
    fun turningBackStartsTheTravelOver() {
        val up = volumeStep(travel = 0f, pixels = 40f, perStep = 64f)
        assertEquals(VolumeStep(0, -40f), volumeStep(up.travel, pixels = -40f, perStep = 64f))
    }

    @Test
    fun aPausedHandBackStaysPaused() {
        assertFalse(startsPlaying(streaming = false, userPlay = false, paused = true))
    }

    @Test
    fun aPlayingHandBackPlays() {
        assertTrue(startsPlaying(streaming = false, userPlay = false, paused = false))
        assertTrue(startsPlaying(streaming = false, userPlay = false, paused = null))
    }
}
