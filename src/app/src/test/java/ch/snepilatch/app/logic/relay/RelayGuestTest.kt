package ch.snepilatch.app.logic.relay

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RelayGuestTest {

    private class FakePlayer : RelayHostPlayer {
        val flow = MutableStateFlow(
            RelayHostPlayer.State("track:mine", null, 180_000, paused = false, shuffle = false, repeat = "off", queue = emptyList()),
        )
        override val state = flow
        override val positionMs = MutableStateFlow(0L)
        val calls = mutableListOf<String>()
        var applyingDuringCalls = mutableListOf<Boolean>()
        var applying = false

        override fun current() = flow.value
        override suspend fun pause() = record("pause") { flow.value = flow.value.copy(paused = true) }
        override suspend fun resume() = record("resume") { flow.value = flow.value.copy(paused = false) }
        override suspend fun next() = record("next") {}
        override suspend fun previous() = record("previous") {}
        override suspend fun seek(positionMs: Long) = record("seek:$positionMs") { this.positionMs.value = positionMs }
        override suspend fun play(uri: String, contextUri: String?) = record("play:$uri:$contextUri") {
            flow.value = flow.value.copy(trackUri = uri, contextUri = contextUri)
            positionMs.value = 0
        }
        override suspend fun enqueue(uri: String) = record("enqueue:$uri") {}
        var next: String? = null
        var held: Boolean? = null
        override val nextUri get() = next
        override var holdAtTrackEnd: Boolean
            get() = held == true
            set(value) {
                held = value
            }
        override suspend fun playNext(uri: String, replacing: String?) = record("playNext:$uri:$replacing") {}

        private fun record(call: String, effect: () -> Unit) {
            calls += call
            applyingDuringCalls += applying
            effect()
        }
    }

    private fun hostPlayback(track: String, position: Long, paused: Boolean, at: Long) =
        RelayPlayback(track, "playlist:host", position, 200_000, paused, shuffle = false, repeat = "off", queue = emptyList(), sampledAt = at)

    private fun TestScope.guest(player: FakePlayer) =
        RelayGuest(backgroundScope, player, { currentTime }) { player.applying = it }.also { it.start() }

    @Test
    fun whileTheRelayIsDown_theGuestsOwnPauseIsKept() = runTest {
        // #1186: the 5 s check resumed toward the host state held from before the drop.
        val player = FakePlayer()
        player.flow.value = player.flow.value.copy(trackUri = "track:host", contextUri = "playlist:host")
        var connected = true
        val isConnected = { connected }
        val guest = RelayGuest(backgroundScope, player, { currentTime }, isConnected) { player.applying = it }
        guest.start()
        guest.follow(hostPlayback("track:host", position = 0, paused = false, at = currentTime))
        runCurrent()
        connected = false
        guest.applyLocally(RelayCommand(RelayCommand.PAUSE))
        player.calls.clear()

        advanceTimeBy(RelayGuest.CHECK_MS * 3)
        runCurrent()

        assertTrue(player.calls.toString(), player.calls.isEmpty())
        assertTrue(player.current().paused)
    }

    @Test
    fun theHostsLikedSongs_playTheTrackAlone() = runTest {
        // #1187: a collection context resolves to the guest's own Liked Songs.
        val player = FakePlayer()
        val guest = guest(player)
        guest.follow(hostPlayback("track:host", 0, paused = false, at = currentTime).copy(contextUri = "spotify:user:host:collection"))
        runCurrent()
        assertEquals(listOf("play:track:host:null"), player.calls)
    }

    @Test
    fun aTrackThatWillNotLoad_isTriedTwice_notEveryEightSeconds() = runTest {
        // #1187: the guest sent play every 8 s for as long as the host's track lasted.
        val player = FakePlayer()
        val guest = guest(player)
        guest.follow(hostPlayback("track:host", 0, paused = false, at = currentTime))
        repeat(6) {
            runCurrent()
            player.flow.value = player.flow.value.copy(trackUri = "track:mine")
            advanceTimeBy(RelayGuest.TRACK_RETRY_MS + 100)
            guest.reconcile()
        }
        assertEquals(RelayGuest.MAX_TRACK_TRIES, player.calls.count { it.startsWith("play:") })
    }

    @Test
    fun aDifferentTrack_isPlayedInTheHostsContext_thenSoughtToWhereTheHostIs() = runTest {
        val player = FakePlayer()
        val guest = guest(player)
        guest.follow(hostPlayback("track:host", position = 30_000, paused = false, at = currentTime))
        runCurrent()
        assertEquals(listOf("play:track:host:playlist:host"), player.calls)

        advanceTimeBy(RelayGuest.LOAD_GRACE_MS + 100)
        guest.reconcile()
        val seek = player.calls.last()
        assertTrue(seek, seek.startsWith("seek:"))
        val target = seek.removePrefix("seek:").toLong()
        assertTrue("seek target $target", target in 31_500L..32_500L)
        assertTrue(player.applyingDuringCalls.all { it })
    }

    @Test
    fun trackEnd_playsTheHostsNext_notThisAccountsOwn() = runTest {
        val player = FakePlayer()
        player.flow.value = player.flow.value.copy(trackUri = "track:a", contextUri = "playlist:host")
        val guest = guest(player)
        // The host is still on the track that just ended here: its next is the head of its queue.
        guest.follow(
            hostPlayback("track:a", position = 199_000, paused = false, at = currentTime)
                .copy(queue = listOf(RelayQueueEntry("track:b"))),
        )
        runCurrent()
        player.calls.clear()
        guest.trackEnded()
        assertEquals(listOf("play:track:b:playlist:host"), player.calls)
    }

    @Test
    fun trackEnd_afterTheHostMovedOn_playsTheHostsCurrent() = runTest {
        val player = FakePlayer()
        player.flow.value = player.flow.value.copy(trackUri = "track:a", contextUri = "playlist:host")
        val guest = guest(player)
        guest.follow(hostPlayback("track:b", position = 500, paused = false, at = currentTime))
        runCurrent()
        player.calls.clear()
        player.flow.value = player.flow.value.copy(trackUri = "track:a")
        advanceTimeBy(RelayGuest.TRACK_RETRY_MS + 100)
        guest.trackEnded()
        assertEquals("play:track:b:playlist:host", player.calls.first())
    }

    @Test
    fun nearTheEnd_theHostsNextGoesFirst_andTheHoldEndsOnceItIsThisAccountsNext() = runTest {
        val player = FakePlayer()
        player.flow.value = player.flow.value.copy(trackUri = "track:a", contextUri = "playlist:host")
        player.next = "track:mine"
        val guest = guest(player)
        val nearEnd = hostPlayback("track:a", position = 190_000, paused = false, at = currentTime)
            .copy(queue = listOf(RelayQueueEntry("track:b")))
        player.positionMs.value = 190_000
        guest.follow(nearEnd)
        runCurrent()
        assertEquals(listOf("playNext:track:b:null"), player.calls)
        assertEquals(true, player.held)

        // Spfy's state now names the host's next as this account's own: no hold, no second write.
        player.next = "track:b"
        guest.reconcile()
        assertEquals(false, player.held)
        assertEquals(1, player.calls.count { it.startsWith("playNext") })
    }

    @Test
    fun aheadByOneAtTheHostsEnd_isNotPulledBack() = runTest {
        val player = FakePlayer()
        player.flow.value = player.flow.value.copy(trackUri = "track:b", contextUri = "playlist:host")
        val guest = guest(player)
        guest.follow(
            hostPlayback("track:a", position = 199_500, paused = false, at = currentTime)
                .copy(queue = listOf(RelayQueueEntry("track:b"))),
        )
        runCurrent()
        assertEquals(emptyList<String>(), player.calls.filter { it.startsWith("play:") })
    }

    @Test
    fun aSmallDrift_isLeftAlone_andThePauseIsMatched() = runTest {
        val player = FakePlayer()
        player.flow.value = player.flow.value.copy(trackUri = "track:host")
        player.positionMs.value = 10_000
        val guest = guest(player)
        guest.follow(hostPlayback("track:host", position = 11_000, paused = true, at = currentTime))
        runCurrent()
        assertEquals(listOf("pause"), player.calls)

        advanceTimeBy(RelayGuest.PAUSE_COOLDOWN_MS + 100)
        guest.follow(hostPlayback("track:host", position = 11_000, paused = false, at = currentTime))
        runCurrent()
        assertEquals(listOf("pause", "resume"), player.calls)
    }

    @Test
    fun aTrackCommandStillLoading_isNotSentAgain() = runTest {
        val player = FakePlayer()
        val guest = guest(player)
        guest.follow(hostPlayback("track:host", position = 0, paused = false, at = currentTime))
        runCurrent()
        player.flow.value = player.flow.value.copy(trackUri = "track:mine")
        guest.reconcile()
        guest.reconcile()
        assertEquals(1, player.calls.count { it.startsWith("play:") })
    }

    @Test
    fun joinTokens_comeFromRelayLinksAndBareTokens_notFromOtherLinks() {
        assertEquals("8XnjKHFOglRc", RelayJamMapper.joinToken(" https://snepirelay.pianonic.ch/jam/8XnjKHFOglRc "))
        assertEquals("8XnjKHFOglRc", RelayJamMapper.joinToken("http://192.168.1.20:8080/jam/8XnjKHFOglRc/?x=1"))
        assertEquals("8XnjKHFOglRc", RelayJamMapper.joinToken("8XnjKHFOglRc"))
        assertNull(RelayJamMapper.joinToken("https://open.spotify.com/socialsession/abcdefghijkl1234"))
        assertNull(RelayJamMapper.joinToken("https://spotify.link/rGvHYkuNo6b"))
    }

    @Test
    fun aHostSeekRightAfterAnotherGoesThroughTheCooldown_butAStaleUpdateDoesNot() = runTest {
        val player = FakePlayer()
        val guest = guest(player)
        guest.follow(hostPlayback("track:host", position = 10_000, paused = true, at = currentTime))
        runCurrent()
        advanceTimeBy(RelayGuest.LOAD_GRACE_MS + 100)
        guest.follow(hostPlayback("track:host", position = 50_000, paused = true, at = currentTime))
        runCurrent()
        val first = player.calls.count { it.startsWith("seek:") }
        // The host seeks again inside the cooldown.
        guest.follow(hostPlayback("track:host", position = 90_000, paused = true, at = currentTime))
        runCurrent()
        assertEquals(first + 1, player.calls.count { it.startsWith("seek:") })
        // The guest seeks itself; an update still on the host's timeline must not pull it back.
        guest.applyLocally(RelayCommand(RelayCommand.SEEK, positionMs = 120_000))
        guest.follow(hostPlayback("track:host", position = 90_000, paused = true, at = currentTime))
        runCurrent()
        assertEquals(120_000L, player.positionMs.value)
    }
}
