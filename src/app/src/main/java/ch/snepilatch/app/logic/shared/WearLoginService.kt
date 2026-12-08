package ch.snepilatch.app.logic.shared

import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import org.json.JSONObject

/**
 * Signs the watch app in: answers its login request with this phone's saved cookies, sent back to
 * the watch that asked and no other. The Data Layer only connects apps of the same package and
 * signing key, so nothing else can ask. A signed out phone answers with an empty payload.
 */
class WearLoginService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != WearLoginPaths.REQUEST) return
        val cookies = loadCookies(this)
        if (cookies == null) LokiLogger.w(TAG, "Watch ${event.sourceNodeId} asked to sign in, but this phone is signed out")
        val payload = cookies?.let { JSONObject(it).toString().toByteArray() } ?: ByteArray(0)
        val watch = event.sourceNodeId
        Wearable.getMessageClient(this).sendMessage(watch, WearLoginPaths.LOGIN, payload)
            .addOnSuccessListener { LokiLogger.i(TAG, "Sent the login to watch $watch (signedIn=${cookies != null})") }
            .addOnFailureListener { LokiLogger.w(TAG, "Login to watch $watch not sent: ${it.message}") }
    }

    private companion object {
        const val TAG = "WearLogin"
    }
}
