package ch.snepilatch.app.logic.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import ch.snepilatch.app.logic.shared.LokiLogger
import ch.snepilatch.app.logic.shared.loadCookies
import ch.snepilatch.app.viewmodel.HeadlessStart

/**
 * Receives hardware media-button intents (Bluetooth headphones, wired headset
 * button, car infotainment) when the app process is cold.
 *
 * When the system routes `ACTION_MEDIA_BUTTON` here with a KEYCODE_MEDIA_PLAY
 * (or PLAY_PAUSE / HEADSETHOOK), we start the player service and play without a
 * screen ([HeadlessStart]). Opening MainActivity from here is blocked by Android
 * (a background activity start), so the press did nothing (#1258). A media button
 * broadcast may start a foreground service, which is all this needs.
 *
 * We only do this when the user has saved cookies, i.e. they're logged in.
 */
class MediaButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_BUTTON) return
        val keyEvent: KeyEvent? = @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        if (keyEvent == null || keyEvent.action != KeyEvent.ACTION_DOWN) return
        val code = keyEvent.keyCode
        val isPlayKey = code == KeyEvent.KEYCODE_MEDIA_PLAY ||
                code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                code == KeyEvent.KEYCODE_HEADSETHOOK
        if (!isPlayKey) return

        // If the service is already running, let the existing MediaSession path
        // handle it — we only exist to wake the process from cold.
        if (MusicPlaybackService.instance != null) {
            LokiLogger.d(TAG, "Service alive, skipping cold-launch path")
            return
        }

        // Need saved cookies to bootstrap — otherwise we'd just land the user
        // on the login screen, which isn't what they wanted.
        val cookies = try { loadCookies(context) } catch (_: Exception) { null }
        if (cookies == null) {
            LokiLogger.d(TAG, "No saved cookies — ignoring cold media-button press")
            return
        }

        LokiLogger.i(TAG, "Cold media-button press (keyCode=$code), starting playback without the app")
        context.startForegroundService(Intent(context, MusicPlaybackService::class.java))
        HeadlessStart.play(context)
    }

    companion object {
        private const val TAG = "MediaButtonReceiver"
    }
}
