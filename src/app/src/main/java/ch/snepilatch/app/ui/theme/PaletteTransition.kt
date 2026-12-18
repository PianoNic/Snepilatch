package ch.snepilatch.app.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import ch.snepilatch.app.data.ThemeColors
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

private const val PALETTE_TRANSITION_MS = 500

/** Below this Oklab chroma a colour reads as grey, so its hue is noise and the other side's hue is used. */
private const val GREY_CHROMA = 0.02f

private const val TWO_PI = (2 * PI).toFloat()

/**
 * Follows [target] with a short eased cross-fade instead of a hard cut. A new target mid-fade starts
 * from whatever is on screen, so a quick skip never snaps back.
 */
@Composable
internal fun animatePalette(target: ThemeColors): ThemeColors {
    var from by remember { mutableStateOf(target) }
    var to by remember { mutableStateOf(target) }
    val progress = remember { Animatable(1f) }
    LaunchedEffect(target) {
        if (target == to) return@LaunchedEffect
        from = from.lerp(to, progress.value)
        to = target
        progress.snapTo(0f)
        progress.animateTo(1f, tween(PALETTE_TRANSITION_MS, easing = EaseInOutCubic))
    }
    return from.lerp(to, progress.value)
}

private fun ThemeColors.lerp(other: ThemeColors, t: Float): ThemeColors = when (t) {
    0f -> this
    1f -> other
    else -> ThemeColors(
        primary = lerpOklch(primary, other.primary, t),
        primaryDark = lerpOklch(primaryDark, other.primaryDark, t),
        surface = lerpOklch(surface, other.surface, t),
        gradientTop = lerpOklch(gradientTop, other.gradientTop, t),
        gradientBottom = lerpOklch(gradientBottom, other.gradientBottom, t),
    )
}

/**
 * Blends in OKLCH: lightness, chroma and hue move on their own, with the hue taking the short way
 * round. A straight Oklab or sRGB blend between distant hues cuts through grey halfway; this keeps
 * the colour saturated the whole way.
 */
internal fun lerpOklch(from: Color, to: Color, t: Float): Color {
    val a = Lch.of(from)
    val b = Lch.of(to)
    val hueFrom = if (a.c < GREY_CHROMA) b.h else a.h
    val hueTo = if (b.c < GREY_CHROMA) hueFrom else b.h
    val delta = ((hueTo - hueFrom) % TWO_PI + TWO_PI + PI.toFloat()) % TWO_PI - PI.toFloat()
    val l = a.l + (b.l - a.l) * t
    val c = a.c + (b.c - a.c) * t
    val h = hueFrom + delta * t
    return Color(
        red = l.coerceIn(0f, 1f),
        green = (c * cos(h)).coerceIn(-0.5f, 0.5f),
        blue = (c * sin(h)).coerceIn(-0.5f, 0.5f),
        alpha = from.alpha + (to.alpha - from.alpha) * t,
        colorSpace = ColorSpaces.Oklab,
    ).convert(ColorSpaces.Srgb)
}

private data class Lch(val l: Float, val c: Float, val h: Float) {
    companion object {
        fun of(color: Color): Lch {
            val lab = color.convert(ColorSpaces.Oklab)
            return Lch(lab.red, hypot(lab.green, lab.blue), atan2(lab.blue, lab.green))
        }
    }
}
