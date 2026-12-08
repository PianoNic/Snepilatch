package ch.snepilatch.wear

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
    fun aPausedHandBackStaysPaused() {
        assertFalse(startsPlaying(streaming = false, userPlay = false, paused = true))
    }

    @Test
    fun aPlayingHandBackPlays() {
        assertTrue(startsPlaying(streaming = false, userPlay = false, paused = false))
        assertTrue(startsPlaying(streaming = false, userPlay = false, paused = null))
    }
}
