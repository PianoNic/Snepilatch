package ch.snepilatch.app.logic.shared

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.net.URI

data class UpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val downloadUrl: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val isPrerelease: Boolean
)

/**
 * [STABLE] only surfaces full GitHub releases. [NIGHTLY] also surfaces prereleases (nightly
 * builds tagged `vX.Y.Z-nightly.N`), which are unreviewed and opt-in at the user's own risk —
 * see [ch.snepilatch.app.logic.shared.AppSettings.updateChannel].
 */
enum class UpdateChannel { STABLE, NIGHTLY }

object UpdateService {

    private const val TAG = "UpdateService"

    // The list endpoint (not /releases/latest, which never returns a prerelease) so the
    // nightly channel can see prereleases too. Not strictly newest-first: see [newest].
    private const val GITHUB_API_URL =
        "https://api.github.com/repos/PianoNic/Snepilatch/releases"
    private const val DISMISSED_KEY = "dismissed_update_version"
    private const val UPDATES_DIR = "updates"

    internal val client = OkHttpClient()

    /** The repo's releases, newest first, as GitHub lists them. Throws on a failed request; call on IO. */
    internal fun fetchReleases(): JSONArray {
        val request = Request.Builder()
            .url(GITHUB_API_URL)
            .header("Accept", "application/vnd.github+json")
            .build()
        val response = client.newCall(request).execute()
        if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
        return JSONArray(response.body?.string() ?: "[]")
    }

    suspend fun checkForUpdates(
        context: Context,
        channel: UpdateChannel = UpdateChannel.STABLE
    ): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val currentVersion = context.packageManager
                .getPackageInfo(context.packageName, 0).versionName ?: return@withContext null

            val releases = fetchReleases()
            val candidates = (0 until releases.length())
                .map { releases.getJSONObject(it) }
                .filter { release ->
                    !release.optBoolean("draft", false) &&
                        (channel == UpdateChannel.NIGHTLY || !release.optBoolean("prerelease", false))
                }
            val json = newest(candidates) { it.optString("tag_name", "").removePrefix("v") } ?: return@withContext null

            val latestVersion = json.optString("tag_name", "").removePrefix("v")

            if (!isNewerVersion(currentVersion, latestVersion)) return@withContext null

            // Find APK asset
            val assets = json.optJSONArray("assets") ?: return@withContext null
            var downloadUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                if (asset.getString("name").endsWith(".apk")) {
                    downloadUrl = asset.getString("browser_download_url")
                    break
                }
            }

            if (downloadUrl == null) return@withContext null

            UpdateInfo(
                currentVersion = currentVersion,
                latestVersion = latestVersion,
                downloadUrl = downloadUrl,
                releaseNotes = json.optString("body", ""),
                htmlUrl = json.optString("html_url", ""),
                isPrerelease = json.optBoolean("prerelease", false)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed: ${e.message}")
            null
        }
    }

    /** A version's dot-separated numeric core, plus its nightly ordinal if it's a `-nightly.N` build. */
    private data class ParsedVersion(val core: List<Int>, val nightly: Int?)

    private fun parseVersion(version: String): ParsedVersion {
        val core = version.substringBefore("-")
            .replace(Regex("[^0-9.]"), "")
            .split(".")
            .map { it.toIntOrNull() ?: 0 }
        val nightly = if (version.contains("-nightly.")) {
            version.substringAfterLast("-nightly.").toIntOrNull()
        } else {
            null
        }
        return ParsedVersion(core, nightly)
    }

    /**
     * Semver-correct ordering: a nightly build ranks below the full release of the same core
     * version (e.g. 2.9.80-nightly.3 < 2.9.80), and among nightlies of the same core version the
     * higher ordinal wins. A naive positional-parts comparison would get this backwards, since a
     * longer dot-list otherwise reads as "more precise" rather than "prerelease of".
     */
    /**
     * The highest version of [items], not the first: GitHub orders releases cut on the same day by
     * tag name as text, so `nightly.9` comes before `nightly.11` in its list (#1293).
     */
    internal fun <T> newest(items: List<T>, version: (T) -> String): T? =
        items.reduceOrNull { best, item -> if (isNewerVersion(version(best), version(item))) item else best }

    private fun isNewerVersion(current: String, latest: String): Boolean {
        try {
            val c = parseVersion(current)
            val l = parseVersion(latest)

            for (i in 0 until maxOf(c.core.size, l.core.size)) {
                val cv = c.core.getOrElse(i) { 0 }
                val lv = l.core.getOrElse(i) { 0 }
                if (lv != cv) return lv > cv
            }

            return when {
                c.nightly == null -> false
                l.nightly == null -> true
                else -> l.nightly > c.nightly
            }
        } catch (e: Exception) {
            Log.w(TAG, "Version comparison failed: $e")
        }
        return false
    }

    suspend fun downloadApk(
        context: Context,
        url: String,
        onProgress: (Float) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        if (!isGithubDownload(url)) {
            Log.w(TAG, "Update not downloaded: not a GitHub download")
            return@withContext null
        }
        try {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/octet-stream")
                .build()

            val response = client.newCall(request).execute()
            if (!response.isSuccessful) return@withContext null

            val body = response.body ?: return@withContext null
            val totalBytes = body.contentLength()
            val file = File(File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }, "snepilatch-update.apk")

            file.outputStream().use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Long = 0
                    var read: Int
                    var lastPct = -1
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        bytesRead += read
                        if (totalBytes > 0) {
                            // Emit only when the whole-percent changes, collapsing thousands of
                            // per-8KB progress writes/recompositions to ~100. The final iteration
                            // (bytesRead == totalBytes -> pct 100) still fires the terminal 1.0.
                            val pct = (bytesRead * 100 / totalBytes).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(bytesRead.toFloat() / totalBytes)
                            }
                        }
                    }
                }
            }
            if (!isOwnBuild(context, file)) {
                Log.w(TAG, "Downloaded update is not this app or not signed like it, deleted")
                file.delete()
                return@withContext null
            }
            file
        } catch (e: Exception) {
            Log.e(TAG, "Download failed: ${e.message}")
            null
        }
    }

    /** Release assets come from github.com over https; anything else is not downloaded (#1207). */
    internal fun isGithubDownload(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.host == "github.com"
    }

    /**
     * The archive must be this app, and from Android 9 on signed with the same certificate, before
     * the installer is opened (#1207). Android refuses another signer anyway; this keeps a foreign
     * package, which would install as a new app, from ever reaching the prompt.
     */
    private fun isOwnBuild(context: Context, file: File): Boolean {
        val pm = context.packageManager
        val wantsSigners = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val flags = if (wantsSigners) PackageManager.GET_SIGNING_CERTIFICATES else 0
        val archive = pm.archiveInfo(file.path, flags) ?: return false
        if (archive.packageName != context.packageName) return false
        if (!wantsSigners) return true
        val installed = pm.installedInfo(context.packageName, flags)
        val theirs = signers(archive.signingInfo)
        return theirs.isNotEmpty() && theirs == signers(installed.signingInfo)
    }

    private fun signers(info: SigningInfo?): Set<String> {
        if (info == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return emptySet()
        val certs = if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        return certs.orEmpty().map { it.toCharsString() }.toSet()
    }

    private fun PackageManager.archiveInfo(path: String, flags: Int): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            getPackageArchiveInfo(path, flags)
        }

    private fun PackageManager.installedInfo(name: String, flags: Int): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getPackageInfo(name, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            getPackageInfo(name, flags)
        }

    /**
     * Returns false (and sends the user to the "install unknown apps" setting instead of
     * installing) when the permission isn't granted yet — without this check the install
     * intent still opens, but the system installer silently blocks it instead.
     */
    fun installApk(context: Context, file: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
            return false
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        context.startActivity(intent)
        return true
    }

    fun getDismissedVersion(context: Context): String? {
        return context.getSharedPreferences("updates", Context.MODE_PRIVATE)
            .getString(DISMISSED_KEY, null)
    }

    fun dismissVersion(context: Context, version: String) {
        context.getSharedPreferences("updates", Context.MODE_PRIVATE)
            .edit().putString(DISMISSED_KEY, version).apply()
    }
}
