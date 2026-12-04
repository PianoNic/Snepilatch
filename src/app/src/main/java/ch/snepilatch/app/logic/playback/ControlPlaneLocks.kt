package ch.snepilatch.app.logic.playback

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.PowerManager
import androidx.media3.common.Player
import ch.snepilatch.app.logic.shared.LokiLogger

/**
 * The playback service's own partial wake lock and Wi-Fi lock.
 *
 * ExoPlayer's WAKE_MODE_NETWORK holds its locks only while it is READY or BUFFERING with play wanted.
 * At STATE_ENDED, and while stopped for a track change, it lets go. But we are a Spfy Connect device:
 * the end-of-track advance and the next stream's resolve run outside ExoPlayer in exactly that gap,
 * and with the screen off the advance stalled until the phone was unlocked. So these locks are held
 * while playing and through that gap, until the next track is loaded. (playUrl clears playWhenReady
 * until its stream is READY, so its buffering runs unlocked, as it always has; playDrmUrl's does not.)
 *
 * The gap is bounded by [GRACE_MS]. The locks used to follow playWhenReady alone, and stop() leaves
 * playWhenReady set, so a transfer to another device, a failed resolve or the end of the queue held
 * the CPU awake with nothing playing for as long as the service lived: hours of background drain.
 *
 * Main thread only.
 */
internal class ControlPlaneLocks(private val context: Context, private val handler: Handler) {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var releasePending = false
    private val releaseAfterGrace = Runnable {
        releasePending = false
        LokiLogger.i(TAG, "[KeepAwake] nothing played for ${GRACE_MS / 1000}s, letting the CPU sleep")
        releaseLocks()
    }

    /** Holds, schedules or drops the locks for the player's current state. */
    fun sync(playWhenReady: Boolean, playbackState: Int) {
        when (controlPlaneLockAction(playWhenReady, playbackState)) {
            ControlPlaneLockAction.HOLD -> {
                cancelPendingRelease()
                acquire()
            }
            ControlPlaneLockAction.RELEASE_AFTER_GRACE -> {
                // Only a held lock needs a deadline, and re-entering this state must not push it back.
                if (isHeld() && !releasePending) {
                    releasePending = true
                    handler.postDelayed(releaseAfterGrace, GRACE_MS)
                }
            }
            ControlPlaneLockAction.RELEASE -> release()
        }
    }

    /** Drops both locks now, e.g. on pause or when the service goes away. */
    fun release() {
        cancelPendingRelease()
        releaseLocks()
    }

    private fun isHeld() = wakeLock?.isHeld == true || wifiLock?.isHeld == true

    private fun cancelPendingRelease() {
        handler.removeCallbacks(releaseAfterGrace)
        releasePending = false
    }

    // Each lock in its own try: one failing (no Wi-Fi service on the device) must not cost the other,
    // and above all must not leave the wake lock held.
    private fun acquire() {
        try {
            val wake = wakeLock ?: (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "snepilatch:playback")
                .apply { setReferenceCounted(false) }
                .also { wakeLock = it }
            if (!wake.isHeld) {
                wake.acquire()
                LokiLogger.i(TAG, "[KeepAwake] partial wake lock acquired")
            }
        } catch (e: Exception) {
            LokiLogger.e(TAG, "[KeepAwake] failed to acquire the wake lock", e)
        }
        try {
            val wifi = wifiLock ?: newWifiLock().also { wifiLock = it }
            if (!wifi.isHeld) {
                wifi.acquire()
                LokiLogger.i(TAG, "[KeepAwake] wifi lock acquired")
            }
        } catch (e: Exception) {
            LokiLogger.e(TAG, "[KeepAwake] failed to acquire the wifi lock", e)
        }
    }

    // WIFI_MODE_FULL (not HIGH_PERF): keep Wi-Fi associated but let the radio power-save between
    // packets. HIGH_PERF, the non-deprecated mode, would pin it at full power for the whole session.
    @Suppress("DEPRECATION")
    private fun newWifiLock(): WifiManager.WifiLock =
        (context.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL, "snepilatch:wifi")
            .apply { setReferenceCounted(false) }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                LokiLogger.i(TAG, "[KeepAwake] partial wake lock released")
            }
        } catch (e: Exception) {
            LokiLogger.e(TAG, "[KeepAwake] failed to release the wake lock", e)
        }
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
                LokiLogger.i(TAG, "[KeepAwake] wifi lock released")
            }
        } catch (e: Exception) {
            LokiLogger.e(TAG, "[KeepAwake] failed to release the wifi lock", e)
        }
    }

    companion object {
        private const val TAG = "MusicService"

        /**
         * How long the locks outlive the player once it stops with play still wanted. The end-of-track
         * advance (a 5s fallback at most) and the next stream's resolve fit well inside it; once the
         * next track buffers with play wanted, the locks are held again with no deadline.
         */
        const val GRACE_MS = 30_000L
    }
}

internal enum class ControlPlaneLockAction { HOLD, RELEASE_AFTER_GRACE, RELEASE }

/**
 * What the control-plane locks should do for the player's state.
 *
 * Held while the player plays or buffers with play wanted. Paused means released now. Play wanted
 * but the player IDLE or ENDED is the gap between tracks, which the advance runs in, so the locks
 * stay for [ControlPlaneLocks.GRACE_MS] and then go: that state is also what a transfer to another
 * device, a failed resolve and the end of the queue leave behind, and nothing ends it.
 */
internal fun controlPlaneLockAction(playWhenReady: Boolean, playbackState: Int): ControlPlaneLockAction = when {
    !playWhenReady -> ControlPlaneLockAction.RELEASE
    playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING -> ControlPlaneLockAction.HOLD
    else -> ControlPlaneLockAction.RELEASE_AFTER_GRACE
}
