package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.Screen
import ch.snepilatch.app.logic.shared.AppSettings
import ch.snepilatch.app.logic.shared.LokiLogger

/** In-app EQ on: our screen owns the curve. Off: hand the user to their external EQ app. */
fun PlaybackViewModel.openEqualizer(context: android.content.Context) {
    if (AppSettings.eqInApp) {
        navigateTo(Screen.EQUALIZER)
        return
    }
    try {
        context.startActivity(
            android.content.Intent(android.media.audiofx.AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)
                .putExtra(android.media.audiofx.AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
                .putExtra(
                    android.media.audiofx.AudioEffect.EXTRA_CONTENT_TYPE,
                    android.media.audiofx.AudioEffect.CONTENT_TYPE_MUSIC
                )
        )
    } catch (e: Exception) {
        // No system EQ panel on this device; our own screen is the only thing we can offer.
        LokiLogger.w("PlaybackVM", "No external EQ panel: ${e.message}")
        navigateTo(Screen.EQUALIZER)
    }
}
