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
    fun aPausedHandBackStaysPaused() {
        assertFalse(startsPlaying(streaming = false, userPlay = false, paused = true))
    }

    @Test
    fun aPlayingHandBackPlays() {
        assertTrue(startsPlaying(streaming = false, userPlay = false, paused = false))
        assertTrue(startsPlaying(streaming = false, userPlay = false, paused = null))
    }
}
