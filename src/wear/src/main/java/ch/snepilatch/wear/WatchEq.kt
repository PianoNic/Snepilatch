package ch.snepilatch.wear

import android.content.Context
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import ch.snepilatch.app.logic.shared.LokiLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * A headphone EQ from an AutoEq GraphicEQ curve, switched on and off by the user. It runs as an
 * audio effect on ExoPlayer's session: DynamicsProcessing's pre-EQ where the watch has it, else the
 * platform Equalizer. An effect cannot run on offloaded audio, so offload is off while it is on.
 */
object WatchEq {
    private const val TAG = "WearEq"
    private const val DIR = "eq"
    private const val CURVE = "graphiceq.txt"
    private const val PREFS = "watch_eq"
    private const val KEY_ON = "on"
    private const val DEV_FILE = "eq.txt"
    private const val BANDS = 31
    private const val CHANNELS = 2
    private const val MILLI = 1000

    private lateinit var appContext: Context

    private val curveFlow = MutableStateFlow<GraphicEq?>(null)
    val curve: StateFlow<GraphicEq?> = curveFlow

    private val enabledFlow = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = enabledFlow

    // Main thread only: the player the effect is on, and the effect.
    private var player: ExoPlayer? = null
    private var effect: AudioEffect? = null

    // The session the effect sits on; it must be the one the player's audio track plays on.
    private var effectSession: Int? = null

    /** On and with a curve: what decides the effect and the offload. */
    val active: Boolean get() = enabledFlow.value && curveFlow.value != null

    fun init(context: Context) {
        appContext = context.applicationContext
        curveFlow.value = curveFile().takeIf { it.isFile }?.let { GraphicEq.parse(it.readText()) }
        enabledFlow.value = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, false)
    }

    /**
     * Dev builds only: a GraphicEQ file at `getExternalFilesDir(null)/eq.txt` becomes the stored
     * curve once, and is deleted. Prod builds never read it.
     */
    fun importDevFile(context: Context) {
        if (BuildConfig.FLAVOR != "dev") return
        val file = context.getExternalFilesDir(null)?.let { File(it, DEV_FILE) }?.takeIf { it.isFile } ?: return
        val text = file.readText()
        file.delete()
        val eq = GraphicEq.parse(text)
        if (eq == null) {
            LokiLogger.w(TAG, "eq.txt is not a GraphicEQ line, ignored and deleted")
            return
        }
        curveFile().apply { parentFile?.mkdirs() }.writeText(text.trim())
        curveFlow.value = eq
        LokiLogger.i(TAG, "imported ${eq.points.size} points (${eq.minDb}..${eq.maxDb} dB)")
        player?.let(::apply)
    }

    fun setEnabled(on: Boolean) {
        enabledFlow.value = on
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
        player?.let(::apply)
    }

    /** The service's player, to put the effect on. Main thread. */
    fun bind(exo: ExoPlayer) {
        player = exo
        apply(exo)
    }

    fun unbind() {
        release()
        player = null
    }

    /**
     * The effect on or off for [session] (the player's, unless the audio renderer just reported a
     * new one), and offload the other way round. Main thread.
     */
    fun apply(exo: ExoPlayer, session: Int = exo.audioSessionId) {
        release()
        WatchAudio.setOffloadAllowed(exo, allowed = !active)
        LokiLogger.i(TAG, if (active) "on, offload off" else "off, offload on")
        val eq = curveFlow.value?.takeIf { active } ?: return
        if (session == C.AUDIO_SESSION_ID_UNSET) return
        effect = runCatching { dynamics(session, eq) }
            .onFailure { LokiLogger.w(TAG, "DynamicsProcessing unavailable (${it.message}), using the Equalizer") }
            .getOrNull()
            ?: runCatching { equalizer(session, eq) }
                .onFailure { LokiLogger.e(TAG, "No equalizer on this watch: ${it.message}") }
                .getOrNull()
        if (effect == null) return
        effectSession = session
        val playerSession = exo.audioSessionId
        LokiLogger.i(TAG, "attached to session $session (player session $playerSession)")
        if (!sameSession(session, playerSession)) LokiLogger.w(TAG, "the effect's session $session is not the player's $playerSession")
    }

    /**
     * The player or its audio renderer moved to [session]: the effect moves with it. The renderer's
     * report is the one that counts, it is the session the audio track is built on.
     */
    fun sessionChanged(session: Int) {
        val exo = player ?: return
        LokiLogger.i(TAG, "player audio session is now $session (effect on ${effectSession ?: "none"})")
        if (needsReattach(effectSession, session, active)) apply(exo, session)
    }

    private fun dynamics(session: Int, eq: GraphicEq): AudioEffect {
        val bands = eq.bands(BANDS)
        val preEq = DynamicsProcessing.Eq(true, true, bands.size)
        bands.forEachIndexed { i, band -> preEq.setBand(i, DynamicsProcessing.EqBand(true, band.cutoffHz, band.db)) }
        val config = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            CHANNELS,
            true,
            bands.size,
            false,
            0,
            false,
            0,
            false,
        )
            .setPreEqAllChannelsTo(preEq)
            .setInputGainAllChannelsTo(eq.preampDb)
            .build()
        return DynamicsProcessing(0, session, config).apply { enabled = true }.also {
            LokiLogger.i(TAG, "DynamicsProcessing ${bands.size} bands, preamp ${eq.preampDb} dB")
        }
    }

    /** The platform Equalizer's few bands, at the curve's gain at each centre, with the preamp taken off each. */
    private fun equalizer(session: Int, eq: GraphicEq): AudioEffect {
        val equalizer = Equalizer(0, session)
        val range = equalizer.bandLevelRange
        for (band in 0 until equalizer.numberOfBands) {
            val centreHz = equalizer.getCenterFreq(band.toShort()) / MILLI.toFloat()
            val millibels = ((eq.gainAt(centreHz) + eq.preampDb) * 100).toInt().coerceIn(range[0].toInt(), range[1].toInt())
            equalizer.setBandLevel(band.toShort(), millibels.toShort())
        }
        equalizer.enabled = true
        LokiLogger.i(TAG, "Equalizer fallback ${equalizer.numberOfBands} bands, preamp ${eq.preampDb} dB")
        return equalizer
    }

    private fun release() {
        effect?.release()
        effect = null
        effectSession = null
    }

    private fun curveFile() = File(File(appContext.filesDir, DIR), CURVE)
}
