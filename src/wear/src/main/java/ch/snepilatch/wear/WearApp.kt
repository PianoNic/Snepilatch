package ch.snepilatch.wear

import android.app.Application
import android.provider.Settings
import ch.snepilatch.app.logic.shared.LokiLogger
import kotify.utils.LogBackend
import kotify.utils.Logger

class WearApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.LOKI_ENDPOINT.isNotBlank()) {
            LokiLogger.init(
                endpoint = BuildConfig.LOKI_ENDPOINT,
                appName = "snepilatch-wear",
                deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID),
                appVersion = BuildConfig.VERSION_NAME,
            )
        }
        Logger.setLogBackend(object : LogBackend {
            // Off on the watch even in debug builds: Kotify's debug lines are frequent, and the CPU is small.
            override var isDebugEnabled: Boolean = false
            override fun info(msg: String) { LokiLogger.i("Kotify", msg) }
            override fun error(msg: String) { LokiLogger.e("Kotify", msg) }
            override fun debug(msg: String) { if (isDebugEnabled) LokiLogger.d("Kotify", msg) }
        })
        WatchOutput.watch(this)
        WatchAudio.init(this)
        WatchEq.init(this)
        WatchPlayback.init(this)
        WatchStream.init(this)
        WatchDownloads.init(this)
        WatchDownloads.schedule()
    }
}
