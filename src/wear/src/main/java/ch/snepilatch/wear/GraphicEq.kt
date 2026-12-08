package ch.snepilatch.wear

import kotlin.math.ln
import kotlin.math.pow

/** Whether the effect on [effect] must move to [player], the session the audio now plays on. */
internal fun needsReattach(effect: Int?, player: Int, active: Boolean): Boolean =
    active && player != UNSET_SESSION && effect != player

/** The effect sits on the session the player plays on. */
internal fun sameSession(effect: Int, player: Int): Boolean = effect == player

/** Media3's C.AUDIO_SESSION_ID_UNSET, kept here so the rule above needs no Media3 on a unit test. */
internal const val UNSET_SESSION = 0

/**
 * A headphone curve in AutoEq's GraphicEQ format: `GraphicEQ: 20 0.0; 21 0.5; ...; 19871 -2.0`,
 * frequency in Hz and gain in dB, frequencies rising.
 */
class GraphicEq(val points: List<Point>) {
    data class Point(val hz: Float, val db: Float)

    /** One equalizer band: its upper edge (DynamicsProcessing's cutoff), centre and gain. */
    data class Band(val cutoffHz: Float, val centreHz: Float, val db: Float)

    val minDb: Float get() = points.minOf { it.db }
    val maxDb: Float get() = points.maxOf { it.db }

    /** The input gain that keeps the curve's highest boost from clipping: minus that boost, or 0. */
    val preampDb: Float get() = if (maxDb > 0f) -maxDb else 0f

    /** The gain at [hz], interpolated on a log-frequency scale, held flat past either end. */
    fun gainAt(hz: Float): Float {
        if (hz <= points.first().hz) return points.first().db
        if (hz >= points.last().hz) return points.last().db
        val upper = points.indexOfFirst { it.hz >= hz }
        val a = points[upper - 1]
        val b = points[upper]
        val t = (ln(hz) - ln(a.hz)) / (ln(b.hz) - ln(a.hz))
        return a.db + (b.db - a.db) * t
    }

    /** [count] bands spaced evenly in log frequency from [fromHz] to [toHz], each at the curve's gain at its centre. */
    fun bands(count: Int, fromHz: Float = LOWEST_HZ, toHz: Float = HIGHEST_HZ): List<Band> {
        val ratio = toHz / fromHz
        return (1..count).map { i ->
            val lower = fromHz * ratio.pow((i - 1).toFloat() / count)
            val upper = fromHz * ratio.pow(i.toFloat() / count)
            val centre = kotlin.math.sqrt(lower * upper)
            Band(cutoffHz = upper, centreHz = centre, db = gainAt(centre))
        }
    }

    companion object {
        private const val PREFIX = "GraphicEQ:"
        const val LOWEST_HZ = 20f
        const val HIGHEST_HZ = 20_000f
        private const val MIN_POINTS = 2

        /** The curve in [text], or null when it is not a well formed GraphicEQ line. */
        fun parse(text: String): GraphicEq? {
            val body = text.trim().takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX) ?: return null
            val pairs = body.split(';').map { it.trim() }.filter { it.isNotEmpty() }
            val points = pairs.mapNotNull(::point)
            val complete = points.size == pairs.size && points.size >= MIN_POINTS
            val rising = points.zipWithNext().all { (a, b) -> b.hz > a.hz }
            return if (complete && rising) GraphicEq(points) else null
        }

        /** One "frequency gain" pair, or null when it is not two finite numbers with a positive frequency. */
        private fun point(pair: String): Point? {
            val parts = pair.split(Regex("\\s+"))
            val hz = parts.getOrNull(0)?.toFloatOrNull()
            val db = parts.getOrNull(1)?.toFloatOrNull()
            if (parts.size != 2 || hz == null || db == null) return null
            return Point(hz, db).takeIf { hz.isFinite() && db.isFinite() && hz > 0f }
        }
    }
}
