package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.R
import ch.snepilatch.app.logic.download.LocalFiles
import kotify.api.artist.Artist
import kotify.api.song.Song

// The like heart, follows and library saves: requests on the session, no playback state.

fun PlaybackViewModel.showPlaylistPickerForTrack(trackUri: String) { showPlaylistPickerForTracks(listOf(trackUri)) }

fun PlaybackViewModel.showPlaylistPickerForTracks(trackUris: List<String>) {
    if (trackUris.isEmpty()) return
    pendingPlaylistTrackUris.value = trackUris
    showPlaylistPicker.value = true
}

fun PlaybackViewModel.likeSong(trackId: String) {
    if (_playback.value.track?.uri?.startsWith(LocalFiles.URI_PREFIX) == true) return
    launchWithSession("likeSong", R.string.error_like, R.string.added_to_liked_songs) { sess ->
        Song(sess).likeSong(trackId)
        likedChanged("spotify:track:$trackId", true)
    }
}

fun PlaybackViewModel.unlikeSong(trackId: String) {
    if (_playback.value.track?.uri?.startsWith(LocalFiles.URI_PREFIX) == true) return
    launchWithSession("unlikeSong", R.string.error_like, R.string.removed_from_liked_songs) { sess ->
        Song(sess).unlikeSong(trackId)
        likedChanged("spotify:track:$trackId", false)
    }
}

/** [onSaved] runs once the server has taken it, for a caller that shows the library. */
fun PlaybackViewModel.followArtist(artistId: String, onSaved: (() -> Unit)? = null) {
    launchWithSession("followArtist", R.string.error_follow, R.string.added_to_library) { sess ->
        Artist(sess).follow(artistId)
        onSaved?.invoke()
    }
}

fun PlaybackViewModel.savePlaylist(playlistId: String, onSaved: (() -> Unit)? = null) {
    launchWithSession("savePlaylist", R.string.error_save_library, R.string.added_to_library) { sess ->
        // Playlists live in the rootlist, not the generic library (which rejects PLAYLIST uris),
        // so saveToLibrary needs the current username.
        kotify.api.playlist.Playlist(sess).saveToLibrary(playlistId, username)
        onSaved?.invoke()
    }
}
