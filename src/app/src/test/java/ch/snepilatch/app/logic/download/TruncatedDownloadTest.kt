package ch.snepilatch.app.logic.download

import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** A cut-off download is never kept as a complete track (#1193). */
class TruncatedDownloadTest {

    private val payload = File.createTempFile("payload", null).apply { writeBytes(ByteArray(1000) { it.toByte() }) }
    private val part = mockk<Uri>()
    private val final = mockk<Uri>()

    @Before
    fun setUp() {
        mockkObject(DownloadFolder)
        every { DownloadFolder.createFile(any(), any()) } returns part
        every { DownloadFolder.openOutput(part) } returns ByteArrayOutputStream()
        every { DownloadFolder.delete(any()) } returns true
        every { DownloadFolder.rename(part, any()) } returns final
    }

    @After
    fun tearDown() {
        unmockkObject(DownloadFolder)
        payload.delete()
    }

    @Test
    fun aCopyThatLandsShortKeepsNothingUnderTheFinalName() {
        every { DownloadFolder.size(part) } returns 600L

        assertNull(DownloadFolder.writeFile("Artist - Song.opus", payload))
        verify(exactly = 0) { DownloadFolder.createFile("Artist - Song.opus", any()) }
        verify(exactly = 0) { DownloadFolder.rename(any(), any()) }
        verify { DownloadFolder.delete(part.toString()) }
    }

    @Test
    fun aCopyCutOffByAKillNeverHadTheFinalName() {
        every { DownloadFolder.openOutput(part) } returns object : java.io.OutputStream() {
            override fun write(b: Int) = throw IOException("killed")
        }

        assertNull(DownloadFolder.writeFile("Artist - Song.opus", payload))
        verify(exactly = 0) { DownloadFolder.createFile("Artist - Song.opus", any()) }
        // A generic type, or the provider appends an audio extension after ".part" and a scan imports it.
        verify { DownloadFolder.createFile("Artist - Song.opus.part", "application/octet-stream") }
        verify(exactly = 0) { DownloadFolder.rename(any(), any()) }
        verify { DownloadFolder.delete(part.toString()) }
    }

    @Test
    fun aWholeCopyIsRenamedToTheFinalName() {
        every { DownloadFolder.size(part) } returns 1000L

        assertEquals(final, DownloadFolder.writeFile("Artist - Song.opus", payload))
        verify { DownloadFolder.rename(part, "Artist - Song.opus") }
    }

    /** Two tracks can share an artist and a title; the second one is kept under a numbered name, as before. */
    @Test
    fun aNameThatIsTakenGetsANumber() {
        every { DownloadFolder.size(part) } returns 1000L
        every { DownloadFolder.rename(part, "Artist - Song.opus") } returns null
        every { DownloadFolder.rename(part, "Artist - Song (1).opus") } returns final

        assertEquals(final, DownloadFolder.writeFile("Artist - Song.opus", payload))
        verify(exactly = 0) { DownloadFolder.delete(any()) }
    }

    @Test
    fun aChunkLoopThatEndsShortFails() {
        val target = File.createTempFile("fetch", null)
        val chunks = ArrayDeque(listOf(ByteArray(10) { 1 }, ByteArray(0)))
        assertThrows(IOException::class.java) {
            TrackDownloader.fetchChunked(target, {}) { range -> body(range, chunks.removeFirst(), total = 20) }
        }
        target.delete()
    }

    @Test
    fun aChunkLoopThatReachesTheTotalSucceeds() {
        val target = File.createTempFile("fetch", null)
        val chunks = ArrayDeque(listOf(ByteArray(10) { 1 }, ByteArray(10) { 2 }))
        TrackDownloader.fetchChunked(target, {}) { range -> body(range, chunks.removeFirst(), total = 20) }
        assertArrayEquals(ByteArray(10) { 1 } + ByteArray(10) { 2 }, target.readBytes())
        target.delete()
    }

    private fun body(range: String, bytes: ByteArray, total: Long): TrackDownloader.Body {
        val start = range.removePrefix("bytes=").substringBefore('-').toLong()
        return TrackDownloader.Body(
            Response.Builder()
                .request(Request.Builder().url("https://cdn.example/track").build())
                .protocol(Protocol.HTTP_1_1)
                .code(206)
                .message("Partial Content")
                .header("Content-Range", "bytes $start-${start + bytes.size - 1}/$total")
                .body(bytes.toResponseBody())
                .build()
        )
    }
}
