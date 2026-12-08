package ch.snepilatch.wear

import android.content.Context
import ch.snepilatch.app.logic.shared.LokiLogger
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * The watch's own app-private store: the login cookies the phone sent (a flat JSON object of
 * cookie name to value, the shape the phone's CookieManager keeps), the Connect device id and the
 * Widevine origin. Plain SharedPreferences, as on the phone.
 */
object WatchPrefs {
    private const val PREFS = "watch_prefs"
    private const val KEY_COOKIES = "cookies"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_ORIGIN = "widevine_origin"
    private const val DEVICE_ID_BYTES = 20
    private const val ORIGIN_BYTES = 16
    private const val DEV_COOKIE_FILE = "cookies.json"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadCookies(ctx: Context): Map<String, String>? =
        prefs(ctx).getString(KEY_COOKIES, null)?.let(::parseCookies)

    fun saveCookies(ctx: Context, cookies: Map<String, String>) {
        prefs(ctx).edit().putString(KEY_COOKIES, JSONObject(cookies).toString()).apply()
    }

    fun clearCookies(ctx: Context) {
        prefs(ctx).edit().remove(KEY_COOKIES).apply()
    }

    /** A flat `{name: value}` object, or null when it is not one or has no `sp_dc`. */
    fun parseCookies(json: String): Map<String, String>? = runCatching {
        val obj = JSONObject(json)
        obj.keys().asSequence().associateWith { obj.getString(it) }
    }.getOrNull()?.takeIf { it["sp_dc"] != null }

    /**
     * Dev builds only, for an emulator that has no phone to sign in through: a flat `{name: value}`
     * JSON file at `getExternalFilesDir(null)/cookies.json` (the phone's CookieManager shape) is taken
     * as the login once, then deleted. Prod builds never read it.
     */
    fun importDevCookieFile(ctx: Context): Map<String, String>? {
        if (BuildConfig.FLAVOR != "dev") return null
        val file = ctx.getExternalFilesDir(null)?.let { File(it, DEV_COOKIE_FILE) }?.takeIf { it.isFile } ?: return null
        val cookies = parseCookies(file.readText())
        file.delete()
        if (cookies == null) {
            LokiLogger.w("WearLogin", "cookies.json is not a flat {name: value} object with sp_dc, ignored and deleted")
            return null
        }
        saveCookies(ctx, cookies)
        LokiLogger.i("WearLogin", "imported cookies from file")
        return cookies
    }

    /** The same Connect device id every launch, so a new registration replaces the last one. */
    fun deviceId(ctx: Context): String = stored(ctx, KEY_DEVICE_ID) { hex(DEVICE_ID_BYTES, "%02x") }

    /** The Widevine origin for the life of the install, in Chrome's shape (32 uppercase hex chars). */
    fun widevineOrigin(ctx: Context): String = stored(ctx, KEY_ORIGIN) { hex(ORIGIN_BYTES, "%02X") }

    private fun stored(ctx: Context, key: String, create: () -> String): String {
        val prefs = prefs(ctx)
        prefs.getString(key, null)?.let { return it }
        return create().also { prefs.edit().putString(key, it).apply() }
    }

    private fun hex(bytes: Int, format: String): String =
        ByteArray(bytes).also { SecureRandom().nextBytes(it) }.joinToString("") { format.format(it) }
}
