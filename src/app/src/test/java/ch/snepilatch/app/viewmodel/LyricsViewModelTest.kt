package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.shared.SessionHolder
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotify.api.lyrics.Lyrics
import kotify.api.lyrics.LyricsData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tests for [LyricsViewModel]. Without a [SessionHolder.session] a fetch short-circuits: it never
 * leaves the loading flag stuck on and never populates lyrics. With one, [fakeLyrics] stands in for
 * the lyrics call so answers for two tracks can arrive in any order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LyricsViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var vm: LyricsViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        SessionHolder.session = null
        LyricsCache.clear()
        vm = LyricsViewModel()
    }

    @After fun tearDown() {
        vm.viewModelScope.cancel()
        unmockkAll()
        SessionHolder.session = null
        Dispatchers.resetMain()
    }

    private fun track(id: String) =
        TrackInfo(uri = "spotify:track:$id", name = "Song", artist = "A, B", albumArt = null, durationMs = 200_000L, albumName = "Album")

    @Test fun theHintCarriesTheFirstArtistAlbumAndLength() {
        val hint = lyricsHintFor(track("x"))
        assertEquals("Song", hint.title)
        assertEquals("A", hint.artist)
        assertEquals("Album", hint.album)
        assertEquals(200_000L, hint.durationMs)
        assertNull(lyricsHintFor(track("x").copy(albumName = "")).album)
    }

    @Test fun startsClean() {
        assertNull(vm.lyrics.value)
        assertFalse(vm.isLoading.value)
    }

    @Test fun fetchWithoutSessionIsSafeNoOp() {
        vm.fetch(track("abc123"))
        // No session → the launch returns before touching the loading flag or lyrics.
        assertNull(vm.lyrics.value)
        assertFalse(vm.isLoading.value)
    }

    @Test fun repeatedFetchWithoutSessionStaysClean() {
        vm.fetch(track("abc123"))
        vm.fetch(track("abc123"))
        vm.fetch(track("def456"))
        assertNull(vm.lyrics.value)
        assertFalse(vm.isLoading.value)
    }

    /**
     * Fakes the lyrics call. [calls] lists the track ids in the order they are asked for; each call
     * gets its own answer, which waits on a deferred and ignores cancellation, like a request that
     * comes back after the fetch moved on.
     */
    private fun fakeLyrics(vararg calls: String): List<CompletableDeferred<LyricsData?>> {
        val answers = calls.map { CompletableDeferred<LyricsData?>() }
        mockkStatic(Dispatchers::class)
        every { Dispatchers.IO } returns dispatcher
        mockkConstructor(Lyrics::class)
        calls.indices.groupBy { calls[it] }.forEach { (id, indices) ->
            val next = indices.map { answers[it] }.iterator()
            coEvery { anyConstructed<Lyrics>().getLyrics(id, any()) } coAnswers {
                val answer = next.next()
                withContext(NonCancellable) { answer.await() }
            }
        }
        SessionHolder.session = mockk(relaxed = true)
        return answers
    }

    private fun lyricsData(provider: String) = LyricsData(syncType = "UNSYNCED", lines = emptyList(), providerName = provider)

    @Test fun anOlderAnswerArrivingLastDoesNotReplaceTheNewTracksLyrics() {
        val (a, b) = fakeLyrics("a", "b")
        vm.fetch(track("a"))
        vm.fetch(track("b"))

        b.complete(lyricsData("b"))
        a.complete(lyricsData("a"))

        assertEquals("b", vm.lyrics.value?.providerName)
        assertFalse(vm.isLoading.value)
    }

    @Test fun anOlderFailureAfterTheNewTrackLoadedKeepsItsLyrics() {
        val (a, b) = fakeLyrics("a", "b")
        vm.fetch(track("a"))
        vm.fetch(track("b"))

        b.complete(lyricsData("b"))
        a.completeExceptionally(IllegalStateException("provider down"))

        assertEquals("b", vm.lyrics.value?.providerName)
        assertFalse(vm.isLoading.value)
    }

    @Test fun theNewTrackStaysLoadingWhileAnOlderFetchEnds() {
        val (a, _) = fakeLyrics("a", "b")
        vm.fetch(track("a"))
        vm.fetch(track("b"))

        a.complete(lyricsData("a"))

        assertNull(vm.lyrics.value)
        assertTrue(vm.isLoading.value)
    }

    /** Back to a track whose request still runs: it joins that request (#1272), and B's late answer stays out. */
    @Test fun backToATrackStillLoadingJoinsItsRequest() {
        val (a, b) = fakeLyrics("a", "b")
        vm.fetch(track("a"))
        vm.fetch(track("b"))
        vm.fetch(track("a"))

        a.complete(lyricsData("a"))
        b.complete(lyricsData("b"))

        assertEquals("a", vm.lyrics.value?.providerName)
        assertFalse(vm.isLoading.value)
    }

    /** #1272: lyrics fetched when the song started are there at once when opened. */
    @Test fun lyricsAlreadyFetched_showWithoutLoading() {
        val (a) = fakeLyrics("a")
        LyricsCache.prefetch(track("a"))
        a.complete(lyricsData("a"))

        vm.fetch(track("a"))

        assertEquals("a", vm.lyrics.value?.providerName)
        assertFalse(vm.isLoading.value)
    }

    @Test fun aLocalFileWhileTheLastTrackStillLoadsEndsTheSpinner() {
        val (a) = fakeLyrics("a")
        vm.fetch(track("a"))
        vm.fetch(track("a").copy(uri = "spotify:local:Artist:Album:Song:200"))

        a.complete(lyricsData("a"))

        assertNull(vm.lyrics.value)
        assertFalse(vm.isLoading.value)
    }

    @Test fun aFailedFetchEndsLoadingAndTheNextOneAsksAgain() {
        val (first, second) = fakeLyrics("a", "a")
        vm.fetch(track("a"))
        first.completeExceptionally(IllegalStateException("provider down"))

        assertNull(vm.lyrics.value)
        assertFalse(vm.isLoading.value)

        vm.fetch(track("a"))
        assertTrue(vm.isLoading.value)
        second.complete(lyricsData("retry"))
        assertEquals("retry", vm.lyrics.value?.providerName)
    }
}
