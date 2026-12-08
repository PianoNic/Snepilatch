package ch.snepilatch.wear

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.wear.ambient.AmbientLifecycleObserver
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private val ambient = MutableStateFlow(false)

    // Ambient keeps the app on the screen in a minimal, still view instead of the watch face. The
    // screen is never held on: playback lives in the service.
    private val ambientObserver = AmbientLifecycleObserver(
        this,
        object : AmbientLifecycleObserver.AmbientLifecycleCallback {
            override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
                ambient.value = true
            }

            override fun onExitAmbient() {
                ambient.value = false
            }
        },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(ambientObserver)
        // In the foreground, so the player service may start; Media3 keeps it there while it plays.
        startService(Intent(this, WatchPlaybackService::class.java))
        val cookies = WatchPrefs.loadCookies(this) ?: WatchPrefs.importDevCookieFile(this)
        if (cookies != null) WatchPlayback.start(this, cookies)
        setContent {
            val isAmbient by ambient.collectAsState()
            WatchApp(isAmbient)
        }
    }
}
