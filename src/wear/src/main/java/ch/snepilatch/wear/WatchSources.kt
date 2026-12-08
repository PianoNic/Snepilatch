package ch.snepilatch.wear

import android.content.Context
import android.telephony.TelephonyManager
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import ch.snepilatch.app.logic.download.ArgonFetchSource
import ch.snepilatch.app.logic.playback.DeezerDecryptProxy
import ch.snepilatch.app.logic.playback.YouTubeMusicSource
import ch.snepilatch.app.logic.shared.LokiLogger
import kotify.cdn.CdnPlayback
import kotify.cdn.StreamInfo
import kotify.cdn.StreamResult
import kotlinx.coroutines.CancellationException
import java.util.Locale

/**
 * Where the watch's audio comes from: a downloaded copy, else the DRM-free sources the phone offers,
 * never Spfy's own stream, resolved by title, artist and length the way the phone's
 * AudioSourceResolver does. Kotify still decides the track; only the audio comes from here.
 */
object WatchSources {
    private const val TAG = "WearSource"

    /** A copy downloaded to the watch, played from disk. */
    const val DOWNLOADED = "downloaded"

    /** YouTube Music, the phone's default download source: light enough for a watch. */
    const val YTM = "ytm"

    /** Kotify's lossless chain in the phone's order (Qobuz, Tidal, Deezer): FLAC, heavier, so second. */
    const val LOSSLESS = "lossless"

    const val YTM_PROVIDER = "YouTube Music"
    const val DOWNLOADED_PROVIDER = "Downloaded"
    private const val HLS_DATA_URL = "data:application/x-mpegURL"
    private const val REGION_FALLBACK = "US"

    // AAC decodes in hardware on a watch; Opus in WebM goes to the software codec and costs CPU and heat.
    const val PREFERRED_MIME = "audio/mp4"

    // The playing track and the next three; a resolved url stays valid for about an hour.
    private const val CACHED = 4
    private const val CACHE_MAX_AGE_MS = 45 * 60 * 1000L

    private val cdn = CdnPlayback()
    private val deezerProxy = DeezerDecryptProxy()
    private val cache = StreamCache<Resolved>(CACHED, CACHE_MAX_AGE_MS) { System.currentTimeMillis() }

    /** A track's stream and the source it came from. */
    data class Resolved(val info: StreamInfo, val source: String)

    /** The network sources a track is tried on, in order. */
    val ORDER = listOf(YTM, LOSSLESS)

    /** The whole chain for a track: its downloaded copy first when there is one. */
    fun chain(downloaded: Boolean): List<String> = if (downloaded) listOf(DOWNLOADED) + ORDER else ORDER

    /**
     * [ref] from the first of [sources] that has it, a fresh cached lookup counting as that lookup.
     * Null when none has it.
     */
    suspend fun resolveFirst(context: Context, ref: TrackRef, sources: List<String>): Resolved? {
        cache.get(ref.uri)?.takeIf { it.source in sources }?.let {
            LokiLogger.i(TAG, "${ref.uri} -> ${it.info.provider} (cached)")
            return it
        }
        for (source in sources) {
            val info = try {
                resolve(context, ref, source)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LokiLogger.w(TAG, "${ref.uri} miss on $source: ${e.message}")
                null
            } ?: continue
            return Resolved(info, source).also { if (source != DOWNLOADED) cache.put(ref.uri, it) }
        }
        return null
    }

    fun isCached(uri: String) = cache.contains(uri)

    /** A stream that failed to play is not offered again. */
    fun forget(uri: String) = cache.remove(uri)

    /** A [source]'s stream for [ref], or null when it has none (logged). */
    suspend fun resolve(context: Context, ref: TrackRef, source: String): StreamInfo? {
        val region = region(context)
        val result = when (source) {
            DOWNLOADED -> WatchDownloads.local(ref.uri)
                ?.let { StreamResult.Success(StreamInfo(it.file.toURI().toString(), DOWNLOADED_PROVIDER, it.mimeType)) }
                ?: StreamResult.Failure("not downloaded")
            YTM -> youTubeMusic(ref, region)
            LOSSLESS -> cdn.resolveTrack(ref.title, ref.artists, ref.durationMs, region = region, preferredSource = source)
            else -> StreamResult.Failure("unknown source $source")
        }
        if (result is StreamResult.Failure) {
            LokiLogger.w(TAG, "${ref.uri} miss on $source: ${result.message}")
            return null
        }
        val info = (result as StreamResult.Success).info
        LokiLogger.i(TAG, "${ref.uri} -> ${info.provider} (${info.mimeType ?: "unknown mime"})")
        return info
    }

    /**
     * ArgonFetch first, as the phone's AudioSourceResolver does: googlevideo refuses the urls the
     * InnerTube player hands out (#1289). The direct InnerTube route stays as the fallback.
     */
    private suspend fun youTubeMusic(ref: TrackRef, region: String): StreamResult {
        ArgonFetchSource.audio(ref.uri, PREFERRED_MIME)?.let { audio ->
            LokiLogger.i(TAG, "${ref.uri} -> $YTM_PROVIDER via ArgonFetch (${audio.mimeType ?: "unknown mime"})")
            return StreamResult.Success(StreamInfo(audio.url, YTM_PROVIDER, audio.mimeType))
        }
        LokiLogger.i(TAG, "${ref.uri}: ArgonFetch has nothing, trying InnerTube")
        return YouTubeMusicSource.resolve(ref.title, ref.artist.orEmpty(), region, ref.durationMs, PREFERRED_MIME)
            ?.let { StreamResult.Success(StreamInfo(it.url, YTM_PROVIDER, it.mimeType, it.headers)) }
            ?: StreamResult.Failure("no YouTube Music match")
    }

    /** True for a stream Kotify hands as an inline HLS playlist (Tidal), which cannot be saved as one file. */
    fun isHlsPlaylist(info: StreamInfo) = info.url.startsWith(HLS_DATA_URL, ignoreCase = true)

    /** A plain ExoPlayer source for [info]: its headers on every request, a Deezer stream decrypted. */
    @OptIn(UnstableApi::class)
    fun mediaSource(context: Context, info: StreamInfo, item: MediaItem): MediaSource {
        val key = info.decryptionKey
        val url = if (key != null) deezerProxy.register(info.url, key, info.headers) else info.url
        val headers = if (key != null) emptyMap() else info.headers
        val forUrl = item.buildUpon().setUri(url)
        // Kotify's Tidal tracks are an HLS playlist inline as a data: url, with no extension to tell by.
        if (isHlsPlaylist(info)) {
            return DefaultMediaSourceFactory(context).createMediaSource(forUrl.setMimeType(MimeTypes.APPLICATION_M3U8).build())
        }
        val http = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
        return ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context, http)).createMediaSource(forUrl.build())
    }

    /** The catalogue region, from the network, the SIM or the locale, as the phone's "nearest". */
    fun region(context: Context): String {
        val tm = context.getSystemService(TelephonyManager::class.java)
        return listOf(tm?.networkCountryIso, tm?.simCountryIso, Locale.getDefault().country)
            .firstNotNullOfOrNull { it?.filter(Char::isLetter)?.take(2)?.takeIf { c -> c.length == 2 } }
            ?.uppercase(Locale.ROOT)
            ?: REGION_FALLBACK
    }
}
