package ch.snepilatch.app.ui.screens

import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ch.snepilatch.app.R
import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.ui.shared.SheetNavBarFix
import ch.snepilatch.app.ui.shared.SpfyImage
import ch.snepilatch.app.ui.shared.DownloadStatus
import ch.snepilatch.app.ui.shared.SwipeAction
import ch.snepilatch.app.ui.shared.SwipeableActionRow
import ch.snepilatch.app.ui.theme.*
import ch.snepilatch.app.logic.relay.RelayJam
import ch.snepilatch.app.logic.shared.formatTime
import ch.snepilatch.app.logic.shared.LokiLogger
import ch.snepilatch.app.logic.shared.ThemeController
import ch.snepilatch.app.viewmodel.clearQueue
import ch.snepilatch.app.viewmodel.PlaybackViewModel
import kotlin.math.roundToInt
import ch.snepilatch.app.ui.shared.SheetDragHandle
import ch.snepilatch.app.ui.shared.JamHeader
import ch.snepilatch.app.ui.shared.JamInviteSheet
import ch.snepilatch.app.viewmodel.JamViewModel
import androidx.lifecycle.viewmodel.compose.viewModel

/** The queue as a bottom drawer over whatever is showing; the full player stays open underneath. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(vm: PlaybackViewModel) {
    val queue by vm.queue.collectAsState()
    val queuedCount by vm.queuedCount.collectAsState()
    val offline by vm.isOffline.collectAsState()
    val currentTrack by vm.currentTrack.collectAsState()
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )

    ModalBottomSheet(
        onDismissRequest = { vm.closeQueue() },
        sheetState = sheetState,
        containerColor = SnepilatchElevated,
        dragHandle = { SheetDragHandle() }
    ) {
        SheetNavBarFix()
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.85f)) {
            // In a jam the queue is the jam's queue, so the jam sits on top of it like in the official app.
            val jamVm: JamViewModel = viewModel()
            val jam by jamVm.jam.collectAsState()
            val jamBusy by jamVm.joining.collectAsState()
            val inviteLinks by jamVm.inviteLinks.collectAsState()
            var showInvite by remember { mutableStateOf(false) }
            jam?.let {
                JamHeader(
                    it,
                    busy = jamBusy,
                    onInvite = {
                        showInvite = true
                        jamVm.loadInviteLinks()
                    },
                    onLeave = { jamVm.leave() },
                    onEnd = { jamVm.end() },
                )
            }
            if (showInvite) inviteLinks?.let { JamInviteSheet(it.share, it.qr, onDismiss = { showInvite = false }) }
            Text(
                stringResource(R.string.queue),
                color = SnepilatchWhite,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )

            if (queue.isEmpty() && currentTrack == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.queue_empty), color = SnepilatchLightGray, fontSize = 16.sp)
                }
                return@Column
            }
            QueueList(vm, currentTrack, queue, queuedCount, !offline, Modifier.weight(1f))
        }
    }
}

/**
 * A stable, unique key per queue row.
 *
 * Stable because an index in the key renames every row below a removed one, which rebuilds the list
 * and lets a swipe offset land on a different track. Unique because a repeated key throws inside a
 * LazyColumn, and qid is not guaranteed unique: an autoplay queue can hold two entries with the same
 * uid and iteration. The first occurrence keeps the plain key, later ones carry their count.
 */
internal fun queueRowKeys(queue: List<ch.snepilatch.app.data.TrackInfo>): List<String> {
    val seen = mutableMapOf<String, Int>()
    return queue.map { track ->
        val base = track.qid ?: track.uri
        val nth = seen.merge(base, 1, Int::plus) ?: 1
        if (nth == 1) base else "$base#$nth"
    }
}

internal fun nextInQueueTime(queue: List<TrackInfo>, queuedCount: Int): Long =
    queue.take(queuedCount).sumOf { it.durationMs }

/** The queue rows as drawn once, and how many of them were queued. */
internal class QueueSnapshot(val rows: List<Pair<String, TrackInfo>>, val queuedCount: Int)

/**
 * Whether [queue] is [drawn] without its head while the now playing track is not that head yet: the
 * queue moved on before the track change landed. Holding the head until then lets it fly up into now
 * playing instead of fading out of the queue and a new now playing row fading in. A head removed here
 * ([removedKey]) is gone for good and is not held.
 */
internal fun headPoppedAhead(drawn: QueueSnapshot, queue: List<Pair<String, TrackInfo>>, nowUri: String?, removedKey: String?): Boolean {
    val head = drawn.rows.firstOrNull() ?: return false
    return head.first != removedKey && head.second.uri != nowUri &&
        drawn.rows.drop(1).map { it.first } == queue.map { it.first }
}

/** The row that became [nowUri]: the one tapped (key and uri), else the head the list drew last. */
internal fun movedUpKey(tapped: Pair<String, String>?, head: Pair<String, TrackInfo>?, nowUri: String?): String? =
    tapped?.takeIf { it.second == nowUri }?.first ?: head?.takeIf { it.second.uri == nowUri }?.first

/** What the queue list draws: the now playing row's key, the rows below it, and how many of those you queued. */
internal class QueueRows(val nowKey: String?, val rows: List<Pair<String, TrackInfo>>, val queuedCount: Int, val hidden: Int)

/**
 * The now playing row takes the key of the queue row its track came from ([carried]), so the list
 * moves that row up into the slot while the old one fades out, rather than swapping one for another.
 * A track the queue never showed gets a key of its own.
 *
 * The track change can land before the queue drops the row. Then that row, and any skipped above
 * it, are left out ([hidden] rows) so the key is not drawn twice. Indices sent back add [hidden].
 * Only the carried key does this: a later copy of the now playing track is a row of its own.
 */
internal fun queueRows(now: TrackInfo?, keyed: List<Pair<String, TrackInfo>>, queuedCount: Int, carried: String?): QueueRows {
    val key = now?.let { carried ?: "now:${it.uri}" } ?: return QueueRows(null, keyed, queuedCount, 0)
    val index = keyed.indexOfFirst { it.first == key }
    return when {
        index < 0 -> QueueRows(key, keyed, queuedCount, 0)
        key == carried -> QueueRows(key, keyed.drop(index + 1), (queuedCount - index - 1).coerceAtLeast(0), index + 1)
        else -> QueueRows("$key#now", keyed, queuedCount, 0)
    }
}

/** The rows a row at [index] may move among: what you queued, or what simply plays next. */
internal fun queueSection(index: Int, queuedCount: Int, lastIndex: Int): IntRange =
    if (index < queuedCount) 0 until queuedCount else queuedCount..lastIndex

/** How far a row dragged from [from] may travel: no further than the first and last slot of its [section]. */
internal fun dragTravel(section: IntRange, from: Int, rowHeight: Int): ClosedFloatingPointRange<Float> =
    ((section.first - from) * rowHeight).toFloat()..((section.last - from) * rowHeight).toFloat()

/** One row's drag wiring, bundled so a row takes a drag contract rather than six loose callbacks. */
private class RowDrag(
    val dragging: Boolean,
    val offsetY: Float,
    val onMeasured: (Int) -> Unit,
    val onStart: () -> Unit,
    val onDrag: (Float) -> Unit,
    val onEnd: () -> Unit,
)

/**
 * The queue itself: what you queued, then what simply plays next, each under its own header.
 *
 * Rows are keyed by the entry rather than its position. An index in the key renames every row below
 * a removed one, which rebuilds the list and can recycle a swipe offset onto a different track.
 * Duplicate qids do occur in an autoplay queue and a repeated key throws, so the nth copy is suffixed.
 */
@Composable
private fun QueueList(
    vm: PlaybackViewModel,
    nowPlaying: ch.snepilatch.app.data.TrackInfo?,
    queue: List<ch.snepilatch.app.data.TrackInfo>,
    allQueued: Int,
    canAddToQueue: Boolean,
    modifier: Modifier = Modifier,
) {
    // Keys ride with their entry, so the preview below can reorder freely without a row's identity
    // following its position. See queueRowKeys for why a positional key is not enough.
    val allKeyed = remember(queue) { queueRowKeys(queue).zip(queue) }
    // The row that was tapped last, as key and uri: preferred over an earlier copy of the same track.
    var tapped by remember { mutableStateOf<Pair<String, String>?>(null) }
    // The rows as the last composition drew them, and how many of those were queued. When the track
    // changes to their head (next, or the song ending), that row flies up into now playing (queueRows).
    val previous = remember { arrayOf(QueueSnapshot(emptyList(), 0)) }
    // A row swiped away here: its leaving the head is a removal, not the queue moving on.
    var removedKey by remember { mutableStateOf<String?>(null) }
    // The queue can drop its head before the track change lands: the head stays drawn until it does.
    val held = previous[0].takeIf { headPoppedAhead(it, allKeyed, nowPlaying?.uri, removedKey) }
    val drawn = held ?: QueueSnapshot(allKeyed, allQueued)
    val movedUp = remember(nowPlaying?.uri) { movedUpKey(tapped, previous[0].rows.firstOrNull(), nowPlaying?.uri) }
    SideEffect { previous[0] = drawn }
    val view = queueRows(nowPlaying, drawn.rows, drawn.queuedCount, movedUp)
    // Rows drawn but already gone from the queue (held) or still in it but left out (view.hidden).
    val offset = view.hidden - (drawn.rows.size - allKeyed.size)
    val keyed = view.rows
    val queuedCount = view.queuedCount
    val nowKey = view.nowKey
    var dragKey by remember { mutableStateOf<String?>(null) }
    var dragFrom by remember { mutableIntStateOf(-1) }
    var dragDy by remember { mutableFloatStateOf(0f) }
    var rowHeight by remember { mutableIntStateOf(0) }

    fun sectionOf(index: Int): IntRange = queueSection(index, queuedCount, keyed.lastIndex)

    val steps = if (rowHeight > 0) (dragDy / rowHeight).roundToInt() else 0
    val dragTo = if (dragFrom >= 0) (dragFrom + steps).coerceIn(sectionOf(dragFrom)) else -1
    // Rows shift as the finger crosses them rather than only on release. Seeing where it will land
    // is the point of dragging; without it the gesture gives nothing back until it is too late.
    val shown = if (dragKey != null && dragTo >= 0 && dragTo != dragFrom) {
        keyed.toMutableList().apply { add(dragTo, removeAt(dragFrom)) }
    } else {
        keyed
    }
    // What is left after the row has snapped into its previewed slot, so it keeps tracking the
    // finger instead of jumping a whole row at a time.
    val carried = if (dragFrom >= 0) dragDy - (dragTo - dragFrom) * rowHeight else 0f

    // A section of one has nowhere to move to, so its row gets no grip.
    fun dragFor(key: String, track: ch.snepilatch.app.data.TrackInfo, displayIndex: Int): RowDrag? {
        if (sectionOf(displayIndex).count() < 2) return null
        return RowDrag(
            dragging = key == dragKey,
            offsetY = if (key == dragKey) carried else 0f,
            onMeasured = { rowHeight = it },
            onStart = {
                dragKey = key
                dragFrom = displayIndex
                dragDy = 0f
            },
            // Held inside the row's own section: past its first or last slot the row stops, rather
            // than riding over the other section's rows it can never be dropped among.
            onDrag = { dy ->
                dragDy = (dragDy + dy).coerceIn(dragTravel(sectionOf(dragFrom), dragFrom, rowHeight))
            },
            onEnd = {
                // Recomputed here rather than captured: pointerInput keeps the callbacks from the
                // composition the gesture started in, where dragFrom was still -1, so a captured
                // target is always the one from before the drag began.
                val from = dragFrom
                val travelled = if (rowHeight > 0) (dragDy / rowHeight).roundToInt() else 0
                val to = if (from >= 0) (from + travelled).coerceIn(sectionOf(from)) else from
                LokiLogger.i(
                    "QueueDrag",
                    "drop from=$from to=$to dy=$dragDy rowHeight=$rowHeight queued=$queuedCount"
                )
                dragKey = null
                dragFrom = -1
                dragDy = 0f
                if (from >= 0 && to != from) vm.moveQueueEntry(track, to + offset)
            },
        )
    }

    val upNext = shown.drop(queuedCount)
    val queueTime = nextInQueueTime(shown.map { it.second }, queuedCount)

    fun remove(entry: Pair<String, TrackInfo>) {
        removedKey = entry.first
        vm.removeFromQueue(entry.second)
    }

    fun tap(key: String, track: ch.snepilatch.app.data.TrackInfo, index: Int) {
        tapped = key to track.uri
        if (index + offset >= 0) vm.skipToQueueIndex(index + offset)
    }

    // Asked first, as the web player does: it cannot be undone (#1279).
    var confirmClear by remember { mutableStateOf(false) }
    ClearQueueDialog(confirmClear, queuedCount, onConfirm = { vm.clearQueue() }, onDismiss = { confirmClear = false })

    // Keyed rows plus animateItem: a row that leaves fades out and the rest slide into place, so a
    // tap or a removal reads as the list moving up rather than being redrawn.
    LazyColumn(modifier, contentPadding = PaddingValues(bottom = 16.dp)) {
        if (nowPlaying != null && nowKey != null) {
            item(key = "header-now") { SectionHeader(stringResource(R.string.now_playing), Modifier.animateItem()) }
            item(key = nowKey) { NowPlayingRow(nowPlaying, Modifier.animateItem()) }
        }
        if (queuedCount > 0) {
            item(key = "header-queued") {
                SectionHeader(
                    stringResource(R.string.queue_next_in_queue),
                    Modifier.animateItem(),
                    formatTime(queueTime),
                    onClear = { confirmClear = true },
                )
            }
            itemsIndexed(shown.take(queuedCount), key = { _, entry -> entry.first }) { i, entry ->
                SwipeableQueueRow(
                    entry.second,
                    dragFor(entry.first, entry.second, i),
                    onClick = { tap(entry.first, entry.second, i) },
                    onRemove = { remove(entry) },
                    onAdd = null,
                    modifier = rowAnimation(entry.first == dragKey),
                )
            }
        }
        if (upNext.isNotEmpty()) {
            item(key = "header-upnext") {
                SectionHeader(stringResource(R.string.queue_next_up), Modifier.animateItem())
            }
            itemsIndexed(upNext, key = { _, entry -> entry.first }) { i, entry ->
                UpNextRow(
                    entry.second,
                    dragFor(entry.first, entry.second, queuedCount + i),
                    onClick = { tap(entry.first, entry.second, queuedCount + i) },
                    onRemove = { remove(entry) },
                    onAdd = ({ vm.addToQueue(entry.second.uri) }).takeIf { canAddToQueue },
                    modifier = rowAnimation(entry.first == dragKey),
                )
            }
        }
    }
}

/**
 * A queue row you can swipe away, or swipe into the immediate queue when it is only up next.
 *
 * Explicit queue entries only support removal. Context entries support both actions because adding
 * one to the queue is what makes it play before the rest of the context.
 */
/** On a remote guest's sheet this is the host's queue: there it is only looked at, nothing here can edit it. */
@Composable
private fun UpNextRow(
    track: ch.snepilatch.app.data.TrackInfo,
    drag: RowDrag?,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    onAdd: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (RelayJam.remoteOnly) {
        QueueRow(track, onClick = {}, drag = null)
    } else {
        SwipeableQueueRow(track, drag, onClick, onRemove, onAdd, modifier)
    }
}

@Composable
private fun SwipeableQueueRow(
    track: ch.snepilatch.app.data.TrackInfo,
    drag: RowDrag?,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    onAdd: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val theme by ThemeController.themeColors.collectAsState()
    val swipeEnabled = drag?.dragging != true
    SwipeableActionRow(
        modifier = modifier
            // The dragged row rides above the rest and follows the finger; everything else
            // holds still until the drop, so the list cannot reflow under the gesture. Rows sit
            // above the now playing item so a tapped row travelling up passes behind them.
            .zIndex(if (drag?.dragging == true) 2f else 1f)
            .offset { IntOffset(0, (drag?.offsetY ?: 0f).roundToInt()) },
        startToEndAction = onAdd?.let {
            SwipeAction(
                Icons.AutoMirrored.Rounded.QueueMusic,
                stringResource(R.string.add_to_queue),
                theme.primary,
                it,
                resetAfterRun = true,
            )
        },
        endToStartAction = SwipeAction(
            Icons.Rounded.Delete,
            stringResource(R.string.queue_remove),
            SnepilatchError,
            onRemove,
            resetAfterRun = false,
        ),
        enableDismissFromEndToStart = swipeEnabled,
        enableDismissFromStartToEnd = swipeEnabled,
        contentBackground = SnepilatchElevated,
    ) { QueueRow(track, onClick, drag) }
}

/** Opaque and above the now playing row, so a tapped row travelling up passes behind it. */
@Composable
private fun SectionHeader(title: String, modifier: Modifier = Modifier, trailing: String? = null, onClear: (() -> Unit)? = null) {
    Row(
        modifier
            .zIndex(1f)
            .fillMaxWidth()
            .background(SnepilatchElevated)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            color = SnepilatchLightGray,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        trailing?.let {
            Text(
                it,
                color = SnepilatchLightGray,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        onClear?.let {
            Text(
                stringResource(R.string.queue_clear),
                color = SnepilatchWhite,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 8.dp).clickable(onClick = it),
            )
        }
    }
}

@Composable
private fun QueueRow(
    track: ch.snepilatch.app.data.TrackInfo,
    onClick: () -> Unit,
    drag: RowDrag?,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .onSizeChanged { drag?.onMeasured?.invoke(it.height) }
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SpfyImage(track.albumArt, Modifier.size(48.dp).clip(RoundedCornerShape(4.dp)))
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(track.name, color = SnepilatchWhite, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist, color = SnepilatchLightGray, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DownloadStatus(track, ThemeController.themeColors.collectAsState().value.primary)
        // A smart shuffle recommendation, marked so it is not mistaken for a track of the context.
        if (track.isRecommended) {
            Icon(
                Icons.Rounded.AutoAwesome,
                stringResource(R.string.shuffle),
                tint = SnepilatchLightGray,
                modifier = Modifier.padding(start = 8.dp).size(18.dp)
            )
        }
        if (drag != null) {
            Icon(
                Icons.Rounded.DragHandle,
                stringResource(R.string.queue_reorder),
                tint = SnepilatchLightGray,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .size(24.dp)
                    // The grip starts the drag, not the row: a row-wide vertical drag would fight
                    // the list's own scrolling, which is why a touch queue needs a handle at all.
                    .pointerInput(track.qid) {
                        detectDragGestures(
                            onDragStart = { drag.onStart() },
                            onDrag = { change, amount ->
                                change.consume()
                                drag.onDrag(amount.y)
                            },
                            onDragEnd = { drag.onEnd() },
                            onDragCancel = { drag.onEnd() },
                        )
                    }
            )
        }
    }
}

@Composable
private fun NowPlayingRow(track: ch.snepilatch.app.data.TrackInfo, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .background(SnepilatchGray.copy(alpha = 0.5f))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SpfyImage(track.albumArt, Modifier.size(48.dp).clip(RoundedCornerShape(4.dp)))
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(track.name, color = SnepilatchWhite, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist, color = SnepilatchLightGray, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DownloadStatus(track, ThemeController.themeColors.collectAsState().value.primary)
    }
}

/** The web player's clear-queue confirmation, with its texts. */
@Composable
private fun ClearQueueDialog(visible: Boolean, count: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    if (!visible) return
    ch.snepilatch.app.ui.shared.TightAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(androidx.compose.ui.res.pluralStringResource(R.plurals.queue_clear_title, count), color = SnepilatchWhite)
        },
        text = { Text(stringResource(R.string.queue_clear_message), color = SnepilatchLightGray) },
        containerColor = ch.snepilatch.app.ui.theme.SnepilatchGray,
        confirmButton = {
            androidx.compose.material3.TextButton(
                onClick = {
                    onConfirm()
                    onDismiss()
                },
            ) {
                Text(stringResource(R.string.queue_clear_yes), color = androidx.compose.ui.graphics.Color.Red)
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel), color = SnepilatchLightGray)
            }
        },
    )
}

/**
 * Rows glide into place, except the one under the finger (#1282). The preview reorders the list during
 * the drag, and the dragged row's own placement animation fought the offset that keeps it under the
 * finger: it lagged, jumped and slid over its neighbours.
 */
private fun androidx.compose.foundation.lazy.LazyItemScope.rowAnimation(dragged: Boolean): Modifier =
    Modifier.animateItem(
        placementSpec = if (dragged) {
            null
        } else {
            androidx.compose.animation.core.spring(
                stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow,
                visibilityThreshold = androidx.compose.ui.unit.IntOffset.VisibilityThreshold,
            )
        },
    )
