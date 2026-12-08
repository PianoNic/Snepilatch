package ch.snepilatch.app.logic.shared

import androidx.palette.graphics.Palette

/**
 * The accent a cover gives the now playing screen: its first usable swatch, vibrant before muted,
 * or null when none reads well. Shared by the phone's theme and the watch.
 */
fun accentOf(palette: Palette): Int? = listOfNotNull(
    palette.vibrantSwatch?.rgb,
    palette.lightVibrantSwatch?.rgb,
    palette.darkVibrantSwatch?.rgb,
    palette.mutedSwatch?.rgb,
    palette.lightMutedSwatch?.rgb,
    palette.darkMutedSwatch?.rgb,
).firstOrNull { isUsablePaletteColor(it) }

/**
 * Filters out palette swatches that don't read well against the now-playing UI.
 * Rejects colors that are too bright, too dark, green-dominant, or neon.
 */
private fun isUsablePaletteColor(color: Int): Boolean {
    val r = (color shr 16) and 0xFF
    val g = (color shr 8) and 0xFF
    val b = color and 0xFF
    val brightness = (r * 299 + g * 587 + b * 114) / 1000
    if (brightness > 220 || brightness < 40) return false
    val max = maxOf(r, g, b).toFloat()
    val min = minOf(r, g, b).toFloat()
    val sat = if (max == 0f) 0f else (max - min) / max
    // Reject green-dominant hues
    if (sat > 0.3f && g == max.toInt() && g > 80) return false
    // Reject neon / overly saturated
    if (sat > 0.85f && brightness > 150) return false
    return true
}
