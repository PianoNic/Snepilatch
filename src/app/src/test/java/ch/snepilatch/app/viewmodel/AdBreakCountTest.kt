package ch.snepilatch.app.viewmodel

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** #1303: the player shows one step per ad, so the ads of one break are counted as they arrive. */
class AdBreakCountTest {

    private val rig = PlaybackTestRig()

    @Before
    fun setUp() = rig.install()

    @After
    fun tearDown() = rig.uninstall()

    @Test
    fun adsInOneBreak_countUp_andANewBreakStartsAtOne() {
        rig.seedStreaming()
        val before = rig.vm.playback.value.track

        rig.vm.handleAd(1000L)
        rig.vm.handleAd(1000L)
        rig.vm.handleAd(1200L)
        assertEquals(3, rig.vm.adBreak.value.count)
        assertEquals(1200L, rig.vm.adBreak.value.clipMs)
        // The song before the break is kept: the state may name the next song while the ads run.
        assertEquals(before, rig.vm.adBreak.value.before)

        // The break ends: the real track clears isAd. The next break counts from one again.
        rig.vm._playback.value = rig.vm._playback.value.copy(isAd = false)
        rig.vm.handleAd(1000L)
        assertEquals(1, rig.vm.adBreak.value.count)
    }
}
