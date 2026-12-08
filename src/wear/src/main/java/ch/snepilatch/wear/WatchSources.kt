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
import kotify.api.playerstatus.PlayerTrack
import kotify.cdn.CdnPlayback
import kotify.cdn.StreamInfo
import kotify.cdn.StreamResult
import java.util.Locale

/**
 * Where the watch's audio comes from: the DRM-free sources the phone offers, never Spfy's own
 * stream, resolved by title, artist and length the way the phone's AudioSourceResolver does.
 * Kotify still decides the track; only the audio comes from here.
 */
object WatchSources {
    private const val TAG = "WearSource"

    /** YouTube Music, the phone's default download source: light enough for a watch. */
    const val YTM = "ytm"

    /** Kotify's lossless chain in the phone's order (Qobuz, Tidal, Deezer): FLAC, heavier, so second. */
    const val LOSSLESS = "lossless"

    private const val YTM_PROVIDER = "YouTube Music"
    private const val HLS_DATA_URL = "data:application/x-mpegURL"
    private const val REGION_FALLBACK = "US"

    private val cdn = CdnPlayback()
    private val deezerProxy = DeezerDecryptProxy()

    /** The sources a track is tried on, in order. */
    val ORDER = listOf(YTM, LOSSLESS)

    /** A file [source]'s stream for [track], or null when it has none (logged). */
    suspend fun resolve(context: Context, track: PlayerTrack, source: String): StreamInfo? {
        val region = region(context)
        val result = when (source) {
            YTM -> youTubeMusic(track, region)
            LOSSLESS -> cdn.resolveTrack(track.name, artists(track), track.durationMs, region = region, preferredSource = source)
            else -> StreamResult.Failure("unknown source $source")
        }
        if (result is StreamResult.Failure) {
            LokiLogger.w(TAG, "${track.uri} miss on $source: ${result.message}")
            return null
        }
        val info = (result as StreamResult.Success).info
        LokiLogger.i(TAG, "${track.uri} -> ${info.provider} (${info.mimeType ?: "unknown mime"})")
        return info
    }

    /**
     * ArgonFetch first, as the phone's AudioSourceResolver does: googlevideo refuses the urls the
     * InnerTube player hands out (#1289). The direct InnerTube route stays as the fallback.
     */
    private suspend fun youTubeMusic(track: PlayerTrack, region: String): StreamResult {
        ArgonFetchSource.audio(track.uri)?.let { audio ->
            LokiLogger.i(TAG, "${track.uri} -> $YTM_PROVIDER via ArgonFetch (${audio.mimeType ?: "unknown mime"})")
            return StreamResult.Success(StreamInfo(audio.url, YTM_PROVIDER, audio.mimeType))
        }
        LokiLogger.i(TAG, "${track.uri}: ArgonFetch has nothing, trying InnerTube")
        return YouTubeMusicSource.resolve(track.name, track.artistName.orEmpty(), region, track.durationMs)
            ?.let { StreamResult.Success(StreamInfo(it.url, YTM_PROVIDER, it.mimeType, it.headers)) }
            ?: StreamResult.Failure("no YouTube Music match")
    }

    /** A plain ExoPlayer source for [info]: its headers on every request, a Deezer stream decrypted. */
    @OptIn(UnstableApi::class)
    fun mediaSource(context: Context, info: StreamInfo, item: MediaItem): MediaSource {
        val key = info.decryptionKey
        val url = if (key != null) deezerProxy.register(info.url, key, info.headers) else info.url
        val headers = if (key != null) emptyMap() else info.headers
        val forUrl = item.buildUpon().setUri(url)
        // Kotify's Tidal tracks are an HLS playlist inline as a data: url, with no extension to tell by.
        if (url.startsWith(HLS_DATA_URL, ignoreCase = true)) {
            return DefaultMediaSourceFactory(context).createMediaSource(forUrl.setMimeType(MimeTypes.APPLICATION_M3U8).build())
        }
        val http = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
        return ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context, http)).createMediaSource(forUrl.build())
    }

    private fun artists(track: PlayerTrack): String =
        track.artistNames.ifEmpty { listOfNotNull(track.artistName) }.joinToString(", ")

    /** The catalogue region, from the network, the SIM or the locale, as the phone's "nearest". */
    private fun region(context: Context): String {
        val tm = context.getSystemService(TelephonyManager::class.java)
        return listOf(tm?.networkCountryIso, tm?.simCountryIso, Locale.getDefault().country)
            .firstNotNullOfOrNull { it?.filter(Char::isLetter)?.take(2)?.takeIf { c -> c.length == 2 } }
            ?.uppercase(Locale.ROOT)
            ?: REGION_FALLBACK
    }
}
