package ch.snepilatch.wear

import android.media.MediaDrm
import android.media.NotProvisionedException
import androidx.media3.common.C
import ch.snepilatch.app.logic.playback.engine.WidevineOrigin
import ch.snepilatch.app.logic.shared.LokiLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether this watch can play Spfy at all: every stream is Widevine encrypted, and a watch may have
 * only L3 or no Widevine. Checked once at startup; nothing plays when it is missing.
 */
object WatchDrm {
    private const val TAG = "WearDrm"

    private val supportedFlow = MutableStateFlow<Boolean?>(null)

    /** Null until checked, then whether Widevine is there. */
    val supported: StateFlow<Boolean?> = supportedFlow

    /** Blocking: MediaDrm calls go to the DRM service. Run off the main thread. */
    fun check() {
        val uuid = C.WIDEVINE_UUID
        if (!MediaDrm.isCryptoSchemeSupported(uuid)) {
            LokiLogger.e(TAG, "widevine=false, this watch cannot play protected audio")
            supportedFlow.value = false
            return
        }
        runCatching {
            MediaDrm(uuid).use { drm ->
                // The origin the player's CDM licenses with, so "provisioned" is about that origin.
                WidevineOrigin.provider()?.let { origin -> runCatching { drm.setPropertyString("origin", origin) } }
                val level = drm.getPropertyString("securityLevel")
                val vendor = drm.getPropertyString(MediaDrm.PROPERTY_VENDOR)
                val version = drm.getPropertyString(MediaDrm.PROPERTY_VERSION)
                LokiLogger.i(TAG, "widevine=true level=$level provisioned=${isProvisioned(drm)} vendor=$vendor version=$version")
            }
        }.onFailure { LokiLogger.e(TAG, "Widevine check failed: ${it.message}") }
        // A failing probe is no proof the CDM is missing; the player still tries and logs what happens.
        supportedFlow.value = true
    }

    private fun isProvisioned(drm: MediaDrm): Boolean = try {
        drm.closeSession(drm.openSession())
        true
    } catch (_: NotProvisionedException) {
        false
    }
}
