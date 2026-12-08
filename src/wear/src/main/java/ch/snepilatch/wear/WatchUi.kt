package ch.snepilatch.wear

import android.content.Context
import android.media.AudioManager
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// The progress ring's refresh, at most this often and only while the screen is on and interactive.
private const val POSITION_REFRESH_MS = 1_000L
private const val COVER_DP = 36
private val AMBIENT_TEXT = Color(0xFF9E9E9E)

/** Pure black everywhere (OLED); [ambient] shows only the title and artist, and nothing moves. */
@Composable
fun WatchApp(ambient: Boolean) {
    MaterialTheme {
        val status by WatchPlayback.status.collectAsState()
        val prompt by WatchOutput.prompt.collectAsState()
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            when {
                ambient -> AmbientNowPlaying(status == WatchPlayback.Status.READY)
                prompt -> OutputPrompt()
                status == WatchPlayback.Status.SIGNED_OUT -> SignIn()
                status == WatchPlayback.Status.CONNECTING -> Connecting()
                status == WatchPlayback.Status.FAILED -> Failed()
                else -> NowPlaying()
            }
        }
    }
}

@Composable
private fun SignIn() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by PhoneLogin.state.collectAsState()
    val hint = when (val s = state) {
        is PhoneLogin.State.Asked -> stringResource(R.string.sign_in_sent, s.phones)
        PhoneLogin.State.NoPhone -> stringResource(R.string.sign_in_no_phone)
        PhoneLogin.State.PhoneSignedOut -> stringResource(R.string.sign_in_phone_signed_out)
        PhoneLogin.State.Idle -> stringResource(R.string.sign_in_prompt)
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(hint, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(10.dp))
        Button(onClick = { scope.launch { PhoneLogin.request(context) } }) {
            Text(stringResource(R.string.sign_in_button))
        }
    }
}

@Composable
private fun AmbientNowPlaying(ready: Boolean) {
    if (!ready) return
    val np by WatchPlayback.nowPlaying.collectAsState()
    val title = np.title ?: return
    Column(Modifier.padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, color = AMBIENT_TEXT, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        np.artist?.let { Text(it, color = AMBIENT_TEXT, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

// Text only: an indeterminate spinner would animate the whole time it waits.
@Composable
private fun Connecting() {
    Text(stringResource(R.string.connecting))
}

@Composable
private fun Failed() {
    val context = LocalContext.current
    val failure by WatchPlayback.failure.collectAsState()
    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(failure.orEmpty(), textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(8.dp))
        Button(onClick = { WatchPlayback.retry(context) }) { Text(stringResource(R.string.retry)) }
    }
}

@Composable
private fun OutputPrompt() {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.output_prompt), textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Button(onClick = { WatchOutput.openSwitcher(context) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.output_choose))
        }
        Spacer(Modifier.height(4.dp))
        Button(onClick = { WatchOutput.useSpeaker() }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.output_use_speaker))
        }
    }
}

/**
 * Hand-built in the standard Wear media layout (previous, play/pause, next above volume and
 * output), with the progress around the screen's edge and the cover dimmed behind.
 */
@Composable
private fun NowPlaying() {
    val context = LocalContext.current
    val np by WatchPlayback.nowPlaying.collectAsState()
    val headphones by WatchOutput.headphones.collectAsState()
    var position by remember { mutableLongStateOf(0L) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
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
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val progress = if (np.durationMs > 0) (position.toFloat() / np.durationMs).coerceIn(0f, 1f) else 0f
        CircularProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxSize().padding(2.dp))
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            np.artUrl?.let { url ->
                AsyncImage(
                    model = url,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(COVER_DP.dp).clip(CircleShape),
                )
            }
            Text(
                np.title ?: stringResource(R.string.nothing_playing),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            np.artist?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            np.provider?.let {
                Text(
                    stringResource(R.string.playing_from, it),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (np.otherDeviceActive) {
                Text(stringResource(R.string.playing_on_other), style = MaterialTheme.typography.labelSmall)
            }
            Spacer(Modifier.height(6.dp))
            Transport(np.isPlaying)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { showVolume(context) }) {
                    Icon(painterResource(R.drawable.ic_volume), stringResource(R.string.volume))
                }
                IconButton(onClick = { WatchOutput.openSwitcher(context) }) {
                    Icon(painterResource(R.drawable.ic_headphones), stringResource(R.string.output))
                }
            }
            Text(
                headphones ?: stringResource(R.string.output_speaker),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Transport(isPlaying: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        IconButton(onClick = { WatchPlayback.previous() }, modifier = Modifier.size(48.dp)) {
            Icon(painterResource(R.drawable.ic_skip_previous_rounded), stringResource(R.string.previous))
        }
        FilledIconButton(onClick = { WatchPlayback.togglePlay() }, modifier = Modifier.size(56.dp)) {
            Icon(
                painterResource(if (isPlaying) R.drawable.ic_pause_rounded else R.drawable.ic_play_arrow_rounded),
                stringResource(if (isPlaying) R.string.pause else R.string.play),
            )
        }
        IconButton(onClick = { WatchPlayback.next() }, modifier = Modifier.size(48.dp)) {
            Icon(painterResource(R.drawable.ic_skip_next_rounded), stringResource(R.string.next))
        }
    }
}

/** The system volume panel; crown volume is for later. */
private fun showVolume(context: Context) {
    context.getSystemService(AudioManager::class.java)
        .adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
}
