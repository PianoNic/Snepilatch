package ch.snepilatch.wear

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // In the foreground, so the player service may start; Media3 keeps it there while it plays.
        startService(Intent(this, WatchPlaybackService::class.java))
        val cookies = WatchPrefs.loadCookies(this) ?: WatchPrefs.importDevCookieFile(this)
        if (cookies != null) WatchPlayback.start(this, cookies)
        setContent { WatchApp() }
    }
}
