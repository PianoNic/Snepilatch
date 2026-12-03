package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.DetailData
import ch.snepilatch.app.data.Screen
import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.shared.SessionHolder
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import kotify.api.album.Album
import kotify.api.album.AlbumInfo
import kotify.api.album.AlbumTrack
import ch.snepilatch.app.logic.shared.NetworkState
import java.io.IOException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ch.snepilatch.app.logic.shared.Navigator

/**
 * Tests for [DetailViewModel]. Like [SearchViewModelTest]/[LyricsViewModelTest] this doesn't mock the
 * network: with no [SessionHolder.session] a load short-circuits, which lets us pin two contracts —
 * (1) opening a detail navigates via [Navigator] *before* the load runs, so navigation is unaffected
 * by session state, and (2) [DetailRoutes] routes to the constructed ViewModel.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DetailViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var vm: DetailViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        SessionHolder.session = null
        Navigator.reset()
        mockkConstructor(Album::class)
        vm = DetailViewModel()
    }

    @After fun tearDown() {
        // An open made without a session waits for one; it must not wake up in the next test.
        vm.viewModelScope.cancel()
        SessionHolder.session = null
        NetworkState.setOfflineMode(false)
        unmockkAll()
        Dispatchers.resetMain()
    }

    @Test fun startsClean() {
        assertEquals("", vm.detail.value.uri)
        assertFalse(vm.isLoading.value)
        assertFalse(vm.isLoadingMore.value)
        assertFalse(vm.detailSaved.value)
    }

    @Test fun openAlbumNavigatesEvenWithoutSession() {
        vm.openAlbum("abc")
        assertEquals(Screen.ALBUM_DETAIL, Navigator.currentScreen.value)
        // The load waits for the session, spinner on, and leaves the detail untouched.
        assertTrue(vm.isLoading.value)
        assertEquals("", vm.detail.value.uri)
    }

    @Test fun openPlaylistAndArtistNavigateToTheirScreens() {
        vm.openPlaylist("p1")
        assertEquals(Screen.PLAYLIST_DETAIL, Navigator.currentScreen.value)
        vm.openArtist("a1")
        assertEquals(Screen.ARTIST_DETAIL, Navigator.currentScreen.value)
    }

    @Test fun detailRoutesForwardsToTheConstructedViewModel() {
        // PlaybackViewModel's deep-link/playback bridges reach the detail openers through this hop.
        DetailRoutes.openArtist("a2")
        assertEquals(Screen.ARTIST_DETAIL, Navigator.currentScreen.value)
    }

    @Test fun checkDetailSavedDefaultsFalseWithoutSession() {
        vm.checkDetailSaved("album", "abc")
        assertFalse(vm.detailSaved.value)
    }

    @Test fun aSlowFirstOpenDoesNotLandOnTheSecondPage() = runBlocking<Unit> {
        SessionHolder.session = mockk(relaxed = true)
        val first = albumAnswers("A")
        val second = albumAnswers("B")
        vm.openAlbum("A")
        first.started.await()
        vm.openAlbum("B")

        second.release.complete(Unit)
        awaitDetail("spotify:album:B")
        first.release.complete(Unit)

        assertNoStalePage()
        withTimeout(WAIT_MS) { vm.isLoading.first { !it } }
    }

    @Test fun aSupersededOpenDoesNotHideTheNewSpinner() = runBlocking<Unit> {
        SessionHolder.session = mockk(relaxed = true)
        val first = albumAnswers("A")
        val second = albumAnswers("B")
        vm.openAlbum("A")
        first.started.await()
        vm.openAlbum("B")

        first.release.complete(Unit)
        assertSpinnerStaysOn()

        second.release.complete(Unit)
        awaitDetail("spotify:album:B")
        withTimeout(WAIT_MS) { vm.isLoading.first { !it } }
    }

    @Test fun aSupersededOpenThatFailsDoesNotSetTheError() = runBlocking<Unit> {
        SessionHolder.session = mockk(relaxed = true)
        val first = albumAnswers("A", ignoresCancel = true, fails = true)
        val second = albumAnswers("B")
        vm.openAlbum("A")
        first.started.await()
        vm.openAlbum("B")

        first.release.complete(Unit)
        val error = withTimeoutOrNull(SETTLE_MS) { vm.loadError.first { it != null } }
        assertNull("A's failure showed on B's page", error)

        second.release.complete(Unit)
        awaitDetail("spotify:album:B")
        withTimeout(WAIT_MS) { vm.isLoading.first { !it } }
        assertNull(vm.loadError.value)
    }

    @Test fun anOpenThatIgnoresCancelDoesNotWriteAfterTheNextOpen() = runBlocking<Unit> {
        SessionHolder.session = mockk(relaxed = true)
        val first = albumAnswers("A", ignoresCancel = true)
        val second = albumAnswers("B")
        vm.openAlbum("A")
        first.started.await()
        vm.openAlbum("B")

        first.release.complete(Unit)
        assertSpinnerStaysOn()
        assertNoStalePage()

        second.release.complete(Unit)
        awaitDetail("spotify:album:B")
        withTimeout(WAIT_MS) { vm.isLoading.first { !it } }
    }

    @Test fun retryWhileLoadingEndsWithOnePageAndNoSpinner() = runBlocking<Unit> {
        SessionHolder.session = mockk(relaxed = true)
        val answer = albumAnswers("A")
        vm.openAlbum("A")
        answer.started.await()

        vm.retry()
        answer.release.complete(Unit)

        awaitDetail("spotify:album:A")
        withTimeout(WAIT_MS) { vm.isLoading.first { !it } }
        assertNull(vm.loadError.value)
    }

    @Test fun anOfflineOpenKeepsItsPageWhenTheOnlineAnswerLands() = runBlocking<Unit> {
        SessionHolder.session = mockk(relaxed = true)
        val online = albumAnswers("A", ignoresCancel = true)
        vm.openAlbum("A")
        online.started.await()

        NetworkState.setOfflineMode(true)
        vm.openAlbum("B")
        assertEquals("spotify:album:B", vm.detail.value.uri)
        assertFalse(vm.isLoading.value)

        online.release.complete(Unit)
        assertNoStalePage()
        val spinner = withTimeoutOrNull(SETTLE_MS) { vm.isLoading.first { it } }
        assertNull("the online answer turned the spinner back on", spinner)
    }

    @Test fun aLateLoadMoreDoesNotTouchTheNextPage() = runBlocking<Unit> {
        SessionHolder.session = mockk(relaxed = true)
        val loadMore = albumAnswers("A")
        albumAnswers("B").release.complete(Unit)
        vm.setDetailForTest(albumPage("a1", totalCount = 2))
        vm.loadMoreDetail()
        loadMore.started.await()

        vm.openAlbum("B")
        awaitDetail("spotify:album:B")
        loadMore.release.complete(Unit)
        withTimeout(WAIT_MS) { vm.isLoadingMore.first { !it } }

        assertEquals("spotify:album:B", vm.detail.value.uri)
        assertEquals(emptyList<TrackInfo>(), vm.detail.value.tracks)
    }

    @Test fun aRowRemovedDuringLoadMoreStaysRemoved() = runBlocking<Unit> {
        SessionHolder.session = mockk(relaxed = true)
        val loadMore = albumAnswers("A", offset = 2, tracks = listOf(albumTrack("a3")), totalTracks = 3)
        vm.setDetailForTest(albumPage("a1", "a2", totalCount = 3))
        vm.loadMoreDetail()
        loadMore.started.await()

        vm.setDetailForTest(albumPage("a1", totalCount = 2))
        loadMore.release.complete(Unit)
        withTimeout(WAIT_MS) { vm.isLoadingMore.first { !it } }

        assertEquals(listOf("spotify:track:a1", "spotify:track:a3"), vm.detail.value.tracks.map { it.uri })
    }

    @Test fun reopeningThePageDropsTheLateLoadMore() = runBlocking<Unit> {
        SessionHolder.session = mockk(relaxed = true)
        val loadMore = albumAnswers("A", offset = 1, tracks = listOf(albumTrack("a2")), totalTracks = 2)
        albumAnswers("A", offset = 0, totalTracks = 2).release.complete(Unit)
        vm.setDetailForTest(albumPage("a1", totalCount = 2))
        vm.loadMoreDetail()
        loadMore.started.await()

        vm.openAlbum("A")
        withTimeout(WAIT_MS) { vm.isLoading.first { !it } }
        loadMore.release.complete(Unit)
        withTimeout(WAIT_MS) { vm.isLoadingMore.first { !it } }

        assertEquals(emptyList<TrackInfo>(), vm.detail.value.tracks)
    }

    private class Answer {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    /**
     * Album [id] (at [offset], or any) reports [Answer.started] once asked and answers once
     * [Answer.release] completes, so a test decides which load lands first.
     */
    private fun albumAnswers(
        id: String,
        offset: Int? = null,
        tracks: List<AlbumTrack> = emptyList(),
        totalTracks: Int = 0,
        ignoresCancel: Boolean = false,
        fails: Boolean = false,
    ): Answer {
        val answer = Answer()
        coEvery { anyConstructed<Album>().getAlbum(id, any(), if (offset == null) any() else eq(offset)) } coAnswers {
            answer.started.complete(Unit)
            if (ignoresCancel) withContext(NonCancellable) { answer.release.await() } else answer.release.await()
            if (fails) throw IOException("album $id failed")
            AlbumInfo(id, "spotify:album:$id", "album", "", "", "", false, "", emptyList(), tracks, totalTracks, emptyList(), emptyList())
        }
        return answer
    }

    private fun albumTrack(id: String) =
        AlbumTrack(id, "spotify:track:$id", 1, 1, 0L, null, false, emptyList(), true, "")

    private fun albumPage(vararg ids: String, totalCount: Int) = DetailData(
        uri = "spotify:album:A",
        type = "album",
        tracks = ids.map { TrackInfo("spotify:track:$it", it, "", null) },
        totalCount = totalCount,
    )

    private suspend fun awaitDetail(uri: String) = withTimeout(WAIT_MS) { vm.detail.first { it.uri == uri } }

    private suspend fun assertNoStalePage() {
        val stale = withTimeoutOrNull(SETTLE_MS) { vm.detail.first { it.uri == "spotify:album:A" } }
        assertNull("A's answer replaced the newer page", stale)
    }

    private suspend fun assertSpinnerStaysOn() {
        val cleared = withTimeoutOrNull(SETTLE_MS) { vm.isLoading.first { !it } }
        assertNull("a replaced open cleared the newer open's spinner", cleared)
        assertTrue(vm.isLoading.value)
    }

    private companion object {
        const val WAIT_MS = 5_000L

        /** How long a stale write gets to land; it comes within milliseconds when it is going to. */
        const val SETTLE_MS = 300L
    }
}
