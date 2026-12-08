package ch.snepilatch.app.viewmodel

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import kotify.api.playerstatus.DevicesInfo
import kotify.api.playerstatus.PlayerStateData
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test

/** #1278: a queue edit on a state no device plays claims it first, as the web player does. */
class ClaimBeforeQueueEditTest {

    private val rig = PlaybackTestRig()

    @Before
    fun setUp() {
        rig.install()
        rig.vm.isInitialized.value = true
        coEvery { rig.player.getDevices() } returns DevicesInfo(emptyMap(), null)
        coEvery { rig.player.transferPlaybackHere(any()) } returns true
    }

    @After
    fun tearDown() = rig.uninstall()

    private fun cluster(hasActive: Boolean, isOurs: Boolean) = PlayerStateData(
        is_playing = false, is_paused = true, track = null, position_as_of_timestamp = 0, play_origin = null,
        is_active_device = isOurs, has_active_device = hasActive, active_device_id = if (hasActive) "x" else null, duration = 200_000,
    )

    /** Feeds [state] through the foreground resync and waits until [applied] says it landed. */
    private fun apply(state: PlayerStateData, applied: () -> Boolean) {
        coEvery { rig.player.getState() } returns state
        rig.vm.resyncOnForeground()
        runBlocking { withTimeout(2_000) { while (!applied()) delay(10) } }
    }

    private fun edit() = runBlocking { rig.vm.queueWrite { rig.player.addToQueue(listOf("spotify:track:a")) } }

    @Test
    fun anOrphanedState_isClaimedBeforeTheEdit() {
        apply(cluster(hasActive = false, isOurs = false)) { rig.vm.nobodyActive }

        edit()

        coVerifyOrder {
            rig.player.transferPlaybackHere(true)
            rig.player.addToQueue(listOf("spotify:track:a"))
        }
    }

    @Test
    fun anotherDevicePlaying_isNotClaimed() {
        apply(cluster(hasActive = true, isOurs = false)) { rig.vm.playback.value.durationMs == 200_000L }

        edit()

        coVerify(exactly = 0) { rig.player.transferPlaybackHere(any()) }
    }

    /** #1284: before the first cluster the state is read; another device playing is left alone. */
    @Test
    fun beforeAnyCluster_anotherDevicePlaying_isNotClaimed() {
        coEvery { rig.player.getState() } returns cluster(hasActive = true, isOurs = false)

        edit()

        coVerify(exactly = 0) { rig.player.transferPlaybackHere(any()) }
    }

    /** #1284: an edit right after launch, before any cluster, still claims a state nobody plays. */
    @Test
    fun beforeAnyCluster_anOrphanedState_isClaimed() {
        coEvery { rig.player.getState() } returns cluster(hasActive = false, isOurs = false)
        rig.vm.isStreaming.value = true // the hand-back's track is loaded

        edit()

        coVerify(exactly = 1) { rig.player.transferPlaybackHere(true) }
    }
}
