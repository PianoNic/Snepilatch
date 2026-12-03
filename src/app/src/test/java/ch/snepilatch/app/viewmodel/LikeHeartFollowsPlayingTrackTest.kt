package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.TrackInfo
import ch.snepilatch.app.logic.shared.AppMessages
import ch.snepilatch.app.logic.shared.SessionHolder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.runs
import io.mockk.unmockkConstructor
import kotify.api.song.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Issue #1155: the player's heart belongs to the playing track, so a like from another track's row
 * menu, or an answer that arrives after a skip, must leave it alone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LikeHeartFollowsPlayingTrackTest {

    private val rig = PlaybackTestRig()

    @Before
    fun setUp() {
        rig.install()
        SessionHolder.session = mockk(relaxed = true)
        mockkConstructor(Song::class)
        coEvery { anyConstructed<Song>().likeSong(any()) } just runs
        coEvery { anyConstructed<Song>().unlikeSong(any()) } just runs
        play("spotify:track:x")
    }

    @After
    fun tearDown() {
        unmockkConstructor(Song::class)
        SessionHolder.session = null
        rig.uninstall()
    }

    private fun play(uri: String) {
        rig.vm._playback.value = rig.vm._playback.value.copy(track = TrackInfo(uri, "Song", "Artist", null))
    }

    /** Runs [request] and returns once it is done: the toast follows the heart write. */
    private fun awaitRequest(request: () -> Unit) = runBlocking {
        withTimeout(2_000) {
            val toast = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { AppMessages.flow.first() }
            request()
            toast.await()
        }
    }

    @Test
    fun likingAnotherTrack_leavesThePlayingTracksHeartEmpty() {
        awaitRequest { rig.vm.likeSong("y") }

        assertFalse(rig.vm.currentTrackLiked.value)
    }

    @Test
    fun likingThePlayingTrack_fillsItsHeart() {
        awaitRequest { rig.vm.likeSong("x") }

        assertTrue(rig.vm.currentTrackLiked.value)
    }

    @Test
    fun unlikingAnotherTrack_leavesThePlayingTracksHeartFilled() {
        rig.vm.currentTrackLiked.value = true

        awaitRequest { rig.vm.unlikeSong("y") }

        assertTrue(rig.vm.currentTrackLiked.value)
    }

    @Test
    fun unlikingThePlayingTrack_clearsItsHeart() {
        rig.vm.currentTrackLiked.value = true

        awaitRequest { rig.vm.unlikeSong("x") }

        assertFalse(rig.vm.currentTrackLiked.value)
    }

    @Test
    fun likeAnsweredAfterASkip_leavesTheNewTracksHeartEmpty() {
        val likeReturns = CompletableDeferred<Unit>()
        coEvery { anyConstructed<Song>().likeSong("x") } coAnswers { likeReturns.await() }

        awaitRequest {
            rig.vm.likeSong("x")
            play("spotify:track:z")
            likeReturns.complete(Unit)
        }

        assertFalse(rig.vm.currentTrackLiked.value)
    }

    @Test
    fun likedCheckAnsweredAfterASkip_isDropped_andAskedAgainWhenTheTrackReturns() {
        val answerForX = CompletableDeferred<Boolean>()
        coEvery { anyConstructed<Song>().isLiked("x") } coAnswers { answerForX.await() }

        val staleCheck = rig.vm.checkLikedState("spotify:track:x")
        coVerify(timeout = 1_000) { anyConstructed<Song>().isLiked("x") }
        play("spotify:track:z")
        answerForX.complete(true)
        join(staleCheck)
        assertFalse(rig.vm.currentTrackLiked.value)

        play("spotify:track:x")
        join(rig.vm.checkLikedState("spotify:track:x"))

        assertTrue(rig.vm.currentTrackLiked.value)
    }

    private fun join(job: Job?) {
        val launched = requireNotNull(job) { "the check was not launched" }
        runBlocking { withTimeout(2_000) { launched.join() } }
    }
}
