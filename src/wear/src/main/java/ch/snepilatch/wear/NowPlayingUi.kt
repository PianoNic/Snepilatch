package ch.snepilatch.wear

import android.media.AudioManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import android.view.ViewConfiguration
import androidx.compose.ui.unit.DpSize
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.timeTextCurvedText
import coil.compose.AsyncImage
import kotlinx.coroutines.delay

// The progress ring's refresh, at most this often and only while the screen is on and interactive.
private const val POSITION_REFRESH_MS = 1_000L

// The cover at about 65% in the middle, black from 90% of the radius (0.45 of the diameter) outward.
private const val CENTRE_SHADE = 0.35f
private const val BLACK_FROM = 0.9f
private val VIGNETTE = Brush.radialGradient(
    0f to Color.Black.copy(alpha = CENTRE_SHADE),
    BLACK_FROM to Color.Black,
    1f to Color.Black,
)

// The play and pause glyphs on the white circle, grey, measured on the reference: the triangle
// 0.100 x 0.114 of the screen with its centroid on the circle's centre, so its box centre sits
// 0.014 right of it; pause 0.09 x 0.11, centred by its box.
private val PLAY_GLYPH_COLOR = Color(0xFF5E5E5E)
private const val PLAY_WIDTH = 0.100f
private const val PLAY_HEIGHT = 0.114f
private const val PLAY_CENTROID_SHIFT = 0.014f
private const val PAUSE_WIDTH = 0.09f
private const val PAUSE_HEIGHT = 0.11f

// Where the shapes sit in their 960 unit viewports: the triangle spans x 320..725 and y 233..727
// (its box centre 42.5 units right of the middle), the bars x 240..720 and y 200..760.
private const val PLAY_FILL_X = 405f / 960f
private const val PLAY_FILL_Y = 494f / 960f
private const val PLAY_VIEWPORT_SHIFT = 42.5f / 960f
private const val PAUSE_FILL_X = 480f / 960f
private const val PAUSE_FILL_Y = 560f / 960f
private val SECONDARY_TEXT = Color(0xFFB3B3B3)

// Layout, as fractions of the screen's diameter, measured on the official watch app.
private const val X_PREVIOUS = 0.19f
private const val X_NEXT = 0.82f
private const val X_CENTRE = 0.5f
private const val X_OUTPUT = 0.24f
private const val X_LIKE = 0.76f
private const val Y_TITLE = 0.18f
private const val Y_ARTIST = 0.27f
private const val Y_TRANSPORT = 0.50f
private const val Y_ACTIONS = 0.74f
private const val Y_QUEUE = 0.86f

// Glyph sizes are of the visible shape. An icon's shape fills only part of its viewport (the skip
// icons half of it), so each icon is drawn at visible size / fill to land on the measured size.
private const val SKIP_VISIBLE = 0.14f
private const val SKIP_FILL = 0.5f
private const val SKIP_TOUCH = 0.28f
private const val PLAY_SIZE = 0.28f
private const val ACTION_VISIBLE = 0.12f
private const val HEADPHONES_FILL = 0.79f
private const val WATCH_FILL = 1f
private const val LIKE_FILL = 0.83f
private const val ACTION_TOUCH = 0.18f
private const val QUEUE_VISIBLE = 0.12f
private const val QUEUE_FILL = 0.75f
private const val QUEUE_TOUCH = 0.18f

// Never a tap target smaller than this, whatever the screen.
private val MIN_TOUCH = 48.dp
private const val TEXT_INSET = 0.16f
private val TITLE_HALF_HEIGHT = 10.dp
private val ARTIST_HALF_HEIGHT = 8.dp
private val PROGRESS_STROKE = 2.dp
private const val ARC_START_DEGREES = -90f
private const val FULL_CIRCLE_DEGREES = 360f

// How long the volume level stays up after the crown or bezel stops.
private const val VOLUME_SHOWN_MS = 1_500L
private const val PERCENT = 100

/** Page 1: now playing, or the queue opened from its "≡" button. [active] while it is the page shown. */
@Composable
fun NowPlayingPage(active: Boolean) {
    var queueOpen by remember { mutableStateOf(false) }
    BackHandler(enabled = queueOpen) { queueOpen = false }
    if (queueOpen) QueueScreen() else NowPlaying(active, onQueue = { queueOpen = true })
}

@Composable
private fun NowPlaying(active: Boolean, onQueue: () -> Unit) {
    val context = LocalContext.current
    val np by WatchPlayback.nowPlaying.collectAsStateWithLifecycle()
    val accent by WatchAccent.accent.collectAsStateWithLifecycle()
    var position by remember { mutableLongStateOf(0L) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(np.artUrl) { WatchAccent.update(context, np.artUrl) }
    // Only while resumed: a screen that goes off pauses the activity, and the ticker with it.
    LaunchedEffect(np.isPlaying, np.title) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                position = WatchPlayback.positionMs()
                if (!np.isPlaying) break
                delay(POSITION_REFRESH_MS)
            }
        }
    }
    CrownVolume(active) {
        np.artUrl?.let { url ->
            AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            // A radial vignette, as the official watch app has it: the cover fairly bright in the
            // middle, pure black from near the round edge outward (OLED off there).
            Box(Modifier.fillMaxSize().background(VIGNETTE))
        }
        val progress = if (np.durationMs > 0) (position.toFloat() / np.durationMs).coerceIn(0f, 1f) else 0f
        EdgeProgress(progress, accent)
        TimeText { time -> timeTextCurvedText(time) }
        NowPlayingLayout(np, accent, onQueue)
    }
}

/** Progress as a thin arc in the accent colour along the very edge, with no track behind it. */
@Composable
private fun EdgeProgress(progress: Float, accent: Color) {
    if (progress <= 0f) return
    Canvas(Modifier.fillMaxSize()) {
        val stroke = PROGRESS_STROKE.toPx()
        drawArc(
            color = accent,
            startAngle = ARC_START_DEGREES,
            sweepAngle = FULL_CIRCLE_DEGREES * progress,
            useCenter = false,
            topLeft = Offset(stroke / 2, stroke / 2),
            size = Size(size.width - stroke, size.height - stroke),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}

/**
 * Placed by fractions of the screen's diameter, as measured on the official watch app: title and
 * artist high, previous, play/pause and next across the middle, output and like below, the queue
 * button alone at the bottom.
 */
@Composable
private fun NowPlayingLayout(np: WatchPlayback.NowPlaying, accent: Color, onQueue: () -> Unit) {
    val context = LocalContext.current
    val headphones by WatchOutput.headphones.collectAsStateWithLifecycle()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val d = minOf(maxWidth, maxHeight)
        val area = DpSize(maxWidth, maxHeight)
        TrackTitle(np, accent, d)
        val glyph = d * (SKIP_VISIBLE / SKIP_FILL)
        val previous = stringResource(R.string.previous)
        RoundButton(area, X_PREVIOUS to Y_TRANSPORT, d * SKIP_TOUCH, previous, { WatchPlayback.previous() }) {
            Icon(painterResource(R.drawable.ic_skip_previous_rounded), null, Modifier.size(glyph), tint = Color.White)
        }
        RoundButton(area, X_CENTRE to Y_TRANSPORT, d * PLAY_SIZE, stringResource(if (np.isPlaying) R.string.pause else R.string.play), {
            WatchPlayback.togglePlay()
        }, background = Color.White) {
            if (np.isPlaying) {
                ExactGlyph(R.drawable.ic_pause_rounded, d * (PAUSE_WIDTH / PAUSE_FILL_X), d * (PAUSE_HEIGHT / PAUSE_FILL_Y), 0.dp)
            } else {
                val boxWidth = d * (PLAY_WIDTH / PLAY_FILL_X)
                // The drawable already puts the triangle's box right of its own middle; only the rest moves it.
                val shift = d * PLAY_CENTROID_SHIFT - boxWidth * PLAY_VIEWPORT_SHIFT
                ExactGlyph(R.drawable.ic_play_arrow_rounded, boxWidth, d * (PLAY_HEIGHT / PLAY_FILL_Y), shift)
            }
        }
        RoundButton(area, X_NEXT to Y_TRANSPORT, d * SKIP_TOUCH, stringResource(R.string.next), { WatchPlayback.next() }) {
            Icon(painterResource(R.drawable.ic_skip_next_rounded), null, Modifier.size(glyph), tint = Color.White)
        }
        RoundButton(area, X_OUTPUT to Y_ACTIONS, d * ACTION_TOUCH, headphones ?: stringResource(R.string.output_speaker), {
            WatchOutput.openSwitcher(context)
        }) {
            Icon(
                painterResource(if (headphones != null) R.drawable.ic_headphones else R.drawable.ic_watch),
                null,
                Modifier.size(d * (ACTION_VISIBLE / if (headphones != null) HEADPHONES_FILL else WATCH_FILL)),
                tint = Color.White,
            )
        }
        RoundButton(area, X_LIKE to Y_ACTIONS, d * ACTION_TOUCH, stringResource(R.string.like), { WatchLibrary.toggleLike() }) {
            Icon(
                painterResource(if (np.liked) R.drawable.ic_liked else R.drawable.ic_like),
                null,
                Modifier.size(d * (ACTION_VISIBLE / LIKE_FILL)),
                tint = if (np.liked) accent else Color.White,
            )
        }
        RoundButton(area, X_CENTRE to Y_QUEUE, d * QUEUE_TOUCH, stringResource(R.string.queue), onQueue) {
            Icon(painterResource(R.drawable.ic_queue), null, Modifier.size(d * (QUEUE_VISIBLE / QUEUE_FILL)), tint = Color.White)
        }
    }
}

/** A glyph stretched to exactly [width] x [height], moved right by [shift], in the play button's grey. */
@Composable
private fun ExactGlyph(icon: Int, width: Dp, height: Dp, shift: Dp) {
    Image(
        painterResource(icon),
        contentDescription = null,
        modifier = Modifier.offset(x = shift).size(width, height),
        contentScale = ContentScale.FillBounds,
        colorFilter = ColorFilter.tint(PLAY_GLYPH_COLOR),
    )
}

/** A round tap target of [size] centred at [spot], (x, y) as fractions of the screen [area]. */
@Composable
private fun RoundButton(
    area: DpSize,
    spot: Pair<Float, Float>,
    size: Dp,
    label: String,
    onClick: () -> Unit,
    background: Color = Color.Transparent,
    content: @Composable () -> Unit,
) {
    val box = size.coerceAtLeast(MIN_TOUCH)
    Box(
        Modifier
            .offset(x = area.width * spot.first - box / 2, y = area.height * spot.second - box / 2)
            .size(box)
            .clip(CircleShape)
            .background(background)
            .clickable(onClickLabel = label, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { content() }
}

/**
 * The crown sets the media volume while this page is shown; the level shows only while it turns.
 * Nothing runs between turns.
 */
@Composable
private fun CrownVolume(active: Boolean, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val audio = remember { context.getSystemService(AudioManager::class.java) }
    val focus = remember { FocusRequester() }
    var travel by remember { mutableFloatStateOf(0f) }
    // One bezel detent, or one unit of crown scroll, as the system scales it: one volume step.
    val perStep = remember { ViewConfiguration.get(context).scaledVerticalScrollFactor.coerceAtLeast(1f) }
    var level by remember { mutableIntStateOf(-1) }
    var turnedAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(active) { if (active) focus.requestFocus() }
    LaunchedEffect(turnedAt) {
        if (turnedAt == 0L) return@LaunchedEffect
        delay(VOLUME_SHOWN_MS)
        level = -1
    }
    val rotary = Modifier
        .onRotaryScrollEvent { event ->
            val step = volumeStep(travel, event.verticalScrollPixels, perStep)
            travel = step.travel
            if (step.direction != 0) {
                // ADJUST_RAISE and LOWER move one step of the stream's range and stop at its ends.
                val adjust = if (step.direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, adjust, 0)
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                level = audio.getStreamVolume(AudioManager.STREAM_MUSIC) * PERCENT / max
                turnedAt = System.nanoTime()
            }
            true
        }
        .focusRequester(focus)
        .focusable()
    Box(Modifier.fillMaxSize().then(rotary), contentAlignment = Alignment.Center) {
        content()
        if (level >= 0) {
            Box(Modifier.fillMaxSize().padding(top = 26.dp), contentAlignment = Alignment.TopCenter) {
                Text(stringResource(R.string.volume_level, level), color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun TrackTitle(np: WatchPlayback.NowPlaying, accent: Color, d: Dp) {
    val side = Modifier.fillMaxWidth().padding(horizontal = d * TEXT_INSET)
    Text(
        np.title ?: stringResource(R.string.nothing_playing),
        modifier = side.offset(y = d * Y_TITLE - TITLE_HALF_HEIGHT),
        color = Color.White,
        fontWeight = FontWeight.Bold,
        style = MaterialTheme.typography.titleMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
    )
    val from = when {
        np.otherDeviceActive -> stringResource(R.string.playing_on_other)
        np.provider != null -> stringResource(R.string.playing_from, np.provider)
        else -> null
    }
    Column(side.offset(y = d * Y_ARTIST - ARTIST_HALF_HEIGHT), horizontalAlignment = Alignment.CenterHorizontally) {
        np.artist?.let {
            Text(it, color = accent, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        from?.let {
            Text(it, color = SECONDARY_TEXT, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun QueueScreen() {
    val np by WatchPlayback.nowPlaying.collectAsStateWithLifecycle()
    val accent by WatchAccent.accent.collectAsStateWithLifecycle()
    var timerOpen by remember { mutableStateOf(false) }
    BackHandler(enabled = timerOpen) { timerOpen = false }
    if (timerOpen) return SleepTimerScreen(onChosen = { timerOpen = false })
    val list = rememberScalingLazyListState()
    Box(Modifier.fillMaxSize()) {
        ScalingLazyColumn(state = list, modifier = Modifier.fillMaxSize()) {
            item {
                Text(stringResource(R.string.queue), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            WatchLibrary.contextName(np.contextUri)?.let { name ->
                item {
                    Text(
                        stringResource(R.string.playing_from, name),
                        color = SECONDARY_TEXT,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            item { QueueModes(np, accent, onTimer = { timerOpen = true }) }
            items(np.upNext) { track ->
                ListRow(track.imageUrl, track.title, track.artist, Color.White, onClick = null, cover = 36.dp)
            }
        }
        AutoHideScrollIndicator(list, Modifier.align(Alignment.CenterEnd))
    }
}

@Composable
private fun QueueModes(np: WatchPlayback.NowPlaying, accent: Color, onTimer: () -> Unit) {
    val timer by SleepTimer.choice.collectAsStateWithLifecycle()
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IconButton(onClick = { WatchLibrary.toggleShuffle() }) {
            Icon(painterResource(R.drawable.ic_shuffle), stringResource(R.string.shuffle), tint = if (np.shuffle) accent else Color.White)
        }
        IconButton(onClick = { WatchLibrary.cycleRepeat() }) {
            Icon(
                painterResource(if (np.repeat == "track") R.drawable.ic_repeat_one else R.drawable.ic_repeat),
                stringResource(R.string.repeat),
                tint = if (np.repeat != "off") accent else Color.White,
            )
        }
        val curve by WatchEq.curve.collectAsStateWithLifecycle()
        val eqOn by WatchEq.enabled.collectAsStateWithLifecycle()
        IconButton(onClick = { WatchEq.setEnabled(!eqOn) }, enabled = curve != null) {
            Icon(
                painterResource(R.drawable.ic_equalizer),
                stringResource(R.string.equalizer),
                tint = if (eqOn && curve != null) accent else Color.White,
            )
        }
        IconButton(onClick = onTimer) {
            Icon(
                painterResource(R.drawable.ic_timer),
                stringResource(R.string.sleep_timer),
                tint = if (timer != SleepTimer.Choice.OFF) accent else Color.White,
            )
        }
    }
}

@Composable
private fun SleepTimerScreen(onChosen: () -> Unit) {
    val labels = mapOf(
        SleepTimer.Choice.OFF to stringResource(R.string.sleep_off),
        SleepTimer.Choice.MIN_15 to stringResource(R.string.sleep_minutes, 15),
        SleepTimer.Choice.MIN_30 to stringResource(R.string.sleep_minutes, 30),
        SleepTimer.Choice.MIN_60 to stringResource(R.string.sleep_minutes, 60),
        SleepTimer.Choice.END_OF_TRACK to stringResource(R.string.sleep_end_of_track),
    )
    val list = rememberScalingLazyListState()
    ScalingLazyColumn(state = list, modifier = Modifier.fillMaxSize()) {
        item { Text(stringResource(R.string.sleep_timer), fontWeight = FontWeight.Bold) }
        items(labels.entries.toList()) { (choice, label) ->
            Button(
                onClick = {
                    SleepTimer.set(choice)
                    onChosen()
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(label) }
        }
    }
}
