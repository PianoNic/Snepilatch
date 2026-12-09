package ch.snepilatch.app.logic.playback

import kotify.api.playerstatus.PlaybackEngineListener
import kotify.api.playerstatus.VirtualPlaybackEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** #713: Kotify reports ExoPlayer's clock while ExoPlayer holds its track, and ends on its end. */
class ExoClockEngineTest {

    private var wall = 0L
    private var exoHolds = true
    private var ends = 0
    private val engine = ExoClockEngine({ exoHolds }, VirtualPlaybackEngine { wall })

    @Before
    fun setUp() {
        ExoClock.newMedia()
        engine.setListener(object : PlaybackEngineListener {
            override fun onEnded() { ends++ }
        })
        engine.load(durationMs = 200_000, startPositionMs = 0, autoplay = true)
    }

    @Test
    fun aStall_holdsThePosition_andTheWallClockCannotEndTheTrack() {
        ExoClock.record(150_000, playing = false, ready = true, durationMs = 200_000) // rebuffering
        wall = 260_000 // the virtual clock alone would be past the end

        engine.tick()

        assertEquals(150_000L, engine.positionMs)
        assertEquals(0, ends)
    }

    @Test
    fun exoPlayersEnd_advancesOnce() {
        ExoClock.record(200_000, playing = false, ready = true, durationMs = 200_000)

        assertTrue(engine.ended())
        assertFalse(engine.ended())
        wall = 300_000
        engine.tick()

        assertEquals(1, ends)
    }

    @Test
    fun whileExoPlayerLoads_theVirtualClockRunsAsBefore() {
        // New media set, not ready yet: the samples are not this track's.
        wall = 5_000
        assertEquals(5_000L, engine.positionMs)
        assertFalse(engine.ended())
    }

    @Test
    fun aTrackExoPlayerDoesNotHold_isClockedOutByKotify() {
        exoHolds = false // the silent ad clip, a listen-along
        ExoClock.record(0, playing = true, ready = true, durationMs = 1_000)
        wall = 200_000

        engine.tick()

        assertEquals(1, ends)
    }

    @Test
    fun theNextTrack_isNotEndedByThePreviousTracksEnd() {
        // #1299: the old track ended, Kotify loads a shorter next one before ExoPlayer takes new media.
        ExoClock.record(200_000, playing = false, ready = true, durationMs = 200_000)
        engine.load(durationMs = 130_000, startPositionMs = 0, autoplay = true)

        engine.tick()
        assertFalse(engine.ended())
        assertEquals(0, ends)

        // ExoPlayer takes the next track: its clock counts again.
        ExoClock.newMedia()
        ExoClock.record(130_000, playing = false, ready = true, durationMs = 130_000)
        assertTrue(engine.ended())
    }

    @Test
    fun aClipEnd_endsTheTrackBeforeTheMediaDoes() {
        engine.load(durationMs = 100_000, startPositionMs = 0, autoplay = true)
        ExoClock.record(100_200, playing = false, ready = true, durationMs = 200_000)

        engine.tick()

        assertEquals(1, ends)
    }

    @Test
    fun aHandBackToTheVirtualClock_continuesFromExoPlayersPosition() {
        ExoClock.record(90_000, playing = false, ready = true, durationMs = 200_000)
        wall = 150_000
        engine.tick() // re-anchors the virtual clock to ExoPlayer

        exoHolds = false
        assertEquals(90_000L, engine.positionMs)
    }
}
