package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.logic.shared.LokiLogger
import ch.snepilatch.app.logic.shared.spfyId

// Playback-context bridges: these read PlayerConnect / playingContext (playback-owned), then hand
// off to DetailViewModel via DetailRoutes to open the resolved page.
fun PlaybackViewModel.openAlbumFromCurrentTrack() {
    launchWithPlayer("openAlbumFromCurrentTrack") { pc ->
        val state = pc.getState() ?: return@launchWithPlayer
        val track = state.track ?: return@launchWithPlayer
        if (openShowOf(track)) return@launchWithPlayer
        val albumUri = track.albumUri?.takeIf { it.isNotBlank() }
            ?: state.context_uri?.takeIf { it.contains(":album:") }
        if (albumUri != null) {
            val albumId = albumUri.removePrefix("spotify:album:")
            DetailRoutes.openAlbum(albumId)
        } else {
            LokiLogger.w("PlaybackVM", "No album URI on current track")
        }
    }
}

/**
 * An episode has a show where a track has its artist and album, carried as `album_uri`, so both
 * lines under the title open it. False for anything that is not an episode with a show.
 */
private fun openShowOf(track: kotify.api.playerstatus.PlayerTrack): Boolean {
    if (!track.uri.startsWith("spotify:episode:")) return false
    val showUri = track.albumUri?.takeIf { it.startsWith("spotify:show:") } ?: return false
    DetailRoutes.openShow(spfyId(showUri))
    return true
}

fun PlaybackViewModel.navigateToContext() {
    val ctx = playingContext.value ?: return
    val uri = ctx.uri ?: return
    when {
        uri.contains(":playlist:") -> DetailRoutes.openPlaylist(uri.substringAfter(":playlist:"))
        uri.contains(":album:") -> DetailRoutes.openAlbum(uri.substringAfter(":album:"))
        uri.contains(":artist:") -> DetailRoutes.openArtist(uri.substringAfter(":artist:"))
        uri.contains(":collection:tracks") -> DetailRoutes.openLikedSongs()
        uri.contains(":show:") -> DetailRoutes.openShow(uri.substringAfter(":show:"))
    }
}

fun PlaybackViewModel.openArtistFromCurrentTrack() {
    launchWithPlayer("openArtistFromCurrentTrack") { pc ->
        val state = pc.getState() ?: return@launchWithPlayer
        val track = state.track ?: return@launchWithPlayer
        if (openShowOf(track)) return@launchWithPlayer
        val artistUri = track.artistUri?.takeIf { it.isNotBlank() }
        if (artistUri != null) {
            val artistId = artistUri.removePrefix("spotify:artist:")
            DetailRoutes.openArtist(artistId)
        }
    }
}
