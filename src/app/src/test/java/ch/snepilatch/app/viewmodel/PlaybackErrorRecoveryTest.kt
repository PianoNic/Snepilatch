package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.playback.AudioSourceResolver
import ch.snepilatch.app.logic.shared.SessionHolder
import ch.snepilatch.app.logic.playback.engine.SpfyCdnResolver
import ch.snepilatch.app.logic.playback.engine.SpfyStream
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import kotify.api.playerconnect.PlayerConnect
import kotify.api.playerstatus.DevicesInfo
import kotify.api.playerstatus.PlayerStateData
import kotify.api.playerstatus.PlayerTrack
import kotify.api.playerstatus.TrackChangeEvent
import kotify.api.playerstatus.TrackChangeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * A transient ExoPlayer/DRM error (e.g. `ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED` — a throttled
 * Widevine license) must NOT leave playback silent until the user taps play. The recovery re-resolves
 * the SAME track and reloads it at its last position; it only hands back to Spfy once the retry
 * budget is spent. Regression guard for the "music stopped once and didn't continue" bug.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackErrorRecoveryTest {

    private val rig = PlaybackTestRig()

    @Before
    fun setUp() { rig.install() }

    @After
    fun tearDown() {
        SessionHolder.cdnResolver = null
        SessionHolder.player = null
        rig.uninstall()
    }

    @Test
    fun transientError_reResolvesAndReloadsSameTrack_notSilent() = runBlocking {
        val resolver = mockk<SpfyCdnResolver>(relaxed = true)
        coEvery { resolver.resolveMediaEntries("spotify:track:test") } returns listOf("fileXYZ" to "10")
        coEvery { resolver.resolveForFileId(eq("fileXYZ"), any()) } returns SpfyStream(
            cdnUrl = "https://cdn.example/audio",
            mirrorCount = 3,
            pssh = null,
        )
        SessionHolder.cdnResolver = resolver
        rig.seedStreaming(positionMs = 42_000L) // track uri = spotify:track:test

        rig.vm.recoverFromPlaybackError("spotify:track:test", 42_000L)

        // The failed track was re-resolved on a rotated mirror and reloaded — not paused into silence.
        coVerify(exactly = 1) { resolver.resolveForFileId(eq("fileXYZ"), any()) }
        verify {
            rig.service.playDrmUrl(
                "https://cdn.example/audio", null,
                any(), any(), any(), startPlaying = true, startPositionMs = 42_000L, pssh = null
            )
        }
    }

    @Test
    fun errorWhilePaused_reloadsPaused() = runBlocking {
        // #1151: a recovery for a paused track, or one paused while it ran, started the music.
        val resolver = mockk<SpfyCdnResolver>(relaxed = true)
        coEvery { resolver.resolveMediaEntries("spotify:track:test") } returns listOf("fileXYZ" to "10")
        coEvery { resolver.resolveForFileId(eq("fileXYZ"), any()) } returns SpfyStream(
            cdnUrl = "https://cdn.example/audio",
            mirrorCount = 3,
            pssh = null,
        )
        SessionHolder.cdnResolver = resolver
        rig.seedStreaming(positionMs = 42_000L, isPaused = true)

        rig.vm.recoverFromPlaybackError("spotify:track:test", 42_000L)

        verify {
            rig.service.playDrmUrl(
                "https://cdn.example/audio", null,
                any(), any(), any(), startPlaying = false, startPositionMs = 42_000L, pssh = null
            )
        }
    }

    @Test
    fun sameTrackReadyBetweenFailures_stillEscalatesMirrorsThenSkips() = runBlocking {
        // Regression for the livelock: a track that fails at the same spot every time reaches READY on
        // each recovery reload (which used to reset the retry budget), so it stayed pinned to mirror #1
        // forever — never escalating or skipping. It must now walk mirror #1 -> #2 -> #3, then skip.
        val resolver = mockk<SpfyCdnResolver>(relaxed = true)
        coEvery { resolver.resolveMediaEntries("spotify:track:test") } returns listOf("fileXYZ" to "10")
        coEvery { resolver.resolveForFileId(eq("fileXYZ"), any()) } returns SpfyStream(
            cdnUrl = "https://cdn.example/audio",
            mirrorCount = 6,
            pssh = null,
        )
        SessionHolder.cdnResolver = resolver
        val pc = mockk<PlayerConnect>(relaxed = true)
        SessionHolder.player = pc
        rig.seedStreaming(positionMs = 9808L)

        // Each reload "succeeds" (reaches READY) for the SAME uri, then the track fails again.
        repeat(3) {
            rig.vm.recoverFromPlaybackError("spotify:track:test", 9808L)
            rig.vm.refillRetryBudgetOnReady("spotify:track:test") // same uri -> must NOT refill the budget
        }
        // The 4th failure has exhausted the budget -> skip forward instead of looping.
        rig.vm.recoverFromPlaybackError("spotify:track:test", 9808L)

        // Mirrors escalated across attempts rather than hammering #1 forever.
        coVerify { resolver.resolveForFileId("fileXYZ", 1) }
        coVerify { resolver.resolveForFileId("fileXYZ", 2) }
        coVerify { resolver.resolveForFileId("fileXYZ", 3) }
        coVerify(atLeast = 1) { pc.localNext() }
    }

    @Test
    fun repeatedFailures_skipToNextTrackInsteadOfSilence() = runBlocking {
        // Resolve never yields a usable file id, so every mirror/attempt fails.
        val resolver = mockk<SpfyCdnResolver>(relaxed = true)
        coEvery { resolver.resolveMediaEntries(any()) } returns emptyList()
        coEvery { resolver.fetchFileIdFromMetadata(any()) } returns null
        SessionHolder.cdnResolver = resolver
        val pc = mockk<PlayerConnect>(relaxed = true)
        SessionHolder.player = pc
        rig.seedStreaming(positionMs = 10_000L)

        // Must terminate (not loop forever) and, once the budget is spent, skip forward rather than
        // sit in silence on the dead track.
        rig.vm.recoverFromPlaybackError("spotify:track:test", 10_000L)

        verify(exactly = 0) { rig.service.playDrmUrl(any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(atLeast = 1) { pc.localNext() }
    }

    @Test
    fun trackChangeDuringRecovery_doesNotReloadTheOldTrack() = runBlocking {
        val resolver = streamingResolver()
        wire()

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        // The user skips while the recovery backs off.
        onTrackChange.captured(change("spotify:track:next"))
        delay(RECOVERY_SETTLE_MS)

        coVerify(exactly = 0) { resolver.resolveForFileId("fileXYZ", any()) }
        verifyOldTrackNotLoaded()
    }

    @Test
    fun trackChangeDuringResolve_stopsBeforeTheLoad() = runBlocking {
        val resolver = streamingResolver()
        wire()
        // The skip lands while the fresh url is being resolved, which does not suspend to notice it.
        coEvery { resolver.resolveForFileId(eq("fileXYZ"), any()) } answers {
            onTrackChange.captured(change("spotify:track:next"))
            SpfyStream(cdnUrl = "https://cdn.example/audio", mirrorCount = 3, pssh = null)
        }

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        delay(RECOVERY_SETTLE_MS)

        coVerify(exactly = 1) { resolver.resolveForFileId("fileXYZ", any()) }
        verifyOldTrackNotLoaded()
    }

    @Test
    fun eventForTheSameTrack_doesNotStopTheRecovery() = runBlocking {
        streamingResolver()
        wire()

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        onTrackChange.captured(change("spotify:track:test"))

        verifyReloaded(title = "Test")
    }

    @Test
    fun reloadKeepsTheFailedTracksTitle_whenTheShownTrackChanged() = runBlocking {
        streamingResolver()
        wire()

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        // A state push replaces the shown track without a track change for the recovery to act on.
        rig.vm._playback.value = rig.vm._playback.value.copy(
            track = rig.vm._playback.value.track!!.copy(name = "Shown later", artist = "Someone else"),
        )

        verifyReloaded(title = "Test")
    }

    @Test
    fun skipAtEndOfBudget_completesWhenItsOwnTrackChangeArrives() = runBlocking {
        unresolvableTrack()
        rig.seedStreaming(positionMs = 10_000L)
        rig.vm.currentStreamUri = "spotify:track:test"
        wire()
        val advanceFinished = AtomicBoolean(false)
        // Kotify publishes the new track from inside the advance, then reports it after a suspension.
        coEvery { rig.player.localNext() } coAnswers {
            onTrackChange.captured(change("spotify:track:next"))
            delay(10)
            advanceFinished.set(true)
            true
        }

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")

        // Polled rather than verified with a timeout: a timed verify holds mockk's lock, which the
        // track change's own mock calls inside the advance would wait on.
        withTimeoutOrNull(BUDGET_SETTLE_MS) { while (!advanceFinished.get()) delay(50) }
        assert(advanceFinished.get()) { "the skip's own track change cut the advance short" }
        coVerify(exactly = 0) { rig.player.resume() }
    }

    @Test
    fun trackChangeDuringTheLastAttempt_doesNotSkipTheNewTrack() = runBlocking {
        unresolvableTrack()
        rig.seedStreaming(positionMs = 10_000L)
        rig.vm.currentStreamUri = "spotify:track:test"
        wire()
        val lookups = AtomicInteger()
        // The move lands inside the last attempt, which then fails without suspending again.
        coEvery { SessionHolder.cdnResolver!!.fetchFileIdFromMetadata("spotify:track:test") } answers {
            if (lookups.incrementAndGet() == RETRY_BUDGET) onTrackChange.captured(change("spotify:track:next"))
            null
        }

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        withTimeoutOrNull(BUDGET_SETTLE_MS) { while (lookups.get() < RETRY_BUDGET) delay(50) }
        delay(RECOVERY_SETTLE_MS)

        assert(lookups.get() == RETRY_BUDGET) { "the last attempt never ran" }
        coVerify(exactly = 0) { rig.player.localNext() }
    }

    @Test
    fun reTapOfTheRecoveringTrack_doesNotStopTheRecovery() = runBlocking {
        streamingResolver()
        wire()

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        // Kotify is already on this track, so the tap produces no track change that would load it.
        tap("spotify:track:test")

        verifyReloaded(title = "Test")
    }

    @Test
    fun tapOfAnotherTrack_stopsTheRecovery() = runBlocking {
        val resolver = streamingResolver()
        wire()

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        tap("spotify:track:other")
        delay(RECOVERY_SETTLE_MS)

        coVerify(exactly = 0) { resolver.resolveForFileId("fileXYZ", any()) }
        verifyOldTrackNotLoaded()
    }

    @Test
    fun cancelledRecovery_doesNotSpendTheNextTracksBudget() = runBlocking {
        unresolvableTrack()
        rig.seedStreaming(positionMs = 10_000L)
        val lookups = AtomicInteger()
        coEvery { SessionHolder.cdnResolver!!.fetchFileIdFromMetadata("spotify:track:other") } answers {
            lookups.incrementAndGet()
            null
        }
        // Cancelled in its second back-off, with one attempt already counted.
        val first = launch(Dispatchers.IO) { rig.vm.recoverFromPlaybackError("spotify:track:test", 10_000L) }
        delay(SECOND_BACKOFF_MS)
        first.cancelAndJoin()

        rig.vm.recoverFromPlaybackError("spotify:track:other", 0L)

        assertEquals(RETRY_BUDGET, lookups.get())
    }

    @Test
    fun ignoredClusterTrackChange_doesNotStopTheRecovery() = runBlocking {
        streamingResolver()
        wire()

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        // Not streaming and no tap: handleTrackChange drops this as an idle push and loads nothing.
        onTrackChange.captured(change("spotify:track:next", TrackChangeSource.CLUSTER))

        verifyReloaded(title = "Test")
    }

    @Test
    fun pushNamingADeviceAlreadyActiveBeforeTheError_doesNotStopTheRecovery() = runBlocking {
        streamingResolver()
        wire()
        rig.vm.setForeignDeviceActiveForTest(true)

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        onState.captured(activeElsewhere())

        verifyReloaded(title = "Test")
    }

    @Test
    fun pushNewlyShowingAnotherDeviceActive_stopsTheRecovery() = runBlocking {
        val resolver = streamingResolver()
        wire()

        onError.captured!!("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        onState.captured(activeElsewhere())
        delay(RECOVERY_SETTLE_MS)

        coVerify(exactly = 0) { resolver.resolveForFileId("fileXYZ", any()) }
        verifyOldTrackNotLoaded()
    }

    private val onError = slot<((String) -> Unit)?>()
    private val onTrackChange = slot<(TrackChangeEvent) -> Unit>()
    private val onState = slot<(PlayerStateData) -> Unit>()

    private fun streamingResolver(): SpfyCdnResolver {
        val resolver = mockk<SpfyCdnResolver>(relaxed = true)
        coEvery { resolver.resolveMediaEntries("spotify:track:test") } returns listOf("fileXYZ" to "10")
        coEvery { resolver.resolveForFileId(eq("fileXYZ"), any()) } returns SpfyStream(
            cdnUrl = "https://cdn.example/audio",
            mirrorCount = 3,
            pssh = null,
        )
        SessionHolder.cdnResolver = resolver
        rig.seedStreaming(positionMs = 42_000L)
        rig.vm.currentStreamUri = "spotify:track:test"
        return resolver
    }

    /** A resolver with no file id for any track, so every attempt fails. */
    private fun unresolvableTrack() {
        val resolver = mockk<SpfyCdnResolver>(relaxed = true)
        coEvery { resolver.resolveMediaEntries(any()) } returns emptyList()
        coEvery { resolver.fetchFileIdFromMetadata(any()) } returns null
        SessionHolder.cdnResolver = resolver
    }

    /** The session and the service's callbacks, as the ViewModel wires them. */
    private fun wire() {
        coEvery { rig.player.getState() } returns null
        coEvery { rig.player.getDevices() } returns DevicesInfo(emptyMap(), null)
        every { rig.player.onTrackChange(capture(onTrackChange)) } just runs
        every { rig.player.onState(capture(onState)) } just runs
        rig.vm.adoptRunningSession()
        verify { rig.service.onPlaybackError = captureNullable(onError) }
    }

    private suspend fun tap(uri: String) {
        mockkObject(AudioSourceResolver)
        try {
            every { AudioSourceResolver.localOrNull(any(), any(), any()) } returns null
            rig.vm.startUserPlayback(TrackInfo(uri = uri, name = "Test", artist = "Tester", albumArt = null), contextUri = null)
        } finally {
            unmockkObject(AudioSourceResolver)
        }
    }

    private fun verifyReloaded(title: String) = verify(timeout = RECOVERY_SETTLE_MS) {
        rig.service.playDrmUrl(
            "https://cdn.example/audio", null,
            title, "Tester", any(), startPlaying = true, startPositionMs = 42_000L, pssh = null
        )
    }

    private fun verifyOldTrackNotLoaded() {
        verify(exactly = 0) { rig.service.playDrmUrl(any(), any(), "Test", any(), any(), any(), any(), any()) }
        assert(rig.vm.currentStreamUri != "spotify:track:test") { "the old track was committed as the stream" }
    }

    /** What Kotify sends for a skip on this phone is a state machine change. */
    private fun change(uri: String, source: TrackChangeSource = TrackChangeSource.STATE_MACHINE) = TrackChangeEvent(
        previous = "spotify:track:test",
        current = PlayerTrack(
            uri = uri, uid = null, provider = null, name = "Next", artistName = "Artist", artistUri = null,
            albumName = null, albumUri = null, durationMs = 200_000L, isExplicit = false,
            imageUrl = null, imageSmallUrl = null, imageLargeUrl = null, contextUri = null,
        ),
        currentFileId = null,
        source = source,
    )

    /** A push in which another device has taken over playback. */
    private fun activeElsewhere() = PlayerStateData(
        is_playing = true, is_paused = false,
        track = PlayerTrack(
            uri = "spotify:track:test", uid = "uid", provider = "context", name = "Test", artistName = "Tester",
            artistUri = null, albumName = null, albumUri = null, durationMs = 200_000L, isExplicit = false,
            imageUrl = null, imageSmallUrl = null, imageLargeUrl = null, contextUri = null,
        ),
        position_as_of_timestamp = 42_000L, timestamp = 1_700_000_000_000L, duration = 200_000L,
        play_origin = null, is_active_device = false, has_active_device = true,
    )

    private companion object {
        // The first attempt backs off 400 ms before it resolves.
        const val RECOVERY_SETTLE_MS = 1_500L

        // Three backoffs of 400, 800 and 1200 ms before the budget is spent.
        const val BUDGET_SETTLE_MS = 4_000L

        // PlaybackViewModel.MAX_PLAYBACK_ERROR_RETRIES, which is private.
        const val RETRY_BUDGET = 3

        // Past the first attempt's 400 ms back-off and inside the second's 800 ms.
        const val SECOND_BACKOFF_MS = 700L
    }
}
