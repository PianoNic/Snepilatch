package ch.snepilatch.app.logic.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPlayRequestTest {

    @Test
    fun `nothing plays without a request`() {
        val request = AutoPlayRequest()
        assertFalse(request.take(initialized = true))
    }

    @Test
    fun `a request plays once`() {
        val request = AutoPlayRequest()
        request.offer()
        assertTrue(request.pending.value)
        assertTrue(request.take(initialized = true))
        assertFalse(request.pending.value)
        assertFalse(request.take(initialized = true))
    }

    @Test
    fun `a request waits for the session instead of being dropped`() {
        val request = AutoPlayRequest()
        request.offer()
        assertFalse(request.take(initialized = false))
        assertTrue(request.pending.value)
        assertTrue(request.take(initialized = true))
    }

    @Test
    fun `a second press after the first was played plays again`() {
        val request = AutoPlayRequest()
        request.offer()
        request.take(initialized = true)
        request.offer()
        assertTrue(request.take(initialized = true))
    }
}
