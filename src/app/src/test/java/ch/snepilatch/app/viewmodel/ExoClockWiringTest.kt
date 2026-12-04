package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.PlaybackUiState
import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.playback.ExoClock
import kotify.api.playerstatus.PlaybackEngineListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** #713: the app hands Kotify ExoPlayer's clock for its own track, and nothing else. */
class ExoClockWiringTest {

    private val rig = PlaybackTestRig()
    private val track = TrackInfo(uri = "spotify:track:test", name = "Test", artist = "Tester", albumArt = null)

    @Before
    fun setUp() {
        rig.install()
        ExoClock.newMedia()
    }

    @After
    fun tearDown() = rig.uninstall()

    private fun streaming(isAd: Boolean = false) {
        rig.vm._playback.value = PlaybackUiState(track = track, isAd = isAd)
        rig.vm.currentStreamUri = track.uri
        ExoClock.record(42_000, playing = false, ready = true, durationMs = 200_000)
    }

    @Test
    fun theStreamedTrack_reportsExoPlayersPosition_andEndsOnce() {
        streaming()
        val engine = rig.vm.newExoClockEngine()
        var ends = 0
        engine.setListener(object : PlaybackEngineListener {
            override fun onEnded() { ends++ }
        })
        engine.load(durationMs = 200_000, startPositionMs = 0, autoplay = true)

        assertEquals(42_000L, engine.positionMs)
        assertTrue(rig.vm.exoClockEngine!!.ended())
        assertFalse(rig.vm.exoClockEngine!!.ended())
        assertEquals(1, ends)
    }

    @Test
    fun theSilentAdClip_isNotKotifysTrack() {
        streaming(isAd = true)
        assertFalse(rig.vm.exoHoldsKotifyTrack())
    }

    @Test
    fun aStreamOfAnotherTrack_isNotKotifysTrack() {
        streaming()
        rig.vm._playback.value = PlaybackUiState(track = track.copy(uri = "spotify:track:next"))
        assertFalse(rig.vm.exoHoldsKotifyTrack())
    }
}
