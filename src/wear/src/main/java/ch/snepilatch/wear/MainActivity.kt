package ch.snepilatch.wear

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import androidx.wear.ambient.AmbientLifecycleObserver
import ch.snepilatch.app.logic.shared.LokiLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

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
        WatchEq.importDevFile(this)
        val cookies = WatchPrefs.loadCookies(this) ?: WatchPrefs.importDevCookieFile(this)
        if (cookies != null) WatchPlayback.start(this, cookies)
        handle(intent)
        setContent {
            val isAmbient by ambient.collectAsStateWithLifecycle()
            WatchApp(isAmbient)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /** The tile's Liked Songs button: plays it once Connect is up. */
    private fun handle(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_PLAY_LIKED, false) != true) return
        intent.removeExtra(EXTRA_PLAY_LIKED)
        lifecycleScope.launch {
            WatchPlayback.status.first { it == WatchPlayback.Status.READY }
            LokiLogger.i("WearTile", "Playing Liked Songs from the tile")
            WatchLibrary.playAll(WatchLibrary.LIKED_URI, shuffle = false)
        }
    }

    companion object {
        const val EXTRA_PLAY_LIKED = "play_liked"
    }
}
