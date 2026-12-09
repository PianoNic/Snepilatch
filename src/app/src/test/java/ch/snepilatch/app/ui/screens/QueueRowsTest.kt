package ch.snepilatch.app.ui.screens

import ch.snepilatch.app.data.TrackInfo
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class QueueRowsTest {

    private fun track(uri: String): TrackInfo = mockk { every { this@mockk.uri } returns uri }
    private val a = track("a")
    private val b = track("b")
    private val c = track("c")

    @Test
    fun theNextRowKeepsItsKeyWhenItBecomesNowPlaying() {
        // The queue already dropped "b": its key moves up, nothing is hidden.
        val view = queueRows(b, listOf("q2" to c), queuedCount = 1, carried = "q1")
        assertEquals("q1", view.nowKey)
        assertEquals(listOf("q2"), view.rows.map { it.first })
        assertEquals(0, view.hidden)
    }

    @Test
    fun aQueueThatHasNotCaughtUpHidesTheRowThatMovedUp() {
        val view = queueRows(b, listOf("q1" to b, "q2" to c), queuedCount = 1, carried = "q1")
        assertEquals("q1", view.nowKey)
        assertEquals(listOf("q2"), view.rows.map { it.first })
        assertEquals(0, view.queuedCount)
        assertEquals(1, view.hidden)
    }

    @Test
    fun aLaterCopyOfTheTrackStaysAndTheNowRowGetsAKeyOfItsOwn() {
        val view = queueRows(a, listOf("q1" to b, "q2" to a), queuedCount = 0, carried = null)
        assertEquals("now:a", view.nowKey)
        assertEquals(2, view.rows.size)
        assertEquals(0, view.hidden)
    }

    @Test
    fun aQueueThatMovedOnBeforeTheTrackHoldsItsHead() {
        val drawn = QueueSnapshot(listOf("q1" to b, "q2" to c), queuedCount = 1)
        val queue = listOf("q2" to c)
        // Still on "a": the head waits for the track change, so it can fly up.
        assertEquals(true, headPoppedAhead(drawn, queue, nowUri = "a", removedKey = null))
        // The track changed to it, or it was swiped away here: not held.
        assertEquals(false, headPoppedAhead(drawn, queue, nowUri = "b", removedKey = null))
        assertEquals(false, headPoppedAhead(drawn, queue, nowUri = "a", removedKey = "q1"))
        // Any other change is not the head moving on.
        assertEquals(false, headPoppedAhead(drawn, listOf("q3" to c), nowUri = "a", removedKey = null))
    }
}
