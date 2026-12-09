package ch.snepilatch.app.ui.shared

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.util.lerp
import ch.snepilatch.app.R
import ch.snepilatch.app.data.AdBreak
import ch.snepilatch.app.ui.theme.SnepilatchGray
import coil.compose.AsyncImage
import kotlin.math.PI
import kotlin.math.sin

/** Shrunk covers in an ad break: their scale and how far each sits from the middle, in cover widths. */
private const val SMALL = 0.46f
private const val SHIFT = 0.24f

/** Off the frame, in cover widths: where a cover enters from and leaves to, at full size. */
private const val OFF = 1.1f

/**
 * The cover during an ad break (#1303). The playing cover shrinks to the left and the next song's comes
 * in full size from the right and shrinks beside it; under them an [AdBreakIndicator]. When the break
 * ends both grow back to full size, the old one sliding out left and the new one into place, the way
 * the strip swipes between songs. Outside a break [strip] is the cover, untouched: it is only hidden
 * while this draws, and has made its own track change underneath by the time it shows again.
 */
@Composable
fun AdBreakCover(
    isAd: Boolean,
    artUrl: String?,
    nextUrl: String?,
    adBreak: AdBreak,
    accent: Color,
    modifier: Modifier = Modifier,
    strip: @Composable () -> Unit,
) {
    // The strip's own corners, so the covers it hands over to look the same.
    val shape = RoundedCornerShape(16.dp)
    val enter = remember { Animatable(if (isAd) 1f else 0f) }
    val exit = remember { Animatable(0f) }
    var showing by remember { mutableStateOf(isAd) }
    var leftUrl by remember { mutableStateOf(artUrl) }
    var rightUrl by remember { mutableStateOf(nextUrl) }

    LaunchedEffect(isAd) {
        if (isAd) {
            // The song before the break stays the left cover until it ends. The state can already name
            // the song after the ads, which is then the right cover rather than the queue's next.
            if (!showing) leftUrl = adBreak.before?.albumArt ?: artUrl
            rightUrl = artUrl.takeIf { it != leftUrl } ?: nextUrl
            showing = true
            exit.snapTo(0f)
            enter.animateTo(1f, tween(480, easing = FastOutSlowInEasing))
        } else if (showing) {
            // The real track has landed: it is the cover that grows into place.
            artUrl?.let { rightUrl = it }
            exit.animateTo(1f, tween(520, easing = FastOutSlowInEasing))
            showing = false
            enter.snapTo(0f)
            exit.snapTo(0f)
        }
    }
    // The queue can name the next song a moment after the break begins.
    LaunchedEffect(artUrl, nextUrl) {
        if (isAd) (artUrl.takeIf { it != leftUrl } ?: nextUrl)?.let { rightUrl = it }
    }

    Box(modifier) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (showing) 0f else 1f }) { strip() }
        if (showing) {
            // Going back mirrors it all: the playing cover moves right and the one going back to comes
            // in from the left, as the strip slides when you go back.
            val side = if (adBreak.backward) -1f else 1f
            // The strip under the break is hidden but would still take a swipe, changing tracks under
            // covers it no longer shows. Nothing on the cover reacts until the break is over.
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                        }
                    },
            )
            // Read in the draw layer only, so the animation redraws each frame without recomposing.
            BreakCover(leftUrl, shape) {
                val p = enter.value
                val q = exit.value
                translationX = side * size.width * (if (q > 0f) lerp(-SHIFT, -OFF, q) else lerp(0f, -SHIFT, p))
                val s = if (q > 0f) lerp(SMALL, 1f, q) else lerp(1f, SMALL, p)
                scaleX = s
                scaleY = s
            }
            BreakCover(rightUrl, shape) {
                val p = enter.value
                val q = exit.value
                translationX = side * size.width * (if (q > 0f) lerp(SHIFT, 0f, q) else lerp(OFF, SHIFT, p))
                val s = if (q > 0f) lerp(SMALL, 1f, q) else lerp(1f, SMALL, p)
                scaleX = s
                scaleY = s
            }
            AdBreakIndicator(
                adBreak = adBreak,
                accent = accent,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 20.dp)
                    .graphicsLayer { alpha = enter.value * (1f - exit.value) },
            )
        }
    }
}

@Composable
private fun BreakCover(url: String?, shape: Shape, layer: androidx.compose.ui.graphics.GraphicsLayerScope.() -> Unit) {
    AsyncImage(
        model = url,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer(layer)
            .clip(shape)
            .background(SnepilatchGray),
    )
}

/**
 * "Skipping ad…" over one step per ad that fills while it plays. The ad count is only known as the ads
 * arrive, so a step appears with its ad.
 */
@Composable
fun AdBreakIndicator(adBreak: AdBreak, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            stringResource(R.string.now_playing_skipping_ad),
            color = Color.White.copy(alpha = 0.85f),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            repeat(adBreak.count.coerceAtLeast(1)) { i -> AdStep(current = i == adBreak.count - 1, adBreak = adBreak, accent = accent) }
        }
    }
}

@Composable
private fun AdStep(current: Boolean, adBreak: AdBreak, accent: Color) {
    val fill = remember(adBreak.count, current) { Animatable(if (current) 0f else 1f) }
    LaunchedEffect(adBreak.count, current) {
        if (current) fill.animateTo(1f, tween(adBreak.clipMs.toInt().coerceAtLeast(1), easing = LinearEasing))
    }
    Box(Modifier.width(22.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.18f))) {
        Box(Modifier.fillMaxWidth(fill.value).height(4.dp).background(if (current) accent else Color.White))
    }
}

/**
 * The progress bar during an ad break (#1303). At [progress] 0 it is the bar's own grey track, straight,
 * in its exact place; up to 0.5 it takes on [color], and from there it starts to wave, so the bar seems
 * to lose only its handle and come alive. Read in the draw phase, so the change redraws without
 * recomposing.
 */
@Composable
fun AdWave(color: Color, track: Color, progress: () -> Float, modifier: Modifier = Modifier) {
    val phase by rememberInfiniteTransition(label = "adWave").animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
        label = "adWavePhase",
    )
    Canvas(modifier.fillMaxWidth().height(36.dp)) {
        val t = progress()
        val tint = (t / 0.5f).coerceIn(0f, 1f)
        val wiggle = ((t - 0.5f) / 0.5f).coerceIn(0f, 1f)
        val wave = 50.dp.toPx()
        val amp = 4.5.dp.toPx() * wiggle
        val mid = size.height / 2
        // As thick as the bar's grey track (16dp) and over the same stretch: the track sits 6dp inside
        // the slider on each side, and a round cap reaches half the stroke past the path's end.
        val thick = 16.dp.toPx()
        val start = 6.dp.toPx() + thick / 2
        val end = size.width - start
        val path = Path()
        var x = start
        path.moveTo(x, mid + amp * sin(phase + x / wave * 2 * PI.toFloat()))
        while (x < end) {
            x = minOf(x + 2f, end)
            path.lineTo(x, mid + amp * sin(phase + x / wave * 2 * PI.toFloat()))
        }
        drawPath(path, lerp(track, color, tint), style = Stroke(width = thick, cap = StrokeCap.Round))
    }
}
