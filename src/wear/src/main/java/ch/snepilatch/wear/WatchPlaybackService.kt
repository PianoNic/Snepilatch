package ch.snepilatch.wear

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import ch.snepilatch.app.logic.shared.LokiLogger

private const val TAG = "WearService"
private const val MIN_BUFFER_MS = 120_000
private const val MAX_BUFFER_MS = 300_000
private const val START_BUFFER_MS = 2_500
private const val REBUFFER_MS = 5_000

/**
 * Hosts the watch's ExoPlayer and its media session, so playback runs in the foreground and the
 * watch's media controls and headphone buttons reach it. Audio focus is Media3's, as on the phone.
 *
 * The session is added to the service explicitly: Media3 only runs the notification and the
 * foreground state for sessions it was given, and no controller connects to ours to add it.
 * Without that the service never went foreground, and Wear OS paused playback once the app left
 * the screen. Media3 keeps it foreground while playing and buffering and across the gapless step,
 * and leaves it only after a pause has lasted its foreground timeout.
 */
class WatchPlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private var foreground = false

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val exo = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // Off by default (see WatchAudio.switches); offload already lets the playback loop sleep.
            .experimentalSetDynamicSchedulingEnabled(WatchAudio.switches.dynamicScheduling)
            .setLoadControl(loadControl())
            .build()
        // The session is ExoPlayer's own: the EQ follows whatever it reports (a session set here was
        // not the one its audio track ended up on, so the effect sat on an empty session).
        WatchAudio.configure(exo)
        exo.addListener(WatchStream.listener)
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                LokiLogger.e(TAG, "Foreground start not allowed: the app was in the background")
            }
        })
        // No periodic position pushes to controllers: the position only goes out on real changes.
        val built = MediaSession.Builder(this, ConnectPlayer(exo))
            .setSessionActivity(open)
            .setPeriodicPositionUpdateEnabled(false)
            .build()
        session = built
        addSession(built)
        WatchEq.bind(exo)
        exo.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) = WatchEq.sessionChanged(audioSessionId)
        })
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) =
                WatchEq.sessionChanged(audioSessionId)
        })
        WatchStream.attach(exo)
        LokiLogger.i(TAG, "Player service up, session added")
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        super.onUpdateNotification(session, startInForegroundRequired)
        if (startInForegroundRequired == foreground) return
        foreground = startInForegroundRequired
        if (foreground) {
            LokiLogger.i(TAG, "foreground with notification ${DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID}")
        } else {
            LokiLogger.i(TAG, "left foreground (paused or stopped)")
        }
    }

    /** A big buffer filled in bursts, so the radio and the loading thread sleep in between; else Media3's default. */
    @OptIn(UnstableApi::class)
    private fun loadControl(): DefaultLoadControl {
        if (!WatchAudio.switches.bigBuffer) return DefaultLoadControl()
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, START_BUFFER_MS, REBUFFER_MS)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        LokiLogger.i(TAG, "left foreground (service destroyed)")
        WatchEq.unbind()
        WatchStream.detach()
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}

/**
 * What the media session drives: the system's play, pause and skip go through Connect like the
 * watch's own buttons, not straight into ExoPlayer, so the account follows them.
 */
private class ConnectPlayer(player: Player) : ForwardingPlayer(player) {
    override fun play() = WatchPlayback.play()

    override fun pause() = WatchPlayback.pause()

    override fun seekToNext() = WatchPlayback.next()

    override fun seekToNextMediaItem() = WatchPlayback.next()

    override fun seekToPrevious() = WatchPlayback.previous()

    override fun seekToPreviousMediaItem() = WatchPlayback.previous()

    override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
        .addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        )
        .build()

    override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)
}
