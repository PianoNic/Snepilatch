package ch.snepilatch.wear

import android.content.Context
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.google.common.collect.ImmutableList

/**
 * Media3's own playback notification, made an Ongoing Activity: while it is up, the watch face shows
 * an indicator that returns to the app with a tap. Every notification the default provider makes,
 * including the ones it remakes once the artwork has loaded, goes through [ongoing].
 */
@OptIn(UnstableApi::class)
class OngoingNotificationProvider(private val context: Context) : MediaNotification.Provider {
    private val base = DefaultMediaNotificationProvider(context)

    /** The id of the last notification made, for the service's foreground log line. */
    @Volatile var lastNotificationId: Int? = null
        private set

    override fun createNotification(
        mediaSession: MediaSession,
        mediaButtonPreferences: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        onNotificationChangedCallback: MediaNotification.Provider.Callback,
    ): MediaNotification {
        val notification = base.createNotification(mediaSession, mediaButtonPreferences, actionFactory) { changed ->
            onNotificationChangedCallback.onNotificationChanged(ongoing(mediaSession, changed))
        }
        return ongoing(mediaSession, notification)
    }

    override fun handleCustomCommand(session: MediaSession, action: String, extras: Bundle): Boolean =
        base.handleCustomCommand(session, action, extras)

    override fun getNotificationChannelInfo(): MediaNotification.Provider.NotificationChannelInfo =
        base.notificationChannelInfo

    /** Applied to the builder before the notification is built and posted, as Wear OS requires. */
    private fun ongoing(session: MediaSession, media: MediaNotification): MediaNotification {
        val builder = NotificationCompat.Builder(context, media.notification).setOngoing(true)
        val metadata = session.player.mediaMetadata
        val status = listOfNotNull(metadata.title, metadata.artist)
            .joinToString(" - ")
            .ifBlank { context.getString(R.string.app_name) }
        val ongoing = OngoingActivity.Builder(context, media.notificationId, builder)
            .setStaticIcon(R.drawable.ic_play_arrow_rounded)
            .setStatus(Status.Builder().addTemplate(status).build())
        session.sessionActivity?.let { ongoing.setTouchIntent(it) }
        ongoing.build().apply(context)
        lastNotificationId = media.notificationId
        return MediaNotification(media.notificationId, builder.build())
    }
}
