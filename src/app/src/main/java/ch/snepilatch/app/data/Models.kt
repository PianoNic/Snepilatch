package ch.snepilatch.app.data

import androidx.compose.ui.graphics.Color
import ch.snepilatch.app.ui.theme.SnepilatchBlack
import ch.snepilatch.app.ui.theme.SnepilatchGray
import ch.snepilatch.app.ui.theme.SnepilatchLightGray

enum class Screen {
    LOGIN, HOME, SEARCH, LIBRARY, NOW_PLAYING, PLAYLIST_DETAIL, ALBUM_DETAIL,
    ARTIST_DETAIL, SHOW_DETAIL, ACCOUNT, INTERFACE, LYRICS, EQUALIZER, DOWNLOADS, FRIEND_ACTIVITY, WHATS_NEW, LOCAL_FILES
}

data class TrackInfo(
    val uri: String,
    val name: String,
    val artist: String,
    val albumArt: String?,
    val durationMs: Long = 0,
    val albumName: String? = null,
    val uid: String? = null,
    /** Queue identity: uid plus the repeat iteration, since uid alone recurs on the next pass. */
    val qid: String? = null,
    /**
     * Position in the server's unfiltered `next_tracks`. The queue we display hides the delimiter
     * and anything flagged, so a row's position on screen is not the index a queue write wants.
     */
    val queueIndex: Int? = null,
    /** A smart shuffle recommendation the server slid into the queue, not something from the context. */
    val isRecommended: Boolean = false,
    /** Autoplay picked it after the list ran out, so the player says what it is based on (#907). */
    val isAutoplay: Boolean = false,
    /** False for a track the service says cannot be played here; its row is greyed out (#908). */
    val isPlayable: Boolean = true,
)

/**
 * An ad break being skipped: [count] ads so far, the current one's silent clip [clipMs] long, and the
 * song that played [before] it, which the player keeps showing (the state can name the next song while
 * the ads still run). [backward] when going back reached it, which mirrors the covers. Count 0 outside a break.
 */
data class AdBreak(val count: Int = 0, val clipMs: Long = 0L, val before: TrackInfo? = null, val backward: Boolean = false)

data class PlaybackUiState(
    val track: TrackInfo? = null,
    val isPlaying: Boolean = false,
    val isPaused: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val isShuffling: Boolean = false,
    /** "off", "on" or "smart"; isShuffling is the same fact as a flag. */
    val shuffleMode: String = "off",
    val repeatMode: String = "off",
    // The server's toggling restrictions; a disallowed control is greyed, as on the web player.
    val canToggleShuffle: Boolean = true,
    /** Smart shuffle may be offered: the state allows the mode and the context is eligible for it. */
    val canSmartShuffle: Boolean = false,
    val canToggleRepeatContext: Boolean = true,
    val canToggleRepeatTrack: Boolean = true,
    val volume: Double = 0.5,
    // True while an ad is being skipped: a local silent clip plays for ~1s and the UI shows a
    // "Skipping ad…" placeholder instead of track metadata. Cleared when the next real track loads.
    val isAd: Boolean = false
)

data class LibraryItem(
    val uri: String,
    val name: String,
    val imageUrl: String?,
    val type: String,
    val owner: String? = null,
    /** Folders only: how many playlists and sub-folders it holds. */
    val itemCount: Int? = null
)

data class DetailData(
    val name: String = "",
    val imageUrl: String? = null,
    val description: String? = null,
    val tracks: List<TrackInfo> = emptyList(),
    val uri: String = "",
    val type: String = "",
    val totalCount: Int = -1,
    val loadedOffset: Int = 0,
    // Album-specific
    val artistName: String? = null,
    val artistUri: String? = null,
    val albumType: String? = null,
    val releaseDate: String? = null,
    val copyright: String? = null,
    val moreByArtist: List<RelatedAlbum> = emptyList(),
    // Playlist-specific. Ownership checks use [ownerUri] (`spotify:user:<username>`); [ownerName] is
    // a display name and can't be matched against an account.
    val ownerName: String? = null,
    val ownerUri: String? = null,
    /** Whether the signed-in user may add or remove this playlist's items, owner or collaborator. */
    val canEditItems: Boolean = false,
    val followers: Long? = null,
    val savedInLibrary: Boolean = false,
    // Artist-specific
    val monthlyListeners: Long? = null,
    val biography: String? = null,
    val popularReleases: List<RelatedAlbum> = emptyList(),
    val relatedArtists: List<RelatedArtist> = emptyList(),
    val topTrackPlaycounts: List<String> = emptyList(),
    // Show-specific (podcast). Episodes are carried in [tracks] as episode-URI TrackInfos, and their
    // row details in [episodes], index for index.
    val publisher: String? = null,
    val show: ShowHeader? = null,
    val episodes: List<ShowEpisode> = emptyList(),
)

/** What the web player's show page shows above the episodes. */
data class ShowHeader(
    val about: String,
    /** Average stars, null when the show hides it. */
    val averageRating: Double?,
    val totalRatings: Int,
    val isFollowed: Boolean,
    /** "SEQUENTIAL" shows list oldest first by default, every other one newest first. */
    val consumptionOrder: String?,
    val shareUrl: String?,
)

/** An episode row of the show page, beside the [TrackInfo] that plays it. */
data class ShowEpisode(
    val uri: String,
    val description: String,
    /** ISO-8601, as the service sends it. */
    val releaseDate: String?,
    val resumePositionMs: Long,
    val isPlayed: Boolean,
    val isExplicit: Boolean,
)

/**
 * True when a track may be taken out of this list. Not the same as owning it: a collaborative
 * playlist someone else owns is editable too, which is what the service reports and what the web
 * player gates its remove action on (#853).
 */
fun DetailData.canEditPlaylistItems(): Boolean = type == "playlist" && canEditItems

data class RelatedArtist(
    val uri: String,
    val name: String,
    val imageUrl: String?
)

data class RelatedAlbum(
    val uri: String,
    val name: String,
    val imageUrl: String?,
    val year: String?,
    val albumType: String?
)

data class AccountInfo(
    val username: String = "",
    val displayName: String = "",
    val isPremium: Boolean = false,
    val profileImageUrl: String? = null,
    val userId: String = "",
    val followers: Int = 0,
    val following: Int = 0,
    val playlistCount: Int = 0
)

data class ThemeColors(
    val primary: Color = SnepilatchLightGray,
    val primaryDark: Color = Color(0xFF808080),
    val surface: Color = SnepilatchGray,
    val gradientTop: Color = SnepilatchGray,
    val gradientBottom: Color = SnepilatchBlack
)
