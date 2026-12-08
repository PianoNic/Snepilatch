package ch.snepilatch.app.logic.playback.engine

/**
 * Where [widevineWithCertificate] reads the install's Widevine origin from. Each app keeps the origin
 * in its own settings and plugs its reader in here at startup; until then the CDM gets no origin.
 */
object WidevineOrigin {
    @Volatile var provider: () -> String? = { null }
}
