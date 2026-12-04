package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.R
import ch.snepilatch.app.logic.download.LocalFiles
import ch.snepilatch.app.logic.shared.LokiLogger
import kotify.api.album.Album
import kotify.api.artist.Artist
import kotify.api.playlist.Playlist
import kotify.api.podcast.Podcast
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

/** What the library can hold; a track, an episode or a collection card has no library save (#1185). */
val LIBRARY_TYPES = setOf("artist", "album", "playlist", "show")

/**
 * A show is followed through the podcast follow call, as on the show page and in the web player
 * (#1185). It used to fall through to a rootlist change for a playlist that does not exist.
 */
fun PlaybackViewModel.saveToLibrary(type: String, id: String, onSaved: (() -> Unit)? = null) {
    when (type) {
        "artist" -> followArtist(id, onSaved)
        "playlist" -> savePlaylist(id, onSaved)
        "album", "show" -> launchWithSession("saveToLibrary", R.string.error_save_library, R.string.added_to_library) { sess ->
            if (type == "album") Album(sess).saveToLibrary(id) else Podcast(sess, id).follow()
            onSaved?.invoke()
        }
        else -> LokiLogger.w("LibraryActions", "No library save for a $type")
    }
}

/** The mirror of [saveToLibrary], so a caller can undo a save without holding the library list. */
fun PlaybackViewModel.removeFromLibrary(type: String, id: String, onDone: (() -> Unit)? = null) {
    if (type !in LIBRARY_TYPES) return
    launchWithSession("removeFromLibrary", R.string.error_save_library, R.string.removed_from_library) { sess ->
        when (type) {
            "artist" -> Artist(sess).unfollow(id)
            "album" -> Album(sess).removeFromLibrary(id)
            "show" -> Podcast(sess, id).unfollow()
            else -> Playlist(sess).deletePlaylist(id, username)
        }
        onDone?.invoke()
    }
}
