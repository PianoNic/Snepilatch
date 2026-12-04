package ch.snepilatch.app.logic.playback

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regression guard for the background battery drain. The control-plane wake lock followed
 * playWhenReady alone, and MusicPlaybackService.stop() leaves playWhenReady set. So a transfer to
 * another device, a failed resolve or the end of the queue left the player IDLE or ENDED with the
 * partial wake lock still held, keeping the CPU awake with nothing playing until the service died.
 */
class ControlPlaneLockActionTest {

    @Test
    fun holdsWhilePlayingOrBuffering() {
        assertEquals(ControlPlaneLockAction.HOLD, controlPlaneLockAction(true, Player.STATE_READY))
        assertEquals(ControlPlaneLockAction.HOLD, controlPlaneLockAction(true, Player.STATE_BUFFERING))
    }

    @Test
    fun releasesAtOnceOnPause() {
        listOf(Player.STATE_IDLE, Player.STATE_BUFFERING, Player.STATE_READY, Player.STATE_ENDED).forEach {
            assertEquals(ControlPlaneLockAction.RELEASE, controlPlaneLockAction(false, it))
        }
    }

    @Test
    fun stoppedOrEndedWithPlayWantedOnlyKeepsTheLockForTheGrace() {
        // The bug: stop() (transfer away, failed resolve) and the end of the queue land here, and the
        // lock was held for as long as the service lived.
        assertEquals(ControlPlaneLockAction.RELEASE_AFTER_GRACE, controlPlaneLockAction(true, Player.STATE_IDLE))
        assertEquals(ControlPlaneLockAction.RELEASE_AFTER_GRACE, controlPlaneLockAction(true, Player.STATE_ENDED))
    }
}
