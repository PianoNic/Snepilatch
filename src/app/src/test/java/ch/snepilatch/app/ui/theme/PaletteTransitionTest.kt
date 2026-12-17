package ch.snepilatch.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/** The album-art accent fades between tracks; these pin that the fade stays vivid on the way. */
class PaletteTransitionTest {

    private fun chroma(color: Color): Float = color.convert(ColorSpaces.Oklab).let { hypot(it.green, it.blue) }

    @Test
    fun endpointsAreTheInputs() {
        val from = Color(0xFFE05A2B)
        val to = Color(0xFF2B6BE0)
        assertColor(from, lerpOklch(from, to, 0f))
        assertColor(to, lerpOklch(from, to, 1f))
    }

    /** A straight Oklab blend of orange and blue passes near grey; OKLCH keeps the chroma up. */
    @Test
    fun midpointBetweenOppositeHuesStaysSaturated() {
        val orange = Color(0xFFE05A2B)
        val blue = Color(0xFF2B6BE0)
        val mid = lerpOklch(orange, blue, 0.5f)
        assertTrue(chroma(mid) > 0.6f * minOf(chroma(orange), chroma(blue)))
    }

    /** Red to magenta is a short step on the hue wheel and must not swing through green and blue. */
    @Test
    fun hueTakesTheShortWayRound() {
        val mid = lerpOklch(Color(0xFFE02B3A), Color(0xFFD02BB0), 0.5f)
        assertTrue("midpoint went green: $mid", mid.green < mid.red && mid.green < mid.blue)
    }

    /** The default palette is grey; fading out of it should not borrow a random hue from the grey. */
    @Test
    fun fromGreyKeepsTheTargetHue() {
        val mid = lerpOklch(Color(0xFFB3B3B3), Color(0xFF2B6BE0), 0.5f)
        assertTrue("midpoint not bluish: $mid", mid.blue > mid.red && mid.blue > mid.green)
    }

    private fun assertColor(expected: Color, actual: Color) {
        assertEquals(expected.red, actual.red, 0.01f)
        assertEquals(expected.green, actual.green, 0.01f)
        assertEquals(expected.blue, actual.blue, 0.01f)
    }
}
