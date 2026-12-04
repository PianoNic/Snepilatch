package ch.snepilatch.app.logic.download

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * The startup count only lists the folder; reading each file to fix its name took ~20 s on a few
 * thousand files after every launch (#1211). The migration still fixes the names.
 */
class FolderScanStartupTest {

    private val fileUri = mockk<Uri> { every { this@mockk.toString() } returns "content://tree/doc/song.mp3" }
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val editor = mockk<SharedPreferences.Editor>(relaxed = true)
    private val ctx = mockk<Context>(relaxed = true)

    @Before
    fun setUp() {
        val prefs = mockk<SharedPreferences>(relaxed = true) {
            every { getStringSet(any(), any()) } returns emptySet()
            every { getInt(any(), any()) } returns 0
            every { edit() } returns editor
        }
        every { editor.putInt(any(), any()) } returns editor
        every { editor.putStringSet(any(), any()) } returns editor
        every { ctx.applicationContext } returns ctx
        every { ctx.contentResolver } returns resolver
        every { ctx.getSharedPreferences(any(), any()) } returns prefs

        mockkObject(DownloadFolder)
        every { DownloadFolder.folder } returns MutableStateFlow(mockk<Uri>())
        mockkStatic(DocumentsContract::class)
        every { DocumentsContract.getTreeDocumentId(any()) } returns "tree"
        every { DocumentsContract.buildChildDocumentsUriUsingTree(any(), any()) } returns mockk()
        every { DocumentsContract.buildDocumentUriUsingTree(any(), any()) } returns fileUri
        every { DocumentsContract.renameDocument(any(), any(), any()) } returns mockk()

        // Indexed and tagged, so the migration has nothing to match or tag and only the name is left to fix.
        mockkObject(Downloads)
        every { Downloads.rows } returns MutableStateFlow(listOf(indexedRow()))
        every { Downloads.put(any()) } just runs

        every { resolver.query(any(), any(), any(), any(), any()) } answers { folderListing() }
        // An MP4 saved under a .mp3 name (#968).
        every { resolver.openInputStream(any()) } answers {
            ByteArrayInputStream("\u0000\u0000\u0000\u001Cftypiso8".toByteArray(Charsets.ISO_8859_1) + ByteArray(64))
        }
    }

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun `the startup count lists the folder without opening a file`() {
        FolderScan.check(ctx)

        verify(timeout = 5_000) { editor.putInt("folder_unindexed_notified", 0) }
        verify(atLeast = 1) { resolver.query(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { resolver.openInputStream(any()) }
        verify(exactly = 0) { DocumentsContract.renameDocument(any(), any(), any()) }
    }

    @Test
    fun `the migration still gives a mislabelled file its format's name`() {
        FolderScan.migrate(ctx)

        verifyRenamedAndCounted()
    }

    @Test
    fun `picking a folder still gives a mislabelled file its format's name`() {
        FolderScan.start(ctx)

        verifyRenamedAndCounted()
    }

    /** Waits for the count that follows the rename, so the run is over before the mocks are taken away. */
    private fun verifyRenamedAndCounted() {
        verify(timeout = 5_000) { DocumentsContract.renameDocument(resolver, fileUri, "song.m4a") }
        verify(timeout = 5_000) { editor.putInt("folder_unindexed_notified", any()) }
    }

    private fun folderListing(): Cursor {
        var rows = 1
        return mockk(relaxed = true) {
            every { moveToNext() } answers { rows-- > 0 }
            every { getString(0) } returns "doc"
            every { getString(1) } returns "song.mp3"
            every { getString(2) } returns "audio/mpeg"
            every { getLong(3) } returns 1_000L
        }
    }

    private fun indexedRow() = DownloadedTrack(
        trackUri = "spotify:track:5u7QargOKXO82nXcAU9s8L",
        documentUri = fileUri.toString(),
        source = "test",
        provider = null,
        mimeType = "audio/mpeg",
        coverUrl = null,
        contextUri = null,
        contextName = null,
        contextType = null,
        sizeBytes = 1_000L,
        title = "Song",
        artist = "Band",
        downloadedAt = 0L,
        idTagged = true,
        tagsChecked = true,
    )
}
