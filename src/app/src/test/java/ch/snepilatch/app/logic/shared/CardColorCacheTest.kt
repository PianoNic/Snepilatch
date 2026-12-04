package ch.snepilatch.app.logic.shared

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #1212: Home card colours are read once per cover and never shown on another cover's card. */
class CardColorCacheTest {

    private fun colors(c: Color) = CardColors(c, c, c)

    @Test
    fun `keeps colours per url`() {
        val cache = CardColorCache(capacity = 2)
        cache.put("a", colors(Color.Red))
        assertEquals(colors(Color.Red), cache["a"])
        assertNull(cache["b"])
    }

    @Test
    fun `drops the least recently read url past its capacity`() {
        val cache = CardColorCache(capacity = 2)
        cache.put("a", colors(Color.Red))
        cache.put("b", colors(Color.Green))
        cache["a"]
        cache.put("c", colors(Color.Blue))
        assertEquals(colors(Color.Red), cache["a"])
        assertNull(cache["b"])
        assertEquals(colors(Color.Blue), cache["c"])
    }

    @Test
    fun `colours read for one cover are not shown for another`() {
        val read = CoverColors("a", colors(Color.Red))
        assertEquals(colors(Color.Red), read.forCover("a"))
        assertNull(read.forCover("b"))
        assertNull(read.forCover(null))
    }
}
