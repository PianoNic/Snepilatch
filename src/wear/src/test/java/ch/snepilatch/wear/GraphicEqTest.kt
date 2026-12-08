package ch.snepilatch.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphicEqTest {

    private val curve = "GraphicEQ: 20 0.0; 100 6.0; 1000 0.0; 10000 -8.0"

    @Test
    fun aWellFormedLineParses() {
        val eq = GraphicEq.parse(curve)
        assertNotNull(eq)
        eq!!
        assertEquals(4, eq.points.size)
        assertEquals(-8f, eq.minDb)
        assertEquals(6f, eq.maxDb)
    }

    @Test
    fun malformedLinesAreRejected() {
        assertNull(GraphicEq.parse("20 0.0; 100 6.0"))
        assertNull(GraphicEq.parse("GraphicEQ: 20 0.0; 100 loud"))
        assertNull(GraphicEq.parse("GraphicEQ: 20 0.0; 100"))
        assertNull(GraphicEq.parse("GraphicEQ: 100 0.0; 20 6.0"))
        assertNull(GraphicEq.parse("GraphicEQ: 20 0.0"))
        assertNull(GraphicEq.parse("GraphicEQ: 0 0.0; 20 1.0"))
    }

    @Test
    fun gainsInterpolateOnALogFrequencyScale() {
        val eq = GraphicEq.parse(curve)!!
        // Half way between 100 and 1000 Hz in log frequency is about 316 Hz.
        assertEquals(3f, eq.gainAt(316.2278f), 0.01f)
        assertEquals(6f, eq.gainAt(100f), 0.001f)
        assertEquals(0f, eq.gainAt(5f), 0.001f)
        assertEquals(-8f, eq.gainAt(20_000f), 0.001f)
    }

    @Test
    fun bandsCoverTheRangeInRisingOrder() {
        val bands = GraphicEq.parse(curve)!!.bands(31)
        assertEquals(31, bands.size)
        assertEquals(20_000f, bands.last().cutoffHz, 1f)
        assertTrue(bands.zipWithNext().all { (a, b) -> b.cutoffHz > a.cutoffHz })
        assertTrue(bands.all { it.centreHz < it.cutoffHz })
    }

    @Test
    fun theEffectFollowsThePlayersSession() {
        // The bug seen on the watch: the effect on 553, the audio on 561.
        assertTrue(needsReattach(effect = 553, player = 561, active = true))
        assertFalse(sameSession(553, 561))
        assertFalse(needsReattach(effect = 561, player = 561, active = true))
        assertTrue(needsReattach(effect = null, player = 561, active = true))
        assertFalse(needsReattach(effect = null, player = UNSET_SESSION, active = true))
        assertFalse(needsReattach(effect = 553, player = 561, active = false))
    }

    @Test
    fun thePreampTakesBackTheHighestBoost() {
        assertEquals(-6f, GraphicEq.parse(curve)!!.preampDb)
        assertEquals(0f, GraphicEq.parse("GraphicEQ: 20 -1.0; 100 -3.0")!!.preampDb)
    }
}
