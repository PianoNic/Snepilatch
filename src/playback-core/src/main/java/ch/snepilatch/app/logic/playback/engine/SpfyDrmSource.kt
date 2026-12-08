package ch.snepilatch.app.logic.playback.engine

import android.content.Context
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotify.cdn.SpfyPlayback

/**
 * Progressive Widevine source whose license goes through Kotify, on a CDM with the service
 * certificate set. With [psshBase64] (from Spfy's seektable) the PSSH is injected into the DRM
 * session: many Spfy files are cenc-encrypted but embed no Widevine pssh box, so ExoPlayer's
 * default in-file DRM throws MissingSchemeDataException and plays silent.
 */
@OptIn(UnstableApi::class)
fun spfyDrmSource(
    context: Context,
    playback: SpfyPlayback,
    item: MediaItem,
    certificate: ByteArray?,
    psshBase64: String?,
): MediaSource {
    val base = DefaultDrmSessionManager.Builder()
        .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID) { uuid -> widevineWithCertificate(uuid, certificate) }
        .setMultiSession(true)
        .build(KotifyDrmCallback(playback))
    val manager = psshBase64?.let { PsshInjectingDrmSessionManager(base, Base64.decode(it, Base64.DEFAULT)) } ?: base
    return ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context))
        .setDrmSessionManagerProvider { manager }
        .createMediaSource(item)
}
