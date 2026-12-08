package ch.snepilatch.wear

import android.media.AudioManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.timeTextCurvedText
import coil.compose.AsyncImage
import kotlinx.coroutines.delay

// The progress ring's refresh, at most this often and only while the screen is on and interactive.
private const val POSITION_REFRESH_MS = 1_000L

// The cover behind the controls stays this dark, so the screen is nearly all black (OLED).
private const val COVER_SCRIM = 0.85f
private val SECONDARY_TEXT = Color(0xFFB3B3B3)

// Crown travel for one volume step, and how long the level stays up after the crown stops.
private const val PIXELS_PER_VOLUME_STEP = 40f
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
    val np by WatchPlayback.nowPlaying.collectAsState()
    val accent by WatchAccent.accent.collectAsState()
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
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = COVER_SCRIM)))
        }
        val progress = if (np.durationMs > 0) (position.toFloat() / np.durationMs).coerceIn(0f, 1f) else 0f
        CircularProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxSize().padding(2.dp))
        TimeText { time -> timeTextCurvedText(time) }
        Column(
            Modifier.fillMaxSize().padding(horizontal = 26.dp, vertical = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            TrackTitle(np, accent)
            Spacer(Modifier.height(6.dp))
            Transport(np.isPlaying)
            Spacer(Modifier.height(4.dp))
            BottomRow(np, accent, onQueue)
        }
    }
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
            travel += event.verticalScrollPixels
            val steps = (travel / PIXELS_PER_VOLUME_STEP).toInt()
            if (steps != 0) {
                travel -= steps * PIXELS_PER_VOLUME_STEP
                val direction = if (steps > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                repeat(kotlin.math.abs(steps)) { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0) }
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
private fun TrackTitle(np: WatchPlayback.NowPlaying, accent: Color) {
    Text(
        np.title ?: stringResource(R.string.nothing_playing),
        color = Color.White,
        fontWeight = FontWeight.Bold,
        style = MaterialTheme.typography.titleMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
    )
    np.artist?.let {
        Text(it, color = accent, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val from = when {
        np.otherDeviceActive -> stringResource(R.string.playing_on_other)
        np.provider != null -> stringResource(R.string.playing_from, np.provider)
        else -> null
    }
    from?.let {
        Text(it, color = SECONDARY_TEXT, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Transport(isPlaying: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        IconButton(onClick = { WatchPlayback.previous() }, modifier = Modifier.size(52.dp)) {
            Icon(painterResource(R.drawable.ic_skip_previous_rounded), stringResource(R.string.previous), Modifier.size(36.dp), tint = Color.White)
        }
        FilledIconButton(
            onClick = { WatchPlayback.togglePlay() },
            modifier = Modifier.size(64.dp),
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.White, contentColor = Color.Black),
        ) {
            Icon(
                painterResource(if (isPlaying) R.drawable.ic_pause_rounded else R.drawable.ic_play_arrow_rounded),
                stringResource(if (isPlaying) R.string.pause else R.string.play),
                Modifier.size(36.dp),
            )
        }
        IconButton(onClick = { WatchPlayback.next() }, modifier = Modifier.size(52.dp)) {
            Icon(painterResource(R.drawable.ic_skip_next_rounded), stringResource(R.string.next), Modifier.size(36.dp), tint = Color.White)
        }
    }
}

/** Where it plays (left), the queue (centre), the like toggle (right). */
@Composable
private fun BottomRow(np: WatchPlayback.NowPlaying, accent: Color, onQueue: () -> Unit) {
    val context = LocalContext.current
    val headphones by WatchOutput.headphones.collectAsState()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { WatchOutput.openSwitcher(context) }) {
            Icon(
                painterResource(if (headphones != null) R.drawable.ic_headphones else R.drawable.ic_watch),
                headphones ?: stringResource(R.string.output_speaker),
                tint = Color.White,
            )
        }
        IconButton(onClick = onQueue, modifier = Modifier.size(36.dp)) {
            Icon(painterResource(R.drawable.ic_queue), stringResource(R.string.queue), Modifier.size(20.dp), tint = Color.White)
        }
        IconButton(onClick = { WatchLibrary.toggleLike() }) {
            Icon(
                painterResource(if (np.liked) R.drawable.ic_liked else R.drawable.ic_like),
                stringResource(R.string.like),
                tint = if (np.liked) accent else Color.White,
            )
        }
    }
}

@Composable
private fun QueueScreen() {
    val np by WatchPlayback.nowPlaying.collectAsState()
    val accent by WatchAccent.accent.collectAsState()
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
        ScrollIndicator(list, Modifier.align(Alignment.CenterEnd))
    }
}

@Composable
private fun QueueModes(np: WatchPlayback.NowPlaying, accent: Color, onTimer: () -> Unit) {
    val timer by SleepTimer.choice.collectAsState()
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
