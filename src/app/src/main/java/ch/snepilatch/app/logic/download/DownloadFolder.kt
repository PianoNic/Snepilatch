package ch.snepilatch.app.logic.download

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import ch.snepilatch.app.logic.shared.LokiLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.io.OutputStream
import ch.snepilatch.app.logic.shared.AppSettings

/**
 * The folder the user picked for downloads, and file creation inside it.
 *
 * A SAF tree rather than app storage, because the files are meant to be the user's: they can browse
 * them, copy them off, and delete them. Deleting from underneath us is expected, which is what
 * [Downloads.prune] is for.
 */
object DownloadFolder {

    private const val TAG = "DownloadFolder"
    private const val PREF_KEY = "download_folder_uri"
    private const val COPY_BUFFER = 64 * 1024
    private const val MAX_SAME_NAME = 9

    private var appContext: Context? = null

    private val _folder = MutableStateFlow<Uri?>(null)
    val folder: StateFlow<Uri?> = _folder.asStateFlow()

    /** True once a folder is picked; downloading is blocked until then. */
    val isConfigured: Boolean get() = _folder.value != null

    fun load(context: Context) {
        appContext = context.applicationContext
        val saved = prefs(context).getString(PREF_KEY, null) ?: return
        val uri = Uri.parse(saved)
        // The grant is lost if the user clears it in system settings or the volume is gone.
        val held = context.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isWritePermission
        }
        _folder.value = if (held) uri else null
        if (!held) LokiLogger.w(TAG, "lost permission for $uri, folder needs picking again")
    }

    /** Persists the tree the user picked and takes a lasting grant on it. */
    fun setFolder(uri: Uri, context: Context) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
            .onFailure { LokiLogger.e(TAG, "could not persist permission: ${it.message}") }
        prefs(context).edit().putString(PREF_KEY, uri.toString()).apply()
        _folder.value = uri
        LokiLogger.i(TAG, "download folder set")
        // Files already in it, from before a reinstall, come back into the index instead of being fetched twice.
        FolderScan.start(context)
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(PREF_KEY).apply()
        _folder.value = null
    }

    /** Creates a file in the chosen folder, returning its document uri. */
    fun createFile(name: String, mimeType: String): Uri? {
        val ctx = appContext ?: return null
        val tree = _folder.value ?: return null
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        // createDocument reports failure by returning null rather than throwing, so both paths log.
        return runCatching {
            DocumentsContract.createDocument(ctx.contentResolver, parent, mimeType, name)
        }.getOrElse {
            LokiLogger.e(TAG, "createDocument threw for $name: ${it.message}")
            null
        }.also { created ->
            if (created == null) LokiLogger.e(TAG, "createDocument returned null for '$name' ($mimeType)")
        }
    }

    /**
     * Creates [name] holding [payload]'s bytes, returning its document uri, or null when it was not written
     * whole. The copy goes to a ".part" name, which no listing of the folder takes for audio, and is renamed
     * only after its size matches: a copy cut off by a process kill would otherwise sit under the final name,
     * and a folder scan would import it as a complete track (#1193).
     */
    fun writeFile(name: String, payload: File): Uri? {
        // A typed document gets that type's extension appended by the provider; the generic type keeps ".part"
        // last. After the rename the provider types the file by its extension.
        val part = createFile("$name.part", "application/octet-stream") ?: return null
        var kept: Uri? = null
        try {
            val sink = openOutput(part) ?: throw IOException("no output stream")
            sink.use { payload.inputStream().use { source -> source.copyTo(it, COPY_BUFFER) } }
            // A provider that reports no size cannot be checked; the rename still keeps a kill from being kept.
            val size = size(part)
            if (size == null || size == payload.length()) kept = renameToFree(part, name)
            if (kept == null) LokiLogger.e(TAG, "$name not kept: $size of ${payload.length()} bytes, or the rename failed")
        } catch (e: IOException) {
            LokiLogger.e(TAG, "writing $name into the folder failed: ${e.message}")
        } finally {
            if (kept == null) delete(part.toString())
        }
        return kept
    }

    /** The document's size as its provider reports it, or null when it reports none. */
    fun size(documentUri: Uri): Long? {
        val ctx = appContext ?: return null
        return runCatching {
            ctx.contentResolver.query(documentUri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
        }.getOrNull()
    }

    /**
     * [name], or the first free "name (n)" when it is taken: a provider numbers a file it creates under a
     * taken name but refuses a rename onto one, and a second track of the same artist and title is no error.
     */
    private fun renameToFree(part: Uri, name: String): Uri? {
        val base = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.')
        return (sequenceOf(name) + (1..MAX_SAME_NAME).asSequence().map { "$base ($it).$extension" })
            .firstNotNullOfOrNull { rename(part, it) }
    }

    /** Renames the document, returning its uri afterwards, or null when the provider refused. */
    fun rename(documentUri: Uri, name: String): Uri? {
        val ctx = appContext ?: return null
        return runCatching { DocumentsContract.renameDocument(ctx.contentResolver, documentUri, name) }.getOrNull()
    }

    fun openOutput(documentUri: Uri): OutputStream? {
        val ctx = appContext ?: return null
        return runCatching { ctx.contentResolver.openOutputStream(documentUri) }.getOrNull()
    }

    /**
     * Whether the document is still there, or null when that cannot be determined: before [load] has
     * run, or when the query itself fails.
     *
     * The distinction matters because callers drop the index row on a false. Reporting "gone" for a
     * check that never ran deletes downloads the user still has, which is exactly what happened when
     * playback resolved before startup had wired the context up.
     */
    fun exists(documentUri: String): Boolean? {
        val ctx = appContext ?: return null
        return runCatching {
            ctx.contentResolver.query(
                Uri.parse(documentUri),
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null, null, null
            ).use { it != null && it.moveToFirst() }
        }.getOrElse { if (isMissingFile(it)) false else null }
    }

    /**
     * The storage provider answers a query for a deleted file with an exception rather than an empty
     * cursor: a FileNotFoundException, or one wrapped as "Failed to determine if … is child of …:
     * java.io.FileNotFoundException: Missing file" (#954). That is a definite "gone"; anything else stays
     * inconclusive.
     */
    internal fun isMissingFile(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.any { it is java.io.FileNotFoundException } ||
            e.message?.contains("java.io.FileNotFoundException") == true

    fun delete(documentUri: String): Boolean {
        val ctx = appContext ?: return false
        return runCatching {
            DocumentsContract.deleteDocument(ctx.contentResolver, Uri.parse(documentUri))
        }.getOrDefault(false)
    }

    /** Filesystem-safe "Artist - Title", since the name lands in a folder the user browses. */
    fun fileName(title: String, artist: String, extension: String): String {
        val base = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" - ")
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .take(120)
        return if (base.isBlank()) "track.$extension" else "$base.$extension"
    }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(ch.snepilatch.app.logic.shared.AppSettings.PREFS, Context.MODE_PRIVATE)
}
