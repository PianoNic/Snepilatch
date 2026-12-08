package ch.snepilatch.wear

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import ch.snepilatch.app.logic.playback.DeezerBlockCipher
import ch.snepilatch.app.logic.shared.LokiLogger
import kotify.cdn.StreamInfo
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches the tracks of the kept lists that are not on the watch yet, one after the other, from the
 * same sources the watch streams from (YouTube Music through ArgonFetch first, then the lossless
 * chain). WorkManager runs it only on the network [WatchDownloads.schedule] allows.
 */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        WatchDownloads.init(applicationContext)
        val missing = WatchDownloads.missing()
        LokiLogger.i(TAG, "Downloading ${missing.size} track(s)")
        var failedOnNetwork = false
        for (ref in missing) {
            if (isStopped) return Result.retry()
            try {
                download(ref)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                LokiLogger.w(TAG, "${ref.uri}: download interrupted (${e.message}), retrying later")
                failedOnNetwork = true
                break
            }
        }
        return if (failedOnNetwork) Result.retry() else Result.success()
    }

    private suspend fun download(ref: TrackRef) {
        // Straight from the sources, not through the playback lookahead's cache.
        val info = WatchSources.ORDER.firstNotNullOfOrNull { source -> WatchSources.resolve(applicationContext, ref, source) }
        if (info == null || WatchSources.isHlsPlaylist(info)) {
            LokiLogger.w(TAG, "${ref.uri}: no downloadable source, skipped")
            return
        }
        val target = WatchDownloads.fileFor(ref.uri, info.mimeType)
        val part = File(target.parentFile, target.name + ".part")
        fetch(info, part)
        if (!part.renameTo(target)) throw IOException("could not finish ${target.name}")
        WatchDownloads.put(ref.uri, target, info.mimeType)
        LokiLogger.i(TAG, "${ref.uri} -> ${info.provider} (${info.mimeType ?: "unknown mime"}, ${target.length()} bytes)")
    }

    private fun fetch(info: StreamInfo, target: File) {
        val connection = URL(info.url).openConnection() as HttpURLConnection
        try {
            info.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            connection.instanceFollowRedirects = true
            if (connection.responseCode !in HTTP_OK_RANGE) throw IOException("HTTP ${connection.responseCode}")
            connection.inputStream.use { input ->
                target.outputStream().use { sink ->
                    val key = info.decryptionKey
                    // Deezer serves Blowfish-encrypted blocks, decrypted the way the phone's downloader does.
                    if (key != null) DeezerBlockCipher.decryptInto(sink, input, DeezerBlockCipher.hexToBytes(key)) else input.copyTo(sink)
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val TAG = "WearDownload"
        val HTTP_OK_RANGE = 200..299
    }
}
