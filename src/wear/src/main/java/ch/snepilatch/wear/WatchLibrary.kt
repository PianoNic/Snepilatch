package ch.snepilatch.wear

import ch.snepilatch.app.logic.shared.LokiLogger
import ch.snepilatch.app.logic.shared.spfyId
import kotify.api.album.Album
import kotify.api.playlist.LIKED_SONGS_PLAYLIST_ID
import kotify.api.playlist.Playlist
import kotify.api.playlist.PlaylistInfo
import kotify.api.song.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * What the watch browses (library, a list's tracks, search) through the same Kotify reads the
 * phone's Library, Detail and Search screens use, and the Connect commands its rows send.
 */
object WatchLibrary {
    private const val TAG = "WearLibrary"
    private const val PAGE = 50
    private const val SEARCH_TRACKS = 10
    private const val SEARCH_LISTS = 5
    const val LIKED_URI = "spotify:collection:tracks"
    private const val TRACK_PREFIX = "spotify:track:"

    enum class Kind { LIKED, PLAYLIST, ALBUM, TRACK }

    data class Row(
        val uri: String,
        val title: String,
        val subtitle: String?,
        val imageUrl: String?,
        val kind: Kind,
        val uid: String? = null,
        val index: Int? = null,
        val durationMs: Long = 0,
    ) {
        /** As a track to resolve: the subtitle holds its artists, the first is the primary one. */
        fun toRef() = TrackRef(uri, title, subtitle?.substringBefore(", "), subtitle.orEmpty(), durationMs, imageUrl)
    }

    data class TrackList(val uri: String, val name: String, val tracks: List<Row>)

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // The names of the lists seen, so the queue can say what it is playing from.
    private val names = ConcurrentHashMap<String, String>()

    fun contextName(uri: String?): String? = uri?.let {
        names[it] ?: if (it.contains(":collection")) "Liked Songs" else null
    }

    /** The user's Liked Songs, playlists and albums, Liked Songs first. */
    suspend fun library(): List<Row> {
        val sess = WatchPlayback.session ?: return emptyList()
        val items = Playlist(sess).getLibrary(limit = PAGE).items
        val rows = items.mapNotNull { item ->
            val kind = when (item.type) {
                "collection" -> Kind.LIKED
                "playlist" -> Kind.PLAYLIST
                "album" -> Kind.ALBUM
                else -> return@mapNotNull null
            }
            Row(item.uri, item.name, item.ownerName, artUrl(item.imageUrl), kind)
        }
        val liked = rows.firstOrNull { it.kind == Kind.LIKED } ?: Row(LIKED_URI, "Liked Songs", null, null, Kind.LIKED)
        return (listOf(liked) + rows.filter { it.kind != Kind.LIKED }).onEach { names[it.uri] = it.title }
    }

    /** The tracks of a playlist, album or Liked Songs, first page. */
    suspend fun tracks(list: Row): TrackList {
        val sess = WatchPlayback.session ?: return TrackList(list.uri, list.title, emptyList())
        val tracks = when (list.kind) {
            Kind.LIKED -> Playlist(sess).getPlaylist(LIKED_SONGS_PLAYLIST_ID, PAGE, 0).rows()
            Kind.PLAYLIST -> Playlist(sess).getPlaylist(spfyId(list.uri), PAGE, 0).rows()
            Kind.ALBUM -> Album(sess).getAlbum(spfyId(list.uri), limit = PAGE).let { album ->
                val cover = artUrl(album.coverArtUrl)
                album.tracks.mapIndexed { i, t ->
                    Row(t.uri, t.name, t.artists.joinToString(", "), cover, Kind.TRACK, index = i, durationMs = t.durationMs)
                }
            }
            Kind.TRACK -> emptyList()
        }
        names[list.uri] = list.title
        return TrackList(list.uri, list.title, tracks)
    }

    private fun PlaylistInfo.rows(): List<Row> = tracks.mapIndexed { i, t ->
        Row(t.uri, t.name, t.artists.joinToString(", "), artUrl(t.coverArtUrl), Kind.TRACK, uid = t.uid, index = i, durationMs = t.durationMs)
    }

    /** Tracks first, then playlists and albums. */
    suspend fun search(query: String): List<Row> {
        val sess = WatchPlayback.session ?: return emptyList()
        val result = Song(sess).search(query, limit = SEARCH_TRACKS)
        val tracks = result.tracks.items.map { t ->
            val artists = t.artists.joinToString(", ") { artist -> artist.name }
            Row(t.uri, t.name, artists, artUrl(t.album.coverArtUrl), Kind.TRACK, durationMs = t.durationMs)
        }
        val playlists = result.playlists.items.take(SEARCH_LISTS).map {
            Row(it.uri, it.name, it.ownerName, artUrl(it.coverArtUrl), Kind.PLAYLIST)
        }
        val albums = result.albums.items.take(SEARCH_LISTS).map { Row(it.uri, it.name, null, null, Kind.ALBUM) }
        return (tracks + playlists + albums).onEach { if (it.kind != Kind.TRACK) names[it.uri] = it.title }
    }

    /** Starts [track], in [contextUri] when it came from a list, on the watch. */
    fun play(track: Row, contextUri: String?) = WatchOutput.whenSuitable {
        command("play ${track.uri} in ${contextUri ?: "no context"}") { pc ->
            if (WatchPlayback.nowPlaying.value.otherDeviceActive) pc.transferPlaybackHere(restorePaused = true)
            WatchPlayback.pendingUserPlay = true
            pc.playTrack(track.uri, contextUri, track.uid, track.index)
        }
    }

    /** Plays a whole list from its top, or shuffled. */
    fun playAll(contextUri: String, shuffle: Boolean) = WatchOutput.whenSuitable {
        command("playAll $contextUri shuffle=$shuffle") { pc ->
            if (WatchPlayback.nowPlaying.value.otherDeviceActive) pc.transferPlaybackHere(restorePaused = true)
            WatchPlayback.pendingUserPlay = true
            pc.playContext(contextUri, shuffle)
        }
    }

    /** Keeps [list] on the watch, or removes it when it is kept already. */
    suspend fun toggleDownload(list: Row) {
        if (WatchDownloads.isKept(list.uri)) {
            WatchDownloads.remove(list.uri)
            return
        }
        WatchDownloads.keep(list, tracks(list).tracks.map { it.toRef() })
    }

    fun toggleShuffle() {
        if (WatchOffline.active) return
        val on = WatchPlayback.nowPlaying.value.shuffle
        command("shuffle ${!on}") { pc -> pc.setShuffle(if (on) "off" else "on") }
    }

    /** The web player's cycle: off, context, track, off. */
    fun cycleRepeat() {
        if (WatchOffline.active) return WatchOffline.cycleRepeat()
        val next = when (WatchPlayback.nowPlaying.value.repeat) {
            "off" -> "context"
            "context" -> "track"
            else -> "off"
        }
        command("repeat $next") { pc -> pc.setRepeat(next) }
    }

    /** Asks whether [trackUri] is in Liked Songs, for the like toggle. */
    fun checkLiked(trackUri: String) {
        if (!trackUri.startsWith(TRACK_PREFIX)) return setLiked(trackUri, false)
        val sess = WatchPlayback.session ?: return
        io.launch {
            runCatching { Song(sess).isLiked(spfyId(trackUri)) }
                .onSuccess { setLiked(trackUri, it) }
                .onFailure { LokiLogger.w(TAG, "Like state of $trackUri unknown: ${it.message}") }
        }
    }

    fun toggleLike() {
        val np = WatchPlayback.nowPlaying.value
        val uri = np.trackUri?.takeIf { it.startsWith(TRACK_PREFIX) } ?: return
        val sess = WatchPlayback.session ?: return
        val like = !np.liked
        setLiked(uri, like)
        io.launch {
            runCatching { if (like) Song(sess).likeSong(spfyId(uri)) else Song(sess).unlikeSong(spfyId(uri)) }
                .onFailure {
                    LokiLogger.w(TAG, "Like of $uri not saved: ${it.message}")
                    setLiked(uri, !like)
                }
        }
    }

    private fun setLiked(trackUri: String, liked: Boolean) {
        val flow = WatchPlayback.nowPlayingFlow
        if (flow.value.trackUri == trackUri) flow.value = flow.value.copy(liked = liked)
    }

    private fun command(name: String, block: suspend (kotify.api.playerconnect.PlayerConnect) -> Any?) {
        val pc = WatchPlayback.connect ?: return
        io.launch {
            try {
                block(pc)
                LokiLogger.i(TAG, "CMD $name done")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed command has no echo, so a play waiting for one must not catch a later change.
                WatchPlayback.pendingUserPlay = false
                LokiLogger.e(TAG, "CMD $name failed", e)
            }
        }
    }
}
