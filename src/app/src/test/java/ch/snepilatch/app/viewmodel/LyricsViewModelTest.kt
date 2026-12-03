package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.shared.SessionHolder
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
        vm = LyricsViewModel()
    }

    @After fun tearDown() {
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
     * Fakes the lyrics call per track id. Each answer waits on its own deferred and ignores
     * cancellation, like a request that comes back after the fetch moved on.
     */
    private fun fakeLyrics(vararg ids: String): Map<String, CompletableDeferred<LyricsData?>> {
        val answers = ids.associateWith { CompletableDeferred<LyricsData?>() }
        mockkStatic(Dispatchers::class)
        every { Dispatchers.IO } returns dispatcher
        SessionHolder.session = mockk(relaxed = true)
        mockkConstructor(Lyrics::class)
        answers.forEach { (id, answer) ->
            coEvery { anyConstructed<Lyrics>().getLyrics(id, any()) } coAnswers {
                withContext(NonCancellable) { answer.await() }
            }
        }
        return answers
    }

    private fun lyricsData(provider: String) = LyricsData(syncType = "UNSYNCED", lines = emptyList(), providerName = provider)

    @Test fun anOlderAnswerArrivingLastDoesNotReplaceTheNewTracksLyrics() {
        val answers = fakeLyrics("a", "b")
        vm.fetch(track("a"))
        vm.fetch(track("b"))

        answers.getValue("b").complete(lyricsData("b"))
        answers.getValue("a").complete(lyricsData("a"))

        assertEquals("b", vm.lyrics.value?.providerName)
        assertFalse(vm.isLoading.value)
    }

    @Test fun anOlderFailureAfterTheNewTrackLoadedKeepsItsLyrics() {
        val answers = fakeLyrics("a", "b")
        vm.fetch(track("a"))
        vm.fetch(track("b"))

        answers.getValue("b").complete(lyricsData("b"))
        answers.getValue("a").completeExceptionally(IllegalStateException("provider down"))

        assertEquals("b", vm.lyrics.value?.providerName)
        assertFalse(vm.isLoading.value)
    }

    @Test fun theNewTrackStaysLoadingWhileAnOlderFetchEnds() {
        val answers = fakeLyrics("a", "b")
        vm.fetch(track("a"))
        vm.fetch(track("b"))

        answers.getValue("a").complete(lyricsData("a"))

        assertNull(vm.lyrics.value)
        assertTrue(vm.isLoading.value)
    }
}
