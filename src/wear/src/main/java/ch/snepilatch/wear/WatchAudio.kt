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

    // Offload is turned off for the rest of the process once it stalls a track.
    @Volatile private var offloadOn = false

    // Whether the offload preference was set at all yet, so the first call always sets it.
    @Volatile private var configured = false

    // Set once offload stalled a track: it stays off for the rest of the process.
    @Volatile private var stalled = false

    /**
     * Offload on when [allowed] (the EQ is off), the switch is on and it has not stalled; else off.
     * A change reaches the playing track too: ExoPlayer moves it at its position.
     */
    @OptIn(UnstableApi::class)
    fun setOffloadAllowed(player: ExoPlayer, allowed: Boolean) {
        val on = allowed && switches.offload && !stalled
        if (on == offloadOn && configured) return
        configured = true
        setOffload(player, if (on) AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED else AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
    }

    // Buffered ahead of the position while still buffering, with nothing more loading: the audio is
    // there but the offloaded sink does not take it.
    private const val STALL_AHEAD_MS = 5_000L

    /** The player switches; a dev build reads them from system properties to compare on a device. */
    data class Switches(val offload: Boolean, val dynamicScheduling: Boolean, val bigBuffer: Boolean)

    val switches: Switches by lazy {
        Switches(
            offload = switch("debug.snepi.offload", default = true),
            // Off: with offload it left the player spinning in BUFFERING on the Galaxy Watch 8.
            dynamicScheduling = switch("debug.snepi.dynsched", default = false),
            bigBuffer = switch("debug.snepi.bigbuffer", default = true),
        ).also {
            LokiLogger.i(TAG, "switches offload=${it.offload} dynsched=${it.dynamicScheduling} bigbuffer=${it.bigBuffer}")
        }
    }

    /** [default], unless a dev build sets the property to 1 or 0. */
    private fun switch(property: String, default: Boolean): Boolean {
        if (BuildConfig.FLAVOR != "dev") return default
        val value = runCatching {
            ProcessBuilder("getprop", property).start().inputStream.bufferedReader().use { it.readText().trim() }
        }.getOrDefault("")
        return when (value) {
            "1" -> true
            "0" -> false
            else -> default
        }
    }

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

    /** Offload on where the format allows it (and the switch does); gapless and speed changes are not required of it. */
    @OptIn(UnstableApi::class)
    fun configure(player: ExoPlayer) {
        setOffloadAllowed(player, allowed = !WatchEq.active)
        player.addAudioOffloadListener(object : ExoPlayer.AudioOffloadListener {
            override fun onOffloadedPlayback(offloadedPlayback: Boolean) {
                offloaded = offloadedPlayback
                LokiLogger.i(TAG, "offloaded playback=$offloadedPlayback")
            }
        })
    }

    @OptIn(UnstableApi::class)
    private fun setOffload(player: ExoPlayer, mode: Int) {
        val offload = AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(mode)
            .setIsGaplessSupportRequired(false)
            .setIsSpeedChangeSupportRequired(false)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setAudioOffloadPreferences(offload).build()
        offloadOn = mode != AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
    }

    /**
     * A track stuck buffering with audio buffered and nothing more loading is offload not taking it
     * (seen with YouTube's fragmented MP4 on the Galaxy Watch 8), and the playback loop spins while
     * it waits. Offload goes off, and ExoPlayer moves the track to decoding at the same position.
     * Checked on each state and loading change, never on a timer.
     */
    @OptIn(UnstableApi::class)
    fun recoverFromStall(player: ExoPlayer) {
        if (!offloadOn || player.playbackState != androidx.media3.common.Player.STATE_BUFFERING || player.isLoading) return
        val ahead = player.bufferedPosition - player.currentPosition
        if (ahead < STALL_AHEAD_MS) return
        LokiLogger.w(TAG, "offload stalled at ${player.currentPosition}ms with ${ahead}ms buffered, decoding instead from here on")
        stalled = true
        setOffload(player, AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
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
