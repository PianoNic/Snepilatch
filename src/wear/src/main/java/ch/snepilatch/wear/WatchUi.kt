package ch.snepilatch.wear

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.pager.VerticalPager
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.VerticalPageIndicator
import kotlinx.coroutines.launch

private val AMBIENT_TEXT = Color(0xFF9E9E9E)
private const val PAGES = 2
private const val NOW_PLAYING_PAGE = 0

/**
 * The watch app: now playing above Home on a vertical pager, as the official watch app lays it out.
 * Black everywhere for OLED; [ambient] shows only the title and artist, and nothing moves.
 */
@Composable
fun WatchApp(ambient: Boolean) {
    MaterialTheme {
        val status by WatchPlayback.status.collectAsStateWithLifecycle()
        val prompt by WatchOutput.prompt.collectAsStateWithLifecycle()
        val downloads by WatchDownloads.savedCount.collectAsStateWithLifecycle()
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            when {
                ambient -> AmbientNowPlaying(status == WatchPlayback.Status.READY || WatchOffline.active)
                prompt -> OutputPrompt()
                // Offline, the downloads still play: the pages open on them without Connect.
                status != WatchPlayback.Status.SIGNED_OUT && status != WatchPlayback.Status.READY && downloads > 0 -> Pages()
                status == WatchPlayback.Status.SIGNED_OUT -> SignIn()
                status == WatchPlayback.Status.CONNECTING -> Text(stringResource(R.string.connecting))
                status == WatchPlayback.Status.FAILED -> Failed()
                else -> Pages()
            }
        }
    }
}

@Composable
private fun Pages() {
    val pager = rememberPagerState(pageCount = { PAGES })
    val scope = rememberCoroutineScope()
    Box(Modifier.fillMaxSize()) {
        // The crown is the volume on now playing and scrolls Home's lists, never the pages. The pager
        // and every page fill the whole screen, so a page centres on the screen's true centre.
        VerticalPager(state = pager, modifier = Modifier.fillMaxSize(), rotaryScrollableBehavior = null) { page ->
            Box(Modifier.fillMaxSize()) {
                if (page == NOW_PLAYING_PAGE) {
                    NowPlayingPage(active = pager.currentPage == NOW_PLAYING_PAGE)
                } else {
                    BrowsePage(onPlayed = { scope.launch { pager.animateScrollToPage(NOW_PLAYING_PAGE) } })
                }
            }
        }
        // An overlay on top of the pages: it takes no width from them.
        VerticalPageIndicator(pager, Modifier.align(Alignment.CenterEnd))
    }
}

@Composable
private fun AmbientNowPlaying(ready: Boolean) {
    if (!ready) return
    val np by WatchPlayback.nowPlaying.collectAsStateWithLifecycle()
    val title = np.title ?: return
    Column(Modifier.padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, color = AMBIENT_TEXT, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        np.artist?.let { Text(it, color = AMBIENT_TEXT, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

@Composable
private fun SignIn() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by PhoneLogin.state.collectAsStateWithLifecycle()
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
private fun Failed() {
    val context = LocalContext.current
    val failure by WatchPlayback.failure.collectAsStateWithLifecycle()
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
