package ch.snepilatch.wear

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Hosts the watch's ExoPlayer and its media session, so playback runs in the foreground and the
 * watch's media controls and headphone buttons reach it. Audio focus is Media3's, as on the phone.
 */
class WatchPlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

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
            .build()
        exo.addListener(WatchPlayback.exoListener)
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, ConnectPlayer(exo)).setSessionActivity(open).build()
        setMediaNotificationProvider(OngoingNotificationProvider(this))
        WatchPlayback.attach(exo)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        WatchPlayback.detach()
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
