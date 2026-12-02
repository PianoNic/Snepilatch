package ch.snepilatch.app.logic.shared

import android.content.Context
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException

private const val PREFS_NAME = "kotify_prefs"
private const val COOKIES_KEY = "spotify_cookies"
private const val WEB_PLAYER_HOST = "open.spotify.com"

/** The fixed origin the login cookies are read for, whatever page the WebView ended on. */
const val WEB_PLAYER_ORIGIN = "https://$WEB_PLAYER_HOST"

fun isLoginFinishedUrl(url: String): Boolean = try {
    val uri = URI(url)
    uri.scheme == "https" && uri.host == WEB_PLAYER_HOST
} catch (_: URISyntaxException) {
    false
}

fun parseCookieString(cookieStr: String): Map<String, String> = cookieStr.split(";")
    .map { it.split("=", limit = 2) }
    .filter { it.size == 2 }
    .associate { (key, value) -> key.trim() to value.trim() }

fun saveCookies(context: Context, cookies: Map<String, String>) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val json = JSONObject(cookies).toString()
    prefs.edit().putString(COOKIES_KEY, json).apply()
}

fun loadCookies(context: Context): Map<String, String>? {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val json = prefs.getString(COOKIES_KEY, null) ?: return null
    return try {
        val obj = JSONObject(json)
        obj.keys().asSequence().associateWith { obj.getString(it) }
    } catch (_: Exception) { null }
}

fun clearCookies(context: Context) {
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit().remove(COOKIES_KEY).apply()
}
