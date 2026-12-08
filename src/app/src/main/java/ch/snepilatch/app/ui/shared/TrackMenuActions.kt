package ch.snepilatch.app.ui.shared

import androidx.compose.material.icons.rounded.QueuePlayNext
import ch.snepilatch.app.viewmodel.playNext
import ch.snepilatch.app.viewmodel.likeSong
import ch.snepilatch.app.viewmodel.showPlaylistPickerForTrack
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlaylistRemove
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Share
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import ch.snepilatch.app.logic.download.Downloads
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.OfflinePin
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.res.stringResource
import ch.snepilatch.app.R
import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.podcast.YourEpisodes
import ch.snepilatch.app.logic.shared.shareSpfyUri
import ch.snepilatch.app.viewmodel.DetailViewModel
import ch.snepilatch.app.viewmodel.PlaybackViewModel

/**
 * The context menu of a track wherever it opens: queue, playlist, an optional remove-from-playlist,
 * like, then the pages it makes sense to visit from here, and share. [close] runs before anything
 * navigates away, the way every row did by hand.
 */
@Composable
fun trackMenuActions(
    track: TrackInfo,
    vm: PlaybackViewModel,
    detailVm: DetailViewModel,
    close: () -> Unit,
    options: TrackMenuOptions = TrackMenuOptions(),
): List<MenuAction> {
    if (track.uri.startsWith("spotify:episode:")) return episodeMenuActions(track, vm, detailVm, close, options)
    val context = LocalContext.current
    val shareLabel = stringResource(R.string.share)
    val downloadedIndex by Downloads.index.collectAsState()
    val inFlight by Downloads.inProgress.collectAsState()
    val isDownloaded = Downloads.isDownloaded(downloadedIndex, track.uri, track.name, track.artist)
    return listOfNotNull(
        // Every track menu offers it, not only playlist rows (#574).
        MenuAction(
            if (isDownloaded) Icons.Rounded.OfflinePin else Icons.Rounded.DownloadForOffline,
            stringResource(if (isDownloaded) R.string.remove_download else R.string.download_track),
        ) {
            when {
                track.uri in inFlight -> Unit
                isDownloaded -> vm.removeDownload(track.uri)
                else -> {
                    // From an album or playlist page the track is filed under it, so it shows there
                    // offline and in its Downloaded group; anywhere else it stays a single (#876).
                    val page = detailVm.detail.value
                    if (options.pageUri != null && options.pageUri == page.uri && page.type in setOf("album", "playlist")) {
                        vm.downloadTracks(listOf(track), context, page.uri, page.name, page.type, page.imageUrl)
                    } else {
                        vm.downloadTrack(track, context)
                    }
                }
            }
            close()
        },
        MenuAction(Icons.Rounded.QueuePlayNext, stringResource(R.string.play_next)) {
            vm.playNext(track.uri)
            close()
        },
        MenuAction(Icons.AutoMirrored.Rounded.QueueMusic, stringResource(R.string.add_to_queue)) {
            vm.addToQueue(track.uri)
            close()
        },
        MenuAction(Icons.AutoMirrored.Rounded.PlaylistAdd, stringResource(R.string.add_to_playlist)) {
            close()
            vm.showPlaylistPickerForTrack(track.uri)
        },
        options.removeFromPlaylist?.let { remove ->
            MenuAction(Icons.Rounded.PlaylistRemove, stringResource(R.string.remove_from_playlist)) {
                close()
                remove()
            }
        },
        MenuAction(Icons.Rounded.Favorite, stringResource(R.string.like)) {
            vm.likeSong(track.uri.removePrefix("spotify:track:"))
            close()
        },
        MenuAction(Icons.Rounded.Radio, stringResource(R.string.go_to_song_radio)) {
            close()
            detailVm.openRadio(track.uri)
        }.takeIf { options.radio },
        MenuAction(Icons.Rounded.Album, stringResource(R.string.visit_album)) {
            close()
            detailVm.openAlbumForTrack(track.uri)
        }.takeIf { options.visitAlbum },
        MenuAction(Icons.Rounded.Person, stringResource(R.string.visit_artist)) {
            close()
            detailVm.openArtistForTrack(track.uri)
        }.takeIf { options.visitArtist },
        MenuAction(Icons.Rounded.Share, shareLabel) {
            close()
            shareSpfyUri(context, track.uri, shareLabel)
        },
    )
}

/**
 * An episode's menu, in the web player's order: add to playlist, Your Episodes, add to queue, share.
 * Like, song radio, album and artist are track things it leaves out, and downloads hold tracks only.
 */
@Composable
private fun episodeMenuActions(
    track: TrackInfo,
    vm: PlaybackViewModel,
    detailVm: DetailViewModel,
    close: () -> Unit,
    options: TrackMenuOptions,
): List<MenuAction> {
    val context = LocalContext.current
    val shareLabel = stringResource(R.string.share)
    val savedEpisodes by YourEpisodes.saved.collectAsState()
    val saved = track.uri in savedEpisodes
    // Opened from the queue or the player, nothing has looked this episode up yet.
    LaunchedEffect(track.uri) { detailVm.refreshSavedEpisodes(listOf(track.uri)) }
    return listOfNotNull(
        MenuAction(Icons.AutoMirrored.Rounded.PlaylistAdd, stringResource(R.string.add_to_playlist)) {
            close()
            vm.showPlaylistPickerForTrack(track.uri)
        },
        options.removeFromPlaylist?.let { remove ->
            MenuAction(Icons.Rounded.PlaylistRemove, stringResource(R.string.remove_from_playlist)) {
                close()
                remove()
            }
        },
        MenuAction(
            if (saved) Icons.Rounded.CheckCircle else Icons.Rounded.AddCircleOutline,
            stringResource(if (saved) R.string.remove_from_your_episodes else R.string.save_to_your_episodes),
        ) {
            detailVm.toggleEpisodeSaved(track.uri)
            close()
        },
        MenuAction(Icons.Rounded.QueuePlayNext, stringResource(R.string.play_next)) {
            vm.playNext(track.uri)
            close()
        },
        MenuAction(Icons.AutoMirrored.Rounded.QueueMusic, stringResource(R.string.add_to_queue)) {
            vm.addToQueue(track.uri)
            close()
        },
        MenuAction(Icons.Rounded.Share, shareLabel) {
            close()
            shareSpfyUri(context, track.uri, shareLabel)
        },
    )
}
