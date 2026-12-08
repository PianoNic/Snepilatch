package ch.snepilatch.wear

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import ch.snepilatch.app.logic.shared.LokiLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Downloads kept on the watch itself, for listening without the phone or a network: whole lists
 * (Liked Songs, a playlist, an album), fetched by [DownloadWorker] from the same sources the watch
 * streams from, into app-private storage. The index is a JSON file next to the audio.
 */
object WatchDownloads {
    private const val TAG = "WearDownload"
    private const val DIR = "downloads"
    private const val INDEX = "index.json"
    private const val WORK = "watch-downloads"
    private const val PREFS = "watch_downloads"
    private const val KEY_ANY_NETWORK = "any_network"

    /** A list the user chose to keep, and how far its download got. */
    data class Collection(val uri: String, val name: String, val imageUrl: String?, val tracks: List<TrackRef>)

    /** A downloaded track's file. */
    data class Local(val file: File, val mimeType: String?)

    private class Saved(val fileName: String, val mimeType: String?, val bytes: Long)

    private lateinit var dir: File
    private lateinit var appContext: Context

    private val collectionsFlow = MutableStateFlow<List<Collection>>(emptyList())
    val collections: StateFlow<List<Collection>> = collectionsFlow

    // Downloaded tracks by uri; a track in two lists is kept once.
    private val saved = mutableMapOf<String, Saved>()

    private val savedCountFlow = MutableStateFlow(0)

    /** How many tracks are on the watch, for the screens that show progress. */
    val savedCount: StateFlow<Int> = savedCountFlow

    @Synchronized
    fun init(context: Context) {
        if (::dir.isInitialized) return
        appContext = context.applicationContext
        dir = File(appContext.filesDir, DIR).apply { mkdirs() }
        load()
    }

    @Synchronized
    fun local(uri: String): Local? {
        if (!::dir.isInitialized) return null
        val s = saved[uri] ?: return null
        return File(dir, s.fileName).takeIf { it.isFile }?.let { Local(it, s.mimeType) }
    }

    fun isKept(listUri: String) = collectionsFlow.value.any { it.uri == listUri }

    /** How many of [list]'s tracks are on the watch. */
    @Synchronized
    fun downloadedOf(list: Collection): Int = list.tracks.count { saved.containsKey(it.uri) }

    /** Whether downloads may use a metered network (mobile data); off by default. */
    var anyNetwork: Boolean
        get() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ANY_NETWORK, false)
        set(value) {
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ANY_NETWORK, value).apply()
            schedule()
        }

    /** Keeps [list] with [tracks] on the watch, and starts fetching what is missing. */
    @Synchronized
    fun keep(list: WatchLibrary.Row, tracks: List<TrackRef>) {
        val kept = Collection(list.uri, list.title, list.imageUrl, tracks)
        collectionsFlow.value = collectionsFlow.value.filterNot { it.uri == list.uri } + kept
        save()
        LokiLogger.i(TAG, "Keeping ${list.uri} (${tracks.size} tracks)")
        schedule()
    }

    /** Removes [listUri] and every file no other kept list needs. */
    @Synchronized
    fun remove(listUri: String) {
        val remaining = collectionsFlow.value.filterNot { it.uri == listUri }
        val needed = remaining.flatMap { c -> c.tracks.map { it.uri } }.toSet()
        saved.keys.filterNot { it in needed }.forEach { uri ->
            saved.remove(uri)?.let { File(dir, it.fileName).delete() }
        }
        collectionsFlow.value = remaining
        savedCountFlow.value = saved.size
        save()
        LokiLogger.i(TAG, "Removed $listUri, ${saved.size} tracks left on the watch")
    }

    /** Tracks of kept lists not on the watch yet, for the worker. */
    @Synchronized
    fun missing(): List<TrackRef> = collectionsFlow.value
        .flatMap { it.tracks }
        .distinctBy { it.uri }
        .filterNot { saved.containsKey(it.uri) }

    /** A file the worker finished for [uri]. */
    @Synchronized
    fun put(uri: String, file: File, mimeType: String?) {
        saved[uri] = Saved(file.name, mimeType, file.length())
        savedCountFlow.value = saved.size
        save()
    }

    fun fileFor(uri: String, mimeType: String?): File = File(dir, uri.substringAfterLast(':') + "." + extensionFor(mimeType))

    /** Bytes the downloads take, and bytes still free on the watch. */
    @Synchronized
    fun usage(): Pair<Long, Long> = saved.values.sumOf { it.bytes } to dir.usableSpace

    /** Starts the worker when anything is missing: on unmetered Wi-Fi unless [anyNetwork]. */
    fun schedule() {
        if (missing().isEmpty()) return
        val network = if (anyNetwork) NetworkType.CONNECTED else NetworkType.UNMETERED
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).setRequiresStorageNotLow(true).build())
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, request)
        LokiLogger.i(TAG, "Download work scheduled (${missing().size} tracks, network=$network)")
    }

    private fun load() {
        val file = File(dir, INDEX)
        if (!file.isFile) return
        runCatching {
            val root = JSONObject(file.readText())
            val lists = root.optJSONArray("collections") ?: JSONArray()
            collectionsFlow.value = (0 until lists.length()).map { i -> collectionFrom(lists.getJSONObject(i)) }
            val files = root.optJSONObject("saved") ?: JSONObject()
            files.keys().forEach { uri ->
                val s = files.getJSONObject(uri)
                saved[uri] = Saved(s.getString("file"), s.optString("mime").ifBlank { null }, s.optLong("bytes"))
            }
            savedCountFlow.value = saved.size
        }.onFailure { LokiLogger.e(TAG, "Download index unreadable: ${it.message}") }
    }

    private fun save() {
        val lists = JSONArray()
        collectionsFlow.value.forEach { lists.put(collectionJson(it)) }
        val files = JSONObject()
        saved.forEach { (uri, s) -> files.put(uri, JSONObject().put("file", s.fileName).put("mime", s.mimeType ?: "").put("bytes", s.bytes)) }
        File(dir, INDEX).writeText(JSONObject().put("collections", lists).put("saved", files).toString())
    }

    private fun collectionJson(c: Collection): JSONObject {
        val tracks = JSONArray()
        c.tracks.forEach { t ->
            tracks.put(
                JSONObject().put("uri", t.uri).put("title", t.title).put("artist", t.artist ?: "")
                    .put("artists", t.artists).put("durationMs", t.durationMs).put("image", t.imageUrl ?: "")
            )
        }
        return JSONObject().put("uri", c.uri).put("name", c.name).put("image", c.imageUrl ?: "").put("tracks", tracks)
    }

    private fun collectionFrom(o: JSONObject): Collection {
        val tracks = o.getJSONArray("tracks")
        return Collection(
            uri = o.getString("uri"),
            name = o.getString("name"),
            imageUrl = o.optString("image").ifBlank { null },
            tracks = (0 until tracks.length()).map { i ->
                val t = tracks.getJSONObject(i)
                TrackRef(
                    uri = t.getString("uri"),
                    title = t.getString("title"),
                    artist = t.optString("artist").ifBlank { null },
                    artists = t.optString("artists"),
                    durationMs = t.optLong("durationMs"),
                    imageUrl = t.optString("image").ifBlank { null },
                )
            },
        )
    }
}

/** The file extension for a downloaded stream's mime type. */
internal fun extensionFor(mimeType: String?): String = when {
    mimeType == null -> "bin"
    mimeType.contains("mp4") || mimeType.contains("m4a") || mimeType.contains("aac") -> "m4a"
    mimeType.contains("webm") -> "webm"
    mimeType.contains("flac") -> "flac"
    mimeType.contains("mpeg") || mimeType.contains("mp3") -> "mp3"
    mimeType.contains("ogg") || mimeType.contains("opus") -> "ogg"
    else -> "bin"
}
