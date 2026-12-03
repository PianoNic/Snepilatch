package ch.snepilatch.app.logic.shared

import android.webkit.CookieManager
import android.webkit.WebStorage

/**
 * The login WebView's own cookies and web storage. They outlive the app's saved cookies, so a
 * sign-in would stay on disk after sign-out. Call on the main thread; swapped in tests, where
 * android.webkit cannot run.
 */
object WebLoginStore {
    internal var clear: () -> Unit = {
        // The system WebView can be missing or mid-update. A sign-out must still go through then.
        runCatching {
            val cookies = CookieManager.getInstance()
            cookies.removeAllCookies { cookies.flush() }
            WebStorage.getInstance().deleteAllData()
        }.onFailure { LokiLogger.w("WebLoginStore", "could not clear the WebView's store: ${it.message}") }
    }
}
