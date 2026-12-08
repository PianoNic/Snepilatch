package ch.snepilatch.wear

import kotify.api.playerstatus.PlayerTrack
import kotify.api.playerstatus.QueueTrack

/** A track as the watch needs it to find and show its audio, from Connect, a list or a download. */
data class TrackRef(
    val uri: String,
    val title: String,
    /** The primary artist, what a YouTube Music search matches on. */
    val artist: String?,
    /** Every artist, comma separated, what the lossless chain matches on. */
    val artists: String,
    val durationMs: Long,
    val imageUrl: String?,
)

private const val IMAGE_URI_PREFIX = "spotify:image:"
private const val TRACK_URI_PREFIX = "spotify:track:"
private const val EPISODE_URI_PREFIX = "spotify:episode:"

/** Cluster artwork comes as an image uri; Coil and the media session need the CDN url. */
fun artUrl(raw: String?): String? = when {
    raw.isNullOrBlank() -> null
    raw.startsWith(IMAGE_URI_PREFIX) -> "https://i.scdn.co/image/" + raw.removePrefix(IMAGE_URI_PREFIX)
    else -> raw
}

fun PlayerTrack.toRef() = TrackRef(
    uri = uri,
    title = name,
    artist = artistName,
    artists = artistNames.ifEmpty { listOfNotNull(artistName) }.joinToString(", "),
    durationMs = durationMs,
    imageUrl = artUrl(imageLargeUrl ?: imageUrl),
)

fun QueueTrack.toRef() = TrackRef(
    uri = uri,
    title = name ?: uri,
    artist = artistName,
    artists = artistName.orEmpty(),
    durationMs = durationMs,
    imageUrl = artUrl(imageUrl),
)

/** Real tracks and episodes only: the queue also carries ads and delimiters. */
fun isPlayableUri(uri: String) = uri.startsWith(TRACK_URI_PREFIX) || uri.startsWith(EPISODE_URI_PREFIX)

/**
 * The tracks to look up ahead of [next], the queue after the playing one: the first [count] real
 * ones. None under repeat track, where the same track plays again.
 */
internal fun aheadOf(next: List<TrackRef>, repeat: String, count: Int): List<TrackRef> =
    if (repeat == "track") emptyList() else next.filter { isPlayableUri(it.uri) }.take(count)

/**
 * The resolved streams of the next few tracks, so a skip to one of them, or the gapless step into
 * the next, needs no new lookup. Entries older than [maxAgeMs] are dropped: a resolved url expires.
 */
class StreamCache<T>(private val capacity: Int, private val maxAgeMs: Long, private val now: () -> Long) {
    private class Entry<T>(val value: T, val at: Long)

    private val entries = LinkedHashMap<String, Entry<T>>()

    @Synchronized
    fun get(key: String): T? {
        val entry = entries[key] ?: return null
        if (now() - entry.at > maxAgeMs) {
            entries.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    fun put(key: String, value: T) {
        entries.remove(key)
        entries[key] = Entry(value, now())
        while (entries.size > capacity) entries.remove(entries.keys.first())
    }

    @Synchronized
    fun remove(key: String) {
        entries.remove(key)
    }

    @Synchronized
    fun contains(key: String): Boolean = get(key) != null
}
