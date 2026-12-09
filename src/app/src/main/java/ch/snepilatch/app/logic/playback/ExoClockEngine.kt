package ch.snepilatch.app.logic.playback

import androidx.media3.common.Player
import kotify.api.playerstatus.PlaybackEngine
import kotify.api.playerstatus.PlaybackEngineListener
import kotify.api.playerstatus.VirtualPlaybackEngine

/**
 * ExoPlayer's position, sampled on the main thread so Kotify can read it from its own thread (#713).
 *
 * The service records a sample on every play state change, seek and readiness change. Between
 * samples the position runs on from the last one while ExoPlayer plays. A stall stops ExoPlayer
 * playing, so the position stops with it, which a wall clock does not.
 */
object ExoClock {
    private class Sample(val positionMs: Long, val atMs: Long, val playing: Boolean)

    @Volatile private var sample = Sample(0, 0, playing = false)

    /** True once ExoPlayer is ready on the media it holds, false from the moment new media is set. */
    @Volatile var ready = false
        private set

    /** The length of the media ExoPlayer holds, 0 while unknown. */
    @Volatile var durationMs = 0L
        private set

    /** Counts [newMedia], so a reader can tell whether ExoPlayer has moved on since it last looked. */
    @Volatile var generation = 0
        private set

    fun now(): Long = System.nanoTime() / 1_000_000

    fun record(positionMs: Long, playing: Boolean, ready: Boolean, durationMs: Long = 0, at: Long = now()) {
        sample = Sample(positionMs, at, playing)
        if (durationMs > 0) this.durationMs = durationMs
        if (ready) this.ready = true
    }

    /** Hands ExoPlayer's position to Kotify's thread. Main thread, from the player's listener. */
    fun sample(player: Player) {
        val state = player.playbackState
        val ready = state == Player.STATE_READY || state == Player.STATE_ENDED
        record(player.currentPosition, player.isPlaying, ready, durationMs = player.duration)
    }

    /** New media (or none) is going in: the samples so far describe the old one. */
    fun newMedia() {
        generation++
        ready = false
        durationMs = 0
        sample = Sample(0, now(), playing = false)
    }

    fun positionMs(at: Long = now()): Long =
        sample.let { if (it.playing) it.positionMs + (at - it.atMs) else it.positionMs }
}

/**
 * The engine Kotify reports from: ExoPlayer's clock while ExoPlayer holds the track Kotify is on,
 * Kotify's own virtual clock otherwise (#713).
 *
 * The web player has one clock, the media element: its position is `currentTime` and the advance
 * comes from its `ended` event. Kotify's virtual clock ran on wall time from the moment it advanced,
 * so a rebuffer left it ahead of the audio, it ended the track, and the app replaced a still playing
 * stream. Now, while [exoHoldsTrack] says ExoPlayer plays Kotify's current track, the position is
 * ExoPlayer's and the clock may not end the track: the advance comes from [ended], called on
 * ExoPlayer's STATE_ENDED.
 *
 * Everything ExoPlayer does not play (the silent ad clip, the gap while a track loads, a jam
 * listen-along, the offline engine) keeps the virtual clock exactly as before. The app drives
 * ExoPlayer itself, so play, pause, seek and load only move the virtual clock, which is re-anchored
 * to ExoPlayer on every read and tick so a hand-back to it does not jump.
 *
 * Kotify calls everything but [ended] from its one playback thread.
 */
class ExoClockEngine(
    private val exoHoldsTrack: () -> Boolean,
    private val clock: VirtualPlaybackEngine = VirtualPlaybackEngine(),
) : PlaybackEngine {
    @Volatile private var listener: PlaybackEngineListener? = null

    @Volatile private var durationMs = 0L

    // Set by an end ExoPlayer reported, until Kotify loads the next track. The virtual clock behind it
    // may stand past the end, and must not report a second end before the advance it started lands.
    @Volatile private var endReported = false

    // The ExoClock generation that still holds the previous track, from a load until ExoPlayer takes new
    // media (#1299). Kotify loads the next track before the app has moved off the old one, so for a
    // moment exoHoldsTrack still answers for the old media: its end position, read against the new
    // track's shorter length, ended the new track at once and skipped it.
    @Volatile private var staleGeneration: Int? = null

    private fun exoIsThisTrack(): Boolean {
        val stale = staleGeneration ?: return true
        if (ExoClock.generation == stale) return false
        staleGeneration = null
        return true
    }

    private fun exoClocksThisTrack(): Boolean = ExoClock.ready && exoHoldsTrack() && exoIsThisTrack()

    private fun exoPosition(): Long? {
        if (!exoClocksThisTrack()) return null
        val position = ExoClock.positionMs()
        return if (durationMs > 0) position.coerceIn(0, durationMs) else position.coerceAtLeast(0)
    }

    override val positionMs: Long
        get() = exoPosition()?.also { clock.seek(it) } ?: clock.positionMs

    override val isPlaying: Boolean get() = clock.isPlaying

    override fun load(durationMs: Long, startPositionMs: Long, autoplay: Boolean) {
        this.durationMs = durationMs
        endReported = false
        // ExoPlayer holding media of another length holds another track. The same length is the track
        // ExoPlayer already loaded (a warm start), whose clock stays trusted.
        val held = ExoClock.durationMs
        staleGeneration = ExoClock.generation.takeIf { held > 0 && kotlin.math.abs(held - durationMs) > CLIP_MARGIN_MS }
        clock.load(durationMs, startPositionMs, autoplay)
    }

    override fun play() = clock.play()

    override fun pause() = clock.pause()

    override fun seek(positionMs: Long) = clock.seek(positionMs)

    override fun setListener(listener: PlaybackEngineListener?) {
        this.listener = listener
        clock.setListener(listener)
    }

    override fun tick() {
        if (endReported) return
        val exo = exoPosition()
        when {
            exo == null -> clock.tick()
            // A clip end (playback_offsets.end) stops the track before the media does: the web player's
            // stopPosition. Kotify loads the clip end as the duration; ExoPlayer still holds the whole file.
            endsBeforeTheMedia() && exo >= durationMs -> reportEnd()
            else -> clock.seek(exo)
        }
    }

    private fun endsBeforeTheMedia(): Boolean = durationMs > 0 && durationMs < ExoClock.durationMs - CLIP_MARGIN_MS

    private fun reportEnd() {
        endReported = true
        listener?.onEnded()
    }

    override fun release() {
        listener = null
        clock.release()
    }

    /**
     * ExoPlayer finished the track. True when it was Kotify's track, which then advances, as the web
     * player does on its media element's `ended`. False leaves the end to the caller.
     */
    fun ended(): Boolean {
        if (!exoClocksThisTrack() || endReported) return false
        reportEnd()
        return true
    }

    private companion object {
        // Metadata and file lengths differ by rounding; only a duration this much shorter than the
        // file is a clip end. A normal track ends on ExoPlayer's STATE_ENDED.
        const val CLIP_MARGIN_MS = 1_000L
    }
}
