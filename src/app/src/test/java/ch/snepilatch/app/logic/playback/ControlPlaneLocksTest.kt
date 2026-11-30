package ch.snepilatch.app.logic.playback

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.PowerManager
import androidx.media3.common.Player
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The timer half of the background-drain fix: a player left IDLE or ENDED with play wanted (a
 * transfer away, a failed resolve, the end of the queue) must let the CPU sleep after the grace,
 * and a track that starts playing inside the grace must keep its locks.
 */
class ControlPlaneLocksTest {

    private var wakeHeld = false
    private var wifiHeld = false
    private val pending = mutableListOf<Runnable>()
    private val wake = mockk<PowerManager.WakeLock>(relaxed = true)
    private val wifi = mockk<WifiManager.WifiLock>(relaxed = true)
    private val handler = mockk<Handler>()
    private lateinit var locks: ControlPlaneLocks

    @Before
    fun setUp() {
        every { wake.isHeld } answers { wakeHeld }
        every { wake.acquire() } answers { wakeHeld = true }
        every { wake.release() } answers { wakeHeld = false }
        every { wifi.isHeld } answers { wifiHeld }
        every { wifi.acquire() } answers { wifiHeld = true }
        every { wifi.release() } answers { wifiHeld = false }

        val power = mockk<PowerManager> { every { newWakeLock(any(), any()) } returns wake }
        val wifiManager = mockk<WifiManager> { every { createWifiLock(any<Int>(), any()) } returns wifi }
        val context = mockk<Context> {
            every { getSystemService(Context.POWER_SERVICE) } returns power
            every { getSystemService(Context.WIFI_SERVICE) } returns wifiManager
        }
        val posted = slot<Runnable>()
        every { handler.postDelayed(capture(posted), ControlPlaneLocks.GRACE_MS) } answers {
            pending += posted.captured
            true
        }
        every { handler.removeCallbacks(any<Runnable>()) } answers { pending.remove(firstArg<Runnable>()) }

        locks = ControlPlaneLocks(context, handler)
    }

    private fun fireGrace() {
        val due = pending.toList()
        pending.clear()
        due.forEach { it.run() }
    }

    @Test
    fun stoppedWithPlayWantedReleasesAfterTheGrace() {
        locks.sync(true, Player.STATE_READY)
        assertTrue(wakeHeld && wifiHeld)

        // Transfer away / failed resolve: stop() leaves playWhenReady set and the player IDLE.
        locks.sync(true, Player.STATE_IDLE)
        assertTrue("kept through the gap between tracks", wakeHeld)
        assertEquals(1, pending.size)

        fireGrace()
        assertFalse(wakeHeld)
        assertFalse(wifiHeld)
    }

    @Test
    fun reenteringTheGapDoesNotPushTheDeadlineBack() {
        locks.sync(true, Player.STATE_READY)
        locks.sync(true, Player.STATE_ENDED)
        locks.sync(true, Player.STATE_IDLE)
        assertEquals(1, pending.size)
        verify(exactly = 1) { handler.postDelayed(any(), ControlPlaneLocks.GRACE_MS) }
    }

    @Test
    fun theNextTrackPlayingInsideTheGraceKeepsTheLocks() {
        locks.sync(true, Player.STATE_READY)
        locks.sync(true, Player.STATE_ENDED)
        locks.sync(true, Player.STATE_BUFFERING)
        assertTrue(pending.isEmpty())

        fireGrace()
        assertTrue(wakeHeld && wifiHeld)
    }

    @Test
    fun pauseReleasesAtOnceAndCancelsTheGrace() {
        locks.sync(true, Player.STATE_READY)
        locks.sync(true, Player.STATE_ENDED)
        locks.sync(false, Player.STATE_ENDED)
        assertFalse(wakeHeld)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun nothingToReleaseSchedulesNothing() {
        locks.sync(true, Player.STATE_IDLE)
        assertTrue(pending.isEmpty())
        assertFalse(wakeHeld)
    }
}
