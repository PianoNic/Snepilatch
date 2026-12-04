package ch.snepilatch.app.viewmodel

import androidx.lifecycle.viewModelScope
import ch.snepilatch.app.data.*
import ch.snepilatch.app.logic.download.Downloads
import ch.snepilatch.app.logic.download.toTrackInfo
import ch.snepilatch.app.logic.shared.LoadError
import ch.snepilatch.app.logic.shared.NetworkState
import ch.snepilatch.app.logic.shared.loadErrorOf
import ch.snepilatch.app.logic.shared.SessionHolder
import ch.snepilatch.app.logic.shared.LokiLogger
import kotify.api.album.Album
import kotify.api.artist.Artist
import kotify.api.playlist.LIKED_SONGS_PLAYLIST_ID
import kotify.api.playlist.PLAYLIST_FIRST_PAGE
import kotify.api.playlist.Playlist
import kotify.api.playlist.PlaylistInfo
import kotify.api.podcast.Podcast
import kotify.api.radio.Radio
import kotify.api.song.Song
import kotify.session.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ch.snepilatch.app.logic.shared.Navigator
import ch.snepilatch.app.logic.shared.SessionViewModel
import ch.snepilatch.app.logic.shared.launchWith
import ch.snepilatch.app.logic.shared.spfyId
import ch.snepilatch.app.logic.podcast.YourEpisodes
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * ViewModel for the shared detail screen (playlist / album / artist / show).
 *
 * Owns the detail data + its pagination + the follow/save toggle, and the
 * openers that navigate to a detail and load it. Navigation goes through the
 * process-scoped [Navigator]; the session comes from [SessionHolder]. Screens
 * obtain this via `viewModel()` alongside [PlaybackViewModel].
 *
 * [PlaybackViewModel]'s deep-link handler and playback-context bridges
 * (openAlbumFromCurrentTrack / openArtistFromCurrentTrack / navigateToContext)
 * need PlayerConnect / playingContext, so they stay there and reach the openers
 * through [DetailRoutes] rather than holding a reference to this ViewModel.
 */
class DetailViewModel : SessionViewModel("DetailVM") {

    private val _detail = MutableStateFlow(DetailData())
    val detail: StateFlow<DetailData> = _detail

    val isLoading = MutableStateFlow(false)

    /** Why the open page failed to load, shown in place of an empty page; null while it is fine. */
    val loadError = MutableStateFlow<LoadError?>(null)
    private var reload: (() -> Unit)? = null

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore

    val detailSaved = MutableStateFlow(false)

    init { DetailRoutes.register(this) }

    override fun onCleared() {
        DetailRoutes.unregister(this)
        super.onCleared()
    }

    /** Navigate to a detail screen and load it under [isLoading]; a null result leaves the previous
     *  detail unchanged (used by openShow when the podcast has no info). Offline, an album or playlist
     *  ([offlineUri]) is built from its downloads instead: the fetch would fail and leave the previous
     *  page on screen under the new one's name (#876). */
    private fun openDetail(screen: Screen, op: String, offlineUri: String? = null, load: suspend (Session) -> DetailData?) {
        Navigator.navigateTo(screen, restore = snapshot())
        if (offlineUri != null && (!NetworkState.online.value || NetworkState.offlineMode)) {
            synchronized(openLock) {
                supersedeOpen()
                isLoading.value = false
                loadError.value = null
                _detail.value = downloadedDetail(offlineUri)
                reload = null
            }
            return
        }
        val run = { startOpen(op, load) }
        // Stored and started in one step, so the open that runs last is also the one a retry repeats.
        synchronized(openLock) {
            loadError.value = null
            reload = run
            run()
        }
    }

    /**
     * Openers run on the main thread and on IO (openRadio, openAlbumForTrack), so an open is started,
     * superseded and written to under [openLock]; only the newest open writes the page (#1184).
     */
    private val openLock = Any()
    private var openGeneration = 0
    private var openJob: Job? = null

    private fun supersedeOpen(): Int {
        openJob?.cancel()
        return ++openGeneration
    }

    /** Runs [block] only while the open of [generation] is still the newest one. */
    private inline fun ifCurrent(generation: Int, block: () -> Unit) = synchronized(openLock) {
        if (openGeneration == generation) block()
    }

    // launchWith rather than launchWithSessionLoading: its loading flag would be cleared by an open
    // that was replaced, while the newest open owns the spinner from the tap on.
    private fun startOpen(op: String, load: suspend (Session) -> DetailData?) = synchronized(openLock) {
        val generation = supersedeOpen()
        isLoading.value = true
        openJob = launchWith(
            logTag,
            op,
            { SessionHolder.nextSession() },
            onFailure = { ifCurrent(generation) { loadError.value = loadErrorOf(it) } },
            after = { ifCurrent(generation) { isLoading.value = false } },
        ) { sess ->
            val loaded = load(sess)
            ifCurrent(generation) {
                loaded?.let { _detail.value = it }
                loadError.value = null
            }
        }
    }

    /** The open page as it stands, put back as it was when back returns to it: no request (#1183). */
    private fun snapshot(): () -> Unit {
        val detail = _detail.value
        val saved = detailSaved.value
        val error = loadError.value
        val again = reload
        return {
            synchronized(openLock) {
                supersedeOpen()
                isLoading.value = false
                _detail.value = detail
                detailSaved.value = saved
                loadError.value = error
                reload = again
            }
        }
    }

    /** "Try again" on the error state: the same load again, without navigating a second time. */
    fun retry() = synchronized(openLock) { reload }?.invoke()

    /** What the downloads know about [uri]: its name, cover and the tracks on the phone. */
    private fun downloadedDetail(uri: String): DetailData {
        val rows = Downloads.tracksInGroup(uri)
        val group = Downloads.groupsOf(rows).firstOrNull()
        return DetailData(
            name = group?.name.orEmpty(),
            imageUrl = group?.imageUrl,
            tracks = rows.map { it.toTrackInfo() },
            uri = uri,
            type = uri.split(":").getOrNull(1).orEmpty(),
            totalCount = rows.size,
        )
    }

    fun openLikedSongs() = openDetail(Screen.PLAYLIST_DETAIL, "openLikedSongs", "spotify:collection:tracks") { sess ->
        Playlist(sess).getPlaylist(LIKED_SONGS_PLAYLIST_ID, PLAYLIST_FIRST_PAGE, 0).toLikedSongsDetail()
    }

    fun openPlaylist(playlistId: String) {
        // Liked Songs' uri (spotify:collection:tracks) cut down to an id reads "tracks", which no
        // playlist has: a tap somewhere still sends it here, so it opens Liked Songs, and the
        // caller is logged to find it.
        if (playlistId == "tracks") {
            LokiLogger.w(logTag, "Liked Songs opened as a playlist from ${Throwable("caller").stackTrace.drop(1).take(4).joinToString(" < ")}")
            openLikedSongs()
        } else {
            openPlaylistPage(playlistId)
        }
    }

    private fun openPlaylistPage(playlistId: String) = openDetail(Screen.PLAYLIST_DETAIL, "openPlaylist", "spotify:playlist:$playlistId") { sess ->
        // A kept page shows at once and is asked for again behind it: the web player loads a playlist on
        // every open, and the daylist renames itself without a push. A change reloads it (#1057). A page
        // that was not kept has just been asked for, so it is not asked for twice.
        val kept = SessionHolder.playlistStore?.isKept(playlistId, limit = PLAYLIST_FIRST_PAGE, offset = 0) == true
        playlistPage(sess, playlistId, limit = PLAYLIST_FIRST_PAGE, offset = 0).toDetailData(playlistId).also {
            if (kept) {
                launchWithSession("revalidatePlaylist") {
                    SessionHolder.playlistStore?.revalidate(playlistId, limit = PLAYLIST_FIRST_PAGE, offset = 0)
                }
            }
        }
    }

    /**
     * A playlist page from the store, which keeps it until the dealer says it changed. Falls back to
     * a direct read if the store is not up yet, so opening a playlist never depends on init order.
     */
    private suspend fun playlistPage(sess: Session, playlistId: String, limit: Int, offset: Int): PlaylistInfo {
        val store = SessionHolder.playlistStore?.also { watchForInvalidations(it) }
        val started = System.currentTimeMillis()
        val page = store?.page(playlistId, limit, offset)
            ?: Playlist(sess).getPlaylist(playlistId, limit, offset)
        // A cached page returns in about no time; a fetched one does not. Worth a line, because
        // "did that cost a request" is otherwise invisible.
        LokiLogger.i(
            logTag,
            "Playlist $playlistId offset $offset: ${page.tracks.size} tracks in " +
                "${System.currentTimeMillis() - started}ms${if (store == null) " (no store)" else ""}"
        )
        return page
    }

    private var watchingInvalidations = false

    /**
     * Refresh the playlist on screen when it changes somewhere else.
     *
     * Attached on first use rather than in an init block, because the store is created with the
     * session and this ViewModel can exist before that. A playlist that is not on screen needs
     * nothing: its pages are already dropped, so opening it reads fresh.
     */
    private fun watchForInvalidations(store: kotify.api.playlist.PlaylistStore) {
        if (watchingInvalidations) return
        watchingInvalidations = true
        store.onInvalidated { playlistId ->
            val open = _detail.value
            if (open.type != "playlist" || !open.uri.endsWith(playlistId)) return@onInvalidated
            launchWithSession("reloadInvalidatedPlaylist") { sess ->
                val fresh = playlistPage(sess, playlistId, limit = PLAYLIST_FIRST_PAGE, offset = 0).toDetailData(playlistId)
                // The user may have navigated on while this was in flight.
                if (_detail.value.uri == open.uri) {
                    _jumpedRows.value = emptyMap()
                    _detail.value = fresh
                }
            }
        }
    }

    fun openAlbum(albumId: String) = openDetail(Screen.ALBUM_DETAIL, "openAlbum", "spotify:album:$albumId") { sess ->
        Album(sess).getAlbum(albumId, limit = 50).toDetailData(albumId)
    }

    fun openArtist(artistId: String) = openDetail(Screen.ARTIST_DETAIL, "openArtist") { sess ->
        Artist(sess).getArtist(artistId).toDetailData(artistId)
    }

    /**
     * Open a podcast show: the header (cover, publisher, About, follow state) and the first page of
     * episodes, asked for side by side as the web player's show page does. [publisher]/[imageUrl] come
     * from the search/library item that was tapped and stand in when the header is missing. Episodes
     * play as episode-URI [ch.snepilatch.app.data.TrackInfo]s.
     */
    fun openShow(showId: String, publisher: String? = null, imageUrl: String? = null) =
        openDetail(Screen.SHOW_DETAIL, "openShow") { sess ->
            coroutineScope {
                val podcast = Podcast(sess, showId)
                val header = async { podcast.getShowMetadata() }
                podcast.getPodcastInfo(limit = 50, offset = 0)
                    ?.toDetailData(showId, publisher, imageUrl, header.await())
                    .also { if (it == null) LokiLogger.e(logTag, "openShow: no podcast info for $showId") }
            }
        }

    /** Follow or unfollow the open show. The button flips before the request lands and back if it fails. */
    fun toggleShowFollow() {
        val before = _detail.value
        val header = before.show ?: return
        val follow = !header.isFollowed
        _detail.value = before.copy(show = header.copy(isFollowed = follow))
        launchWithSession("toggleShowFollow", onFailure = {
            _detail.value.show?.let { _detail.value = _detail.value.copy(show = it.copy(isFollowed = !follow)) }
        }) { sess ->
            val podcast = Podcast(sess, spfyId(before.uri))
            if (follow) podcast.follow() else podcast.unfollow()
        }
    }

    /** Learn which of the listed episodes are in Your Episodes, for their + buttons. */
    fun refreshSavedEpisodes(uris: List<String>) {
        launchWithSession("refreshSavedEpisodes") { sess -> YourEpisodes.refresh(sess, uris) }
    }

    fun toggleEpisodeSaved(uri: String) {
        launchWithSession("toggleEpisodeSaved") { sess -> YourEpisodes.toggle(sess, uri) }
    }

    /**
     * Open the station for [seedUri] (track = song radio, artist = artist radio) as a normal playlist
     * page. Nothing starts playing — a station *is* a generated playlist.
     *
     * Unlike the other openers this navigates only after the response: the destination isn't known
     * until then, and a seed with no radio would otherwise strand the user on an empty screen.
     */
    fun openRadio(seedUri: String) {
        launchWithSession("openRadio") { sess ->
            val stationUri = Radio(sess).getRadioPlaylistUri(seedUri)
            if (stationUri == null) {
                LokiLogger.w(logTag, "No radio station for $seedUri")
                return@launchWithSession
            }
            openPlaylist(spfyId(stationUri))
        }
    }

    /**
     * Opens the page of an item of [type] (collection, playlist, album, artist, show) identified by
     * [uri]. False when the type has no page, so the caller decides what to do with it instead.
     */
    fun openEntity(type: String, uri: String, owner: String? = null, imageUrl: String? = null, showUri: String? = null): Boolean {
        val id = spfyId(uri)
        when (type) {
            // No episode page: an episode opens its show, never plays from a tap on its card.
            "episode" -> openShow(spfyId(showUri ?: return false), owner)
            "collection" -> openLikedSongs()
            "playlist" -> openPlaylist(id)
            "album" -> openAlbum(id)
            "artist" -> openArtist(id)
            "show" -> openShow(id, owner, imageUrl)
            else -> return false
        }
        return true
    }

    fun openAlbumForTrack(trackUri: String) {
        launchWithSession("openAlbumForTrack") { sess ->
            val trackId = trackUri.removePrefix("spotify:track:")
            val track = Song(sess).getSong(trackId) ?: return@launchWithSession
            val albumUri = track.album.uri.takeIf { it.isNotBlank() } ?: return@launchWithSession
            openAlbum(spfyId(albumUri))
        }
    }

    fun openArtistForTrack(trackUri: String) {
        launchWithSession("openArtistForTrack") { sess ->
            val trackId = trackUri.removePrefix("spotify:track:")
            val track = Song(sess).getSong(trackId) ?: return@launchWithSession
            val artistUri = track.artists.firstOrNull()?.uri?.takeIf { it.isNotBlank() } ?: return@launchWithSession
            openArtist(spfyId(artistUri))
        }
    }

    /** Rows loaded where the scrollbar landed, by position, past the unbroken run in [DetailData.tracks]. */
    private val _jumpedRows = MutableStateFlow<Map<Int, TrackInfo>>(emptyMap())
    val jumpedRows: StateFlow<Map<Int, TrackInfo>> = _jumpedRows
    private var jumpedUri: String? = null

    /**
     * Loads what is missing where the list is now, as the web player does: one page from the first row on
     * screen, the next one once there, and nothing in between. The list's own scrolling calls this one at a
     * time, so a fast drag asks at the pace of the answers and skips everything it flew past.
     */
    suspend fun loadVisibleRows(first: Int, last: Int) {
        val open = _detail.value
        if (open.uri != jumpedUri) {
            jumpedUri = open.uri
            _jumpedRows.value = emptyMap()
        }
        // At the very top the web player asks for nothing until the list moves.
        val ahead = if (first == 0) 0 else DETAIL_PAGE_SIZE
        val wanted = (first - ROWS_KEPT_ABOVE).coerceAtLeast(0)..minOf(last + ahead, open.totalCount - 1)
        val isLoaded = { row: Int -> row < open.tracks.size || row in _jumpedRows.value }
        val missing = wanted.firstOrNull { !isLoaded(it) } ?: return
        val window = pageWindow(missing, DETAIL_PAGE_SIZE, isLoaded)
        val session = SessionHolder.session ?: return
        val page = try {
            rowsAt(session, open.uri, window)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LokiLogger.e(logTag, "loadVisibleRows", e)
            return
        }
        if (_detail.value.uri != open.uri) return
        val rows = _jumpedRows.value.toMutableMap()
        page.forEachIndexed { i, track -> rows[window.offset + i] = track }
        // Rows that now follow on from the unbroken run join it, which is what the page's other actions read.
        val run = _detail.value.tracks.toMutableList()
        while (true) run += rows.remove(run.size) ?: break
        _jumpedRows.value = rows
        _detail.value = _detail.value.copy(tracks = run, loadedOffset = run.size)
    }

    private suspend fun rowsAt(session: Session, uri: String, window: PageWindow): List<TrackInfo> =
        if (uri.contains(":collection")) {
            Playlist(session).getPlaylist(LIKED_SONGS_PLAYLIST_ID, window.limit, window.offset).likedSongsRows()
        } else {
            playlistPage(session, spfyId(uri), window.limit, window.offset).tracks.map { it.toTrackInfo() }
        }

    fun loadMoreDetail() {
        val current = _detail.value
        if (_isLoadingMore.value) return
        if (current.totalCount in 0..current.tracks.size) return
        val uri = current.uri
        val generation = synchronized(openLock) { openGeneration }
        launchWithSessionLoading("loadMoreDetail", _isLoadingMore) { sess ->
            val offset = current.tracks.size

            // Applied to the page as it is when the answer lands: another page, or the same one opened
            // afresh, may be on screen by then, or a row may have been removed (#1184).
            fun grow(update: (DetailData) -> DetailData) = ifCurrent(generation) {
                _detail.update { live -> if (live.uri == uri) update(live) else live }
            }
            if (uri == "spotify:collection:tracks") {
                val info = Playlist(sess).getPlaylist(LIKED_SONGS_PLAYLIST_ID, DETAIL_PAGE_SIZE, offset)
                val more = info.likedSongsRows()
                grow { live ->
                    live.copy(tracks = live.tracks + more, totalCount = info.totalTracks, loadedOffset = live.tracks.size + more.size)
                }
            } else if (uri.startsWith("spotify:playlist:")) {
                val id = uri.removePrefix("spotify:playlist:")
                val info = playlistPage(sess, id, limit = DETAIL_PAGE_SIZE, offset = offset)
                val more = info.tracks.map { it.toTrackInfo() }
                grow { live ->
                    val newSize = live.tracks.size + more.size
                    // Server-reported totalTracks is unreliable (PlaylistMapper
                    // returns 0 when content.totalCount is missing). Use the
                    // page-shorter-than-limit signal as the authoritative
                    // "we're at the end" indicator instead.
                    val newTotalCount = when {
                        more.size < DETAIL_PAGE_SIZE -> newSize
                        info.totalTracks > 0 -> info.totalTracks
                        else -> -1
                    }
                    live.copy(tracks = live.tracks + more, totalCount = newTotalCount, loadedOffset = newSize)
                }
            } else if (uri.startsWith("spotify:album:")) {
                val id = uri.removePrefix("spotify:album:")
                val info = Album(sess).getAlbum(id, limit = 50, offset = offset)
                val more = info.tracks.map { it.toTrackInfo(info.coverArtUrl) }
                grow { live ->
                    live.copy(tracks = live.tracks + more, totalCount = info.totalTracks, loadedOffset = live.tracks.size + more.size)
                }
            } else if (uri.startsWith("spotify:show:")) {
                val id = uri.removePrefix("spotify:show:")
                val info = Podcast(sess, id).getPodcastInfo(limit = DETAIL_PAGE_SIZE, offset = offset)
                val more = info?.episodes?.map { it.toTrackInfo(current.name) } ?: emptyList()
                grow { live ->
                    val newSize = live.tracks.size + more.size
                    // A short page means we've hit the end; otherwise keep the server-reported total.
                    val newTotalCount = if (more.size < DETAIL_PAGE_SIZE) newSize else (info?.totalEpisodes ?: newSize)
                    live.copy(
                        tracks = live.tracks + more,
                        episodes = live.episodes + info?.episodes?.map { it.toShowEpisode() }.orEmpty(),
                        totalCount = newTotalCount,
                        loadedOffset = newSize
                    )
                }
            }
        }
    }

    private val _isLoadingAll = MutableStateFlow(false)

    /**
     * True while [loadAllTracks] is paging. Lives here rather than in the screen because the button is
     * inside a LazyColumn item, so `remember` state next to it is discarded the moment the header
     * scrolls out of view — which would drop the only guard against starting a second run.
     */
    val isLoadingAll: StateFlow<Boolean> = _isLoadingAll

    /**
     * Loads every remaining page of [forUri], then hands over its complete track list.
     *
     * For "download all", which otherwise covers whichever page happened to be scrolled into view.
     * Drives [loadMoreDetail] rather than repeating its per-type paging: it flips isLoadingMore
     * synchronously, so awaiting that going false is enough to sequence the pages.
     *
     * [forUri] is checked every round and before handing over. Paging a long playlist takes several
     * requests, and _detail is a single live slot — opening another album meanwhile would otherwise
     * page *that* one and hand its tracks to a caller that asked about the first.
     */
    fun loadAllTracks(forUri: String, onComplete: (List<TrackInfo>) -> Unit) {
        if (_isLoadingAll.value) return
        _isLoadingAll.value = true
        viewModelScope.launch {
            try {
                var more = true
                while (more) {
                    val current = _detail.value
                    val before = current.tracks.size
                    more = if (current.uri != forUri || current.totalCount in 0..before) {
                        false
                    } else {
                        if (_jumpedRows.value.isEmpty()) {
                            loadMoreDetail()
                            _isLoadingMore.first { !it }
                        } else {
                            // Rows the scrollbar already loaded are not asked for again.
                            loadVisibleRows(before, before)
                        }
                        // A page that added nothing is the end, or a failed request. Either way stop,
                        // rather than re-asking for the same offset until the list happens to grow.
                        _detail.value.tracks.size > before
                    }
                    // The web player has no download, so nothing there reads a whole list: one reader
                    // scrolling is the closest thing it sends, not one request right after another.
                    if (more) delay(LOAD_ALL_PAGE_PAUSE_MS)
                }
                val loaded = _detail.value
                if (loaded.uri == forUri) onComplete(loaded.tracks)
            } finally {
                _isLoadingAll.value = false
            }
        }
    }

    /**
     * One page of an entity's tracks, fetched without touching the open detail, for acting on
     * something straight from the feed.
     *
     * ponytail: one page, same as opening it would have loaded. A 700 track playlist hands over its
     * first 50; page it here if "add the whole thing to the queue" ever needs to mean all of it.
     */
    fun fetchTrackUris(uri: String, onReady: (List<String>) -> Unit) {
        launchWithSession("fetchTrackUris") { sess ->
            val id = spfyId(uri)
            val tracks = when {
                uri.contains(":collection") -> Playlist(sess).getPlaylistContents(LIKED_SONGS_PLAYLIST_ID).toLikedSongsDetail()
                uri.contains(":album:") -> Album(sess).getAlbum(id, limit = 50).toDetailData(id)
                else -> Playlist(sess).getPlaylistContents(id).toDetailData(id)
            }
            onReady(tracks.tracks.map { it.uri })
        }
    }

    fun checkDetailSaved(type: String, id: String) {
        launchWithSession("checkDetailSaved", onFailure = { detailSaved.value = false }) { sess ->
            detailSaved.value = when (type) {
                "album" -> Album(sess).isSaved(id)
                "artist" -> Artist(sess).isFollowing(id)
                // getPlaylist already returned it; asking again would be a second round trip.
                "playlist" -> _detail.value.savedInLibrary
                else -> false
            }
        }
    }

    fun toggleDetailSaved(type: String, id: String) {
        launchWithSession("toggleDetailSaved") { sess ->
            val currentlySaved = detailSaved.value
            when (type) {
                "album" -> if (currentlySaved) Album(sess).removeFromLibrary(id) else Album(sess).saveToLibrary(id)
                "artist" -> if (currentlySaved) Artist(sess).unfollow(id) else Artist(sess).follow(id)
                // Playlists live in the rootlist, not the generic library, so both sides need the username.
                "playlist" -> Playlist(sess).let {
                    if (currentlySaved) {
                        it.removeFromLibrary(id, SessionHolder.username)
                    } else {
                        it.saveToLibrary(id, SessionHolder.username)
                    }
                }
            }
            detailSaved.value = !currentlySaved
            if (type == "playlist") {
                _detail.value = _detail.value.copy(savedInLibrary = !currentlySaved)
            }
        }
    }

    /**
     * Remove [track] from the open playlist. Keyed on the item's `uid`, not its uri — a playlist may
     * hold the same song twice and only the tapped row should go. The row drops before the request
     * lands and comes back if it fails, which is the only feedback there is.
     */
    fun removeFromPlaylist(track: TrackInfo) {
        // Every row below it moves up one, so positions loaded further down no longer hold.
        _jumpedRows.value = emptyMap()
        val before = _detail.value
        val uid = track.uid ?: return
        val sess = SessionHolder.session ?: return
        if (!before.canEditPlaylistItems()) return
        val playlistId = before.uri.removePrefix("spotify:playlist:")
        val remaining = before.tracks.filterNot { it.uid == uid }
        if (remaining.size == before.tracks.size) return
        _detail.value = before.copy(
            tracks = remaining,
            totalCount = if (before.totalCount > 0) before.totalCount - 1 else before.totalCount,
            loadedOffset = remaining.size
        )
        launchWithSession(
            "removeFromPlaylist",
            // _detail is a single live slot; don't stomp a playlist the user has since opened.
            onFailure = { if (_detail.value.uri == before.uri) _detail.value = before },
        ) { session ->
            Playlist(session).removeFromPlaylist(playlistId, listOf(uid))
            // Our own write leaves the cached pages describing a playlist that no longer exists
            // in that shape, and the dealer does not necessarily tell us about our own change.
            SessionHolder.playlistStore?.invalidate(playlistId)
        }
    }

    /** Test seam: seed the open detail so the mutations on it can be exercised without a network load. */
    internal fun setDetailForTest(data: DetailData) {
        _detail.value = data
    }

    companion object {
        private const val DETAIL_PAGE_SIZE = 50
        private const val LOAD_ALL_PAGE_PAUSE_MS = 1_000L

        /** How far above the first visible row the web player starts its page, as measured: row 1000 asks from 972. */
        private const val ROWS_KEPT_ABOVE = 28
    }
}

/**
 * Process-scoped hop so [PlaybackViewModel]'s deep-link + playback-context code can open a detail
 * without a reference to the (screen-scoped) [DetailViewModel]. The live ViewModel registers itself
 * on construction; calls before one exists are dropped (in practice a screen — normally Home — is
 * always composed before a deep link is processed, so one is registered).
 */
object DetailRoutes {
    @Volatile private var target: DetailViewModel? = null

    fun register(vm: DetailViewModel) { target = vm }
    fun unregister(vm: DetailViewModel) { if (target === vm) target = null }

    fun openAlbum(id: String) { target?.openAlbum(id) }
    fun openArtist(id: String) { target?.openArtist(id) }
    fun openPlaylist(id: String) { target?.openPlaylist(id) }
    fun openShow(id: String, publisher: String? = null, imageUrl: String? = null) {
        target?.openShow(id, publisher, imageUrl)
    }
    fun openLikedSongs() { target?.openLikedSongs() }
    fun openAlbumForTrack(trackUri: String) { target?.openAlbumForTrack(trackUri) }
    fun openRadio(seedUri: String) { target?.openRadio(seedUri) }
    fun openArtistForTrack(trackUri: String) { target?.openArtistForTrack(trackUri) }
}
