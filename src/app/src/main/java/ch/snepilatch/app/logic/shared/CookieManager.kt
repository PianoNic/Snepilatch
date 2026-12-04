package ch.snepilatch.app.logic.shared

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

private const val PREFS_NAME = "kotify_prefs"
private const val COOKIES_KEY = "spotify_cookies"
private const val WEB_PLAYER_HOST = "open.spotify.com"
private const val HTTPS_PORT = 443

/** The fixed origin the login cookies are read for, whatever page the WebView ended on. */
const val WEB_PLAYER_ORIGIN = "https://$WEB_PLAYER_HOST"

// OkHttp parses like a browser does, so an address the WebView reports is never rejected for
// characters it leaves unencoded, and scheme and host come back lowercased.
fun isLoginFinishedUrl(url: String): Boolean = url.toHttpUrlOrNull()
    ?.let { it.scheme == "https" && it.host == WEB_PLAYER_HOST && it.port == HTTPS_PORT }
    ?: false

fun parseCookieString(cookieStr: String): Map<String, String> = cookieStr.split(";")
    .map { it.split("=", limit = 2).map(String::trim) }
    .filter { it.size == 2 && it[0].isNotEmpty() }
    .associate { (key, value) -> key to value }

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
