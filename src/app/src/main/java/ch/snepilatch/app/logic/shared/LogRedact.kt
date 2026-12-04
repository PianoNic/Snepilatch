package ch.snepilatch.app.logic.shared

import java.net.URI
import java.security.MessageDigest

/**
 * Values that may go into a log line, which can leave the device through the log endpoint (#1205).
 */
object LogRedact {
    private const val TOKEN_SHOWN = 4
    private const val ACCOUNT_HASH_CHARS = 8

    /** A page address as host and path: the query string of the sign-in flow carries the address typed in. */
    fun url(url: String?): String {
        if (url == null) return "null"
        val parsed = runCatching { URI(url) }.getOrNull() ?: return "<unparsable url>"
        return (parsed.host ?: "") + (parsed.rawPath ?: "")
    }

    /** A jam join token, or a link that ends in one, as its first characters: enough to tell two apart. */
    fun token(token: String?): String {
        if (token.isNullOrEmpty()) return "none"
        val last = token.substringBefore('?').trimEnd('/').substringAfterLast('/')
        return last.take(TOKEN_SHOWN) + "…"
    }

    /** An account as a short hash: the same account reads the same in every line, the name never shows. */
    fun account(name: String?): String {
        if (name.isNullOrEmpty()) return "none"
        val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray())
        return "acct-" + digest.joinToString("") { "%02x".format(it) }.take(ACCOUNT_HASH_CHARS)
    }
}
