package ch.snepilatch.app.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class QueueDragTravelTest {

    @Test
    fun aRowStopsAtTheEdgesOfItsOwnSection() {
        // Queued rows 0..2, up next 3..7, rows 100 px tall.
        assertEquals(-100f..100f, dragTravel(0..2, from = 1, rowHeight = 100))
        assertEquals(0f..400f, dragTravel(3..7, from = 3, rowHeight = 100))
        assertEquals(-400f..0f, dragTravel(3..7, from = 7, rowHeight = 100))
    }
}
