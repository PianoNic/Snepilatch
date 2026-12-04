package ch.snepilatch.app.logic.download

import android.content.Context
import android.net.Uri
import ch.snepilatch.app.logic.shared.LokiLogger
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * Canvas clips kept with downloaded tracks, in app storage rather than the music folder, so a downloaded
 * song shows its canvas without fetching it again, offline included (#565).
 */
object CanvasStore {

    private const val TAG = "CanvasStore"
    private const val TRACK_PREFIX = "spotify:track:"

    private var dir: File? = null
    private val http = OkHttpClient()

    fun init(context: Context) {
        if (dir == null) dir = File(context.applicationContext.filesDir, "canvas")
    }

    private fun fileFor(trackUri: String): File? =
        dir?.takeIf { trackUri.startsWith(TRACK_PREFIX) }?.let { File(it, trackUri.removePrefix(TRACK_PREFIX) + ".mp4") }

    /** The kept clip as a playable uri, or null when this track has none on the phone. */
    fun localUri(trackUri: String): String? = fileFor(trackUri)?.takeIf { it.isFile }?.let { Uri.fromFile(it).toString() }

    /**
     * Keeps the clip at [url], which the playing [trackUri]'s canvas lookup returned. Only from that
     * lookup: the web player asks for a canvas only for the track that plays, never per download (#1194).
     */
    fun save(trackUri: String, url: String) {
        val target = fileFor(trackUri)?.takeUnless { it.isFile } ?: return
        try {
            http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                val body = response.body?.takeIf { response.isSuccessful } ?: return
                target.parentFile?.mkdirs()
                // Written aside and renamed, so a cut-off fetch never leaves a clip that plays half.
                val part = File(target.path + ".part")
                body.byteStream().use { input -> part.outputStream().use { input.copyTo(it) } }
                part.renameTo(target)
            }
            LokiLogger.i(TAG, "kept the canvas for $trackUri (${target.length() / 1024} KB)")
        } catch (e: Exception) {
            LokiLogger.d(TAG, "no canvas kept for $trackUri: ${e.message}")
        }
    }

    fun delete(trackUri: String) {
        fileFor(trackUri)?.delete()
    }
}
