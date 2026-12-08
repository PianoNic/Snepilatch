package ch.snepilatch.wear

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import ch.snepilatch.app.logic.shared.LokiLogger

/**
 * Keeps decoding off the watch's CPU: ExoPlayer hands the compressed audio to the DSP (offload)
 * where the watch supports the format, and the sources are asked for the format it can offload.
 * Decoding in software held a CPU core at about a fifth while playing.
 */
object WatchAudio {
    private const val TAG = "WearAudio"
    private const val AAC_RATE = 44_100
    private const val OPUS_RATE = 48_000
    private const val MP4 = "audio/mp4"
    private const val WEBM = "audio/webm"

    /** What the sources are asked for: the offloadable format, AAC when nothing is offloadable. */
    @Volatile var preferredMime = MP4
        private set

    @Volatile private var offloaded = false

    private lateinit var audio: AudioManager

    fun init(context: Context) {
        audio = context.getSystemService(AudioManager::class.java)
        val aac = supported(AudioFormat.ENCODING_AAC_LC, AAC_RATE)
        val opus = supported(AudioFormat.ENCODING_OPUS, OPUS_RATE)
        preferredMime = when {
            aac -> MP4
            opus -> WEBM
            else -> MP4
        }
        LokiLogger.i(TAG, "offload aac supported=$aac, opus supported=$opus: asking the sources for $preferredMime")
    }

    /** Offload on where the format allows it; gapless and speed changes are not required of it. */
    @OptIn(UnstableApi::class)
    fun configure(player: ExoPlayer) {
        val offload = AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
            .setIsGaplessSupportRequired(false)
            .setIsSpeedChangeSupportRequired(false)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setAudioOffloadPreferences(offload).build()
        player.addAudioOffloadListener(object : ExoPlayer.AudioOffloadListener {
            override fun onOffloadedPlayback(offloadedPlayback: Boolean) {
                offloaded = offloadedPlayback
                LokiLogger.i(TAG, "offloaded playback=$offloadedPlayback")
            }

            override fun onSleepingForOffloadChanged(sleepingForOffload: Boolean) {
                LokiLogger.d(TAG, "sleeping for offload=$sleepingForOffload")
            }
        })
    }

    /** One line per track: its format, whether the watch can offload it, and whether it is. */
    @OptIn(UnstableApi::class)
    fun logTrack(player: ExoPlayer) {
        val format = player.audioFormat ?: return
        val mime = format.sampleMimeType ?: return
        val encoding = when (mime) {
            MimeTypes.AUDIO_AAC -> AudioFormat.ENCODING_AAC_LC
            MimeTypes.AUDIO_OPUS -> AudioFormat.ENCODING_OPUS
            else -> null
        }
        val rate = format.sampleRate.takeIf { it > 0 } ?: AAC_RATE
        val supported = encoding?.let { supported(it, rate) } ?: false
        LokiLogger.i(TAG, "offload $mime ${rate}Hz supported=$supported active=$offloaded")
    }

    private fun supported(encoding: Int, rate: Int): Boolean {
        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val offload = AudioManager.DIRECT_PLAYBACK_OFFLOAD_SUPPORTED or AudioManager.DIRECT_PLAYBACK_OFFLOAD_GAPLESS_SUPPORTED
            AudioManager.getDirectPlaybackSupport(format, attributes) and offload != 0
        } else {
            AudioManager.isOffloadedPlaybackSupported(format, attributes)
        }
    }
}
