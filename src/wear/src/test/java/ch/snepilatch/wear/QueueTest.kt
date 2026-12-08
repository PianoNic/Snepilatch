package ch.snepilatch.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueTest {

    private fun ref(id: String, kind: String = "track") = TrackRef("spotify:$kind:$id", id, "artist", "artist", 1000, null)

    @Test
    fun theLookaheadTakesTheNextRealTracksOnly() {
        val next = listOf(ref("a"), ref("ad1", kind = "ad"), ref("b"), ref("c"), ref("d"))
        assertEquals(listOf("a", "b", "c"), aheadOf(next, repeat = "off", count = 3).map { it.title })
    }

    @Test
    fun repeatTrackLooksNothingUpAhead() {
        assertTrue(aheadOf(listOf(ref("a")), repeat = "track", count = 3).isEmpty())
    }

    @Test
    fun theCacheKeepsOnlyTheNewestEntries() {
        val cache = StreamCache<String>(capacity = 2, maxAgeMs = 1000) { 0 }
        cache.put("a", "1")
        cache.put("b", "2")
        cache.put("c", "3")
        assertNull(cache.get("a"))
        assertEquals("3", cache.get("c"))
    }

    @Test
    fun anExpiredUrlIsNotOfferedAgain() {
        var now = 0L
        val cache = StreamCache<String>(capacity = 3, maxAgeMs = 1000) { now }
        cache.put("a", "1")
        now = 999
        assertTrue(cache.contains("a"))
        now = 1001
        assertFalse(cache.contains("a"))
    }

    @Test
    fun aDownloadedCopyComesBeforeTheNetworkSources() {
        assertEquals(listOf(WatchSources.YTM, WatchSources.LOSSLESS), WatchSources.chain(downloaded = false))
        assertEquals(
            listOf(WatchSources.DOWNLOADED, WatchSources.YTM, WatchSources.LOSSLESS),
            WatchSources.chain(downloaded = true),
        )
    }

    @Test
    fun theDownloadsPlayerStepsLikeThePhonesOfflinePlayer() {
        assertEquals(1, nextIndex(0, 3, repeat = "off", ended = true))
        assertNull(nextIndex(2, 3, repeat = "off", ended = true))
        assertEquals(0, nextIndex(2, 3, repeat = "context", ended = true))
        assertEquals(2, nextIndex(2, 3, repeat = "track", ended = true))
        // A skip under repeat track still moves on.
        assertNull(nextIndex(2, 3, repeat = "track", ended = false))
    }

    @Test
    fun repeatCyclesAsTheWebPlayerDoes() {
        assertEquals("context", nextRepeat("off"))
        assertEquals("track", nextRepeat("context"))
        assertEquals("off", nextRepeat("track"))
    }

    @Test
    fun aDownloadIsNamedForWhatItHolds() {
        assertEquals("m4a", extensionFor("audio/mp4"))
        assertEquals("webm", extensionFor("audio/webm"))
        assertEquals("flac", extensionFor("audio/flac"))
        assertEquals("bin", extensionFor(null))
    }
}
