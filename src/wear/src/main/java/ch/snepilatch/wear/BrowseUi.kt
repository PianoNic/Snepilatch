package ch.snepilatch.wear

import android.app.RemoteInput
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import android.text.format.Formatter
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.Text
import androidx.wear.input.RemoteInputIntentHelper
import ch.snepilatch.app.logic.shared.LokiLogger
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException

private const val TAG = "WearBrowse"
private const val SEARCH_KEY = "query"
private val PILL = Color(0xFF2A2A2A)
private val COVER_PLACEHOLDER = Color(0xFF1E1E1E)
private val SECONDARY_TEXT = Color(0xFFB3B3B3)

private sealed interface Screen {
    data object Library : Screen

    data class Search(val query: String) : Screen

    data class Tracks(val list: WatchLibrary.Row) : Screen

    data object Downloads : Screen

    data class Downloaded(val uri: String) : Screen
}

/** Page 2: Home, and the library, search and track lists opened from it. [onPlayed] goes to page 1. */
@Composable
fun BrowsePage(onPlayed: () -> Unit) {
    val stack = remember { mutableStateListOf<Screen>() }
    BackHandler(enabled = stack.isNotEmpty()) { stack.removeAt(stack.lastIndex) }
    val label = stringResource(R.string.search)
    val search = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val query = result.data?.let { RemoteInput.getResultsFromIntent(it)?.getCharSequence(SEARCH_KEY)?.toString() }
        if (!query.isNullOrBlank()) stack.add(Screen.Search(query))
    }
    val open: (WatchLibrary.Row) -> Unit = { row ->
        if (row.kind == WatchLibrary.Kind.TRACK) {
            WatchLibrary.play(row, contextUri = null)
            onPlayed()
        } else {
            stack.add(Screen.Tracks(row))
        }
    }
    when (val top = stack.lastOrNull()) {
        null -> RowsScreen("home", { WatchLibrary.library() }, open) {
            item {
                HomeHeader(
                    onSearch = { search.launch(searchIntent(label)) },
                    onLibrary = { stack.add(Screen.Library) },
                    onDownloads = { stack.add(Screen.Downloads) },
                )
            }
        }
        Screen.Downloads -> DownloadsScreen(onOpen = { stack.add(Screen.Downloaded(it)) })
        is Screen.Downloaded -> DownloadedScreen(top.uri, onPlayed, onRemoved = { stack.removeAt(stack.lastIndex) })
        Screen.Library -> RowsScreen("library", { WatchLibrary.library() }, open) {
            item { Header(stringResource(R.string.library)) }
        }
        is Screen.Search -> RowsScreen("search:${top.query}", { WatchLibrary.search(top.query) }, open) {
            item { Header(top.query) }
        }
        is Screen.Tracks -> TracksScreen(top.list, onPlayed)
    }
}

private fun searchIntent(label: String): Intent = RemoteInputIntentHelper.createActionRemoteInputIntent().also {
    RemoteInputIntentHelper.putRemoteInputsExtra(it, listOf(RemoteInput.Builder(SEARCH_KEY).setLabel(label).build()))
}

@Composable
private fun HomeHeader(onSearch: () -> Unit, onLibrary: () -> Unit, onDownloads: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(painterResource(R.drawable.ic_home), stringResource(R.string.home), tint = Color.White)
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill(R.drawable.ic_search, stringResource(R.string.search), onSearch, Modifier.weight(1f))
            Pill(R.drawable.ic_library, stringResource(R.string.library), onLibrary, Modifier.weight(1f))
        }
        Pill(R.drawable.ic_download, stringResource(R.string.downloads), onDownloads, Modifier.fillMaxWidth().padding(top = 4.dp))
        EqualizerSwitch(Modifier.fillMaxWidth().padding(top = 4.dp))
    }
}

@Composable
private fun Pill(icon: Int, label: String, onClick: () -> Unit, modifier: Modifier, tint: Color = Color.White) {
    Button(onClick = onClick, modifier = modifier, colors = ButtonDefaults.buttonColors(containerColor = PILL, contentColor = Color.White)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Icon(painterResource(icon), label, tint = tint) }
    }
}

/** The headphone EQ on or off, with what it costs; disabled with a note while no curve is stored. */
@Composable
private fun EqualizerSwitch(modifier: Modifier) {
    val curve by WatchEq.curve.collectAsStateWithLifecycle()
    val on by WatchEq.enabled.collectAsStateWithLifecycle()
    Button(
        onClick = { WatchEq.setEnabled(!on) },
        modifier = modifier,
        enabled = curve != null,
        colors = ButtonDefaults.buttonColors(containerColor = PILL, contentColor = Color.White),
        secondaryLabel = {
            Text(stringResource(if (curve == null) R.string.equalizer_none else R.string.equalizer_note), color = SECONDARY_TEXT)
        },
    ) {
        Text(stringResource(if (on && curve != null) R.string.equalizer_on else R.string.equalizer_off))
    }
}

/** What is kept on the watch, the storage it takes, and whether mobile data may be used. */
@Composable
private fun DownloadsScreen(onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val kept by WatchDownloads.collections.collectAsStateWithLifecycle()
    val count by WatchDownloads.savedCount.collectAsStateWithLifecycle()
    var anyNetwork by remember { mutableStateOf(WatchDownloads.anyNetwork) }
    val (used, free) = remember(count) { WatchDownloads.usage() }
    RowsColumn {
        item { Header(stringResource(R.string.downloads)) }
        item {
            Text(
                stringResource(R.string.storage, Formatter.formatShortFileSize(context, used), Formatter.formatShortFileSize(context, free)),
                color = SECONDARY_TEXT,
                style = MaterialTheme.typography.labelSmall,
            )
        }
        item {
            Button(
                onClick = {
                    anyNetwork = !anyNetwork
                    WatchDownloads.anyNetwork = anyNetwork
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = PILL, contentColor = Color.White),
            ) { Text(stringResource(if (anyNetwork) R.string.any_network else R.string.wifi_only)) }
        }
        if (kept.isEmpty()) item { Text(stringResource(R.string.no_downloads), color = SECONDARY_TEXT) }
        items(kept) { list ->
            val subtitle = stringResource(R.string.downloaded_of, WatchDownloads.downloadedOf(list), list.tracks.size)
            ListRow(list.imageUrl, list.name, subtitle, Color.White, onClick = { onOpen(list.uri) })
        }
    }
}

/**
 * A kept list's tracks. Online they play through Connect, which picks the downloaded copies; offline
 * the downloads player plays what is on the watch.
 */
@Composable
private fun DownloadedScreen(uri: String, onPlayed: () -> Unit, onRemoved: () -> Unit) {
    val kept by WatchDownloads.collections.collectAsStateWithLifecycle()
    val status by WatchPlayback.status.collectAsStateWithLifecycle()
    val list = kept.firstOrNull { it.uri == uri } ?: return
    val onWatch = list.tracks.filter { WatchDownloads.local(it.uri) != null }
    val play = { index: Int ->
        val track = onWatch.getOrNull(index)
        if (status == WatchPlayback.Status.READY && track != null) {
            val row = WatchLibrary.Row(track.uri, track.title, track.artists, track.imageUrl, WatchLibrary.Kind.TRACK, durationMs = track.durationMs)
            WatchLibrary.play(row, contextUri = uri)
        } else {
            WatchOutput.whenSuitable { WatchOffline.play(onWatch, index) }
        }
        onPlayed()
    }
    RowsColumn {
        item {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Header(list.name)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill(R.drawable.ic_play_arrow_rounded, stringResource(R.string.play), { play(0) }, Modifier)
                    Pill(
                        R.drawable.ic_delete,
                        stringResource(R.string.remove_download),
                        {
                            WatchDownloads.remove(uri)
                            onRemoved()
                        },
                        Modifier,
                    )
                }
            }
        }
        items(onWatch.size) { i ->
            val track = onWatch[i]
            ListRow(track.imageUrl, track.title, track.artists, Color.White, onClick = { play(i) })
        }
    }
}

@Composable
private fun Header(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** A list of rows that [load] fetches once per [key], under a [header]. */
@Composable
private fun RowsScreen(
    key: String,
    load: suspend () -> List<WatchLibrary.Row>,
    onRow: (WatchLibrary.Row) -> Unit,
    header: ScalingLazyListScope.() -> Unit,
) {
    val accent by WatchAccent.accent.collectAsStateWithLifecycle()
    val rows by produceState<List<WatchLibrary.Row>?>(null, key) { value = loadOrNull(key, load).orEmpty() }
    RowsColumn {
        header()
        val loaded = rows
        if (loaded == null) {
            item { Text(stringResource(R.string.loading), color = SECONDARY_TEXT) }
        } else {
            items(loaded) { row ->
                val color = if (row.kind == WatchLibrary.Kind.LIKED) accent else Color.White
                ListRow(row.imageUrl, row.title, row.subtitle, color, onClick = { onRow(row) })
            }
        }
    }
}

@Composable
private fun TracksScreen(list: WatchLibrary.Row, onPlayed: () -> Unit) {
    val tracks by produceState<WatchLibrary.TrackList?>(null, list.uri) {
        value = loadOrNull(list.uri) { WatchLibrary.tracks(list) } ?: WatchLibrary.TrackList(list.uri, list.title, emptyList())
    }
    val playAll = { shuffle: Boolean ->
        WatchLibrary.playAll(list.uri, shuffle)
        onPlayed()
    }
    val scope = rememberCoroutineScope()
    val kept by WatchDownloads.collections.collectAsStateWithLifecycle()
    val accent by WatchAccent.accent.collectAsStateWithLifecycle()
    val isKept = kept.any { it.uri == list.uri }
    RowsColumn {
        item {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Header(list.title)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill(R.drawable.ic_shuffle, stringResource(R.string.shuffle), { playAll(true) }, Modifier)
                    Pill(R.drawable.ic_play_arrow_rounded, stringResource(R.string.play), { playAll(false) }, Modifier)
                    Pill(
                        if (isKept) R.drawable.ic_downloaded else R.drawable.ic_download,
                        stringResource(if (isKept) R.string.remove_download else R.string.download),
                        { scope.launch { loadOrNull("download ${list.uri}") { WatchLibrary.toggleDownload(list) } } },
                        Modifier,
                        tint = if (isKept) accent else Color.White,
                    )
                }
            }
        }
        val loaded = tracks
        if (loaded == null) {
            item { Text(stringResource(R.string.loading), color = SECONDARY_TEXT) }
        } else {
            items(loaded.tracks) { track ->
                ListRow(track.imageUrl, track.title, track.subtitle, Color.White, onClick = {
                    WatchLibrary.play(track, contextUri = list.uri)
                    onPlayed()
                })
            }
        }
    }
}

private suspend fun <T> loadOrNull(what: String, load: suspend () -> T): T? = try {
    load()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    LokiLogger.w(TAG, "Loading $what failed: ${e.message}")
    null
}

/** The scrolling list every browse screen uses: items follow the round edge, with its scroll indicator. */
@Composable
private fun RowsColumn(content: ScalingLazyListScope.() -> Unit) {
    val state = rememberScalingLazyListState()
    Box(Modifier.fillMaxSize()) {
        ScalingLazyColumn(state = state, modifier = Modifier.fillMaxSize(), content = content)
        AutoHideScrollIndicator(state, Modifier.align(Alignment.CenterEnd))
    }
}

/** The curved scroll indicator, shown only while the list scrolls; it fades once it stops. */
@Composable
internal fun AutoHideScrollIndicator(state: ScalingLazyListState, modifier: Modifier) {
    AnimatedVisibility(visible = state.isScrollInProgress, modifier = modifier, enter = fadeIn(), exit = fadeOut()) {
        ScrollIndicator(state)
    }
}

/** A square cover with its title and subtitle; the queue uses it too. */
@Composable
internal fun ListRow(
    imageUrl: String?,
    title: String,
    subtitle: String?,
    titleColor: Color,
    onClick: (() -> Unit)?,
    cover: Dp = 48.dp,
) {
    val tappable = onClick?.let { Modifier.clickable(onClick = it) } ?: Modifier
    Row(Modifier.fillMaxWidth().then(tappable).padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        AsyncImage(
            model = imageUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(cover).clip(RoundedCornerShape(6.dp)).background(COVER_PLACEHOLDER),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = titleColor, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Start)
            subtitle?.let {
                Text(it, color = SECONDARY_TEXT, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
