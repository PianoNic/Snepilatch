package ch.snepilatch.app.logic.shared

import android.content.Context
import ch.snepilatch.app.data.PlayerShortcut
import ch.snepilatch.app.logic.playback.MusicPlaybackService
import ch.snepilatch.app.logic.playback.engine.WidevineOrigin
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Process-scoped store for the persisted user settings (like [ch.snepilatch.app.logic.shared.SessionHolder]
 * / [Navigator]). Owns the setting [MutableStateFlow]s, their SharedPreferences persistence, the
 * region resolution, and the setters — including their side effects (notification-button push to the
 * service, locale change). [PlaybackViewModel] reads the playback-relevant ones (audio source, region,
 * canvas toggle) in the stream-resolution path; the UI reads/writes here directly.
 *
 * `canvasUrl` is NOT here — it's the current track's video URL (playback-derived, not persisted), so
 * it stays on [PlaybackViewModel]; `setCanvasEnabled` there wraps [setCanvasEnabled] to also clear it.
 */
object AppSettings {

    const val PREFS = "kotify_prefs"
    private const val TAG = "AppSettings"

    // Equalizer modes; see [eqMode].
    const val EQ_OFF = "off"
    const val EQ_IN_APP = "inapp"
    const val EQ_EXTERNAL = "external"

    // Audio source ids for [preferredAudioSource]; null means Spfy's own CDN.
    const val SOURCE_LOSSLESS = "lossless"
    const val SOURCE_YTM = "ytm"

    // Spfy's own CDN in [sourceOrder], where every source needs a name.
    const val SOURCE_SPFY = "spotify"

    @Volatile private var appContext: Context? = null

    // Audio source: null = Spfy (default), [SOURCE_LOSSLESS] = third-party FLAC chain,
    // [SOURCE_YTM] = YouTube Music (ch.snepilatch.app.logic.playback.YouTubeMusicSource).
    val preferredAudioSource = MutableStateFlow<String?>(null)

    // The sources a track is tried on, in order, until one has it (#1132). Only the switched-on ones;
    // the first is also [preferredAudioSource], which decides how a track is played and reported.
    val sourceOrder = MutableStateFlow(listOf(SOURCE_SPFY))

    // Which source downloads fetch from, kept apart from [preferredAudioSource] so the files can be
    // FLAC while streaming stays on YouTube Music, or the other way round. Spfy is not an option:
    // its stream is Widevine and the saved bytes would not play.
    val downloadSource = MutableStateFlow(SOURCE_YTM)

    // Keep a track once it has actually been listened through, by encoding the audio that was
    // already decoded to play it rather than fetching the song again. Off by default: it holds the
    // decoded track in memory while it plays, and spends storage on its own.
    val autoSaveListened = MutableStateFlow(false)

    // Lyrics animation direction for line-synced (non word-synced): "vertical" or "horizontal"
    val lyricsAnimDirection = MutableStateFlow("vertical")

    // Language preference: "system", "en", "de", "ru", "gsw"
    val appLanguage = MutableStateFlow("system")

    // Notification button preferences: "like", "shuffle", "repeat"
    val notificationLeftButton = MutableStateFlow("repeat")
    val notificationRightButton = MutableStateFlow("like")

    // Content region for CDN resolution
    val contentRegion = MutableStateFlow("nearest")

    // Update channel: [CHANNEL_STABLE] (default) only surfaces full releases; [CHANNEL_NIGHTLY]
    // also surfaces GitHub prereleases (nightly builds), which are unreviewed and opt-in at the
    // user's own risk. See UpdateService.UpdateChannel.
    const val CHANNEL_STABLE = "stable"
    const val CHANNEL_NIGHTLY = "nightly"
    val updateChannel = MutableStateFlow(CHANNEL_STABLE)

    fun updateChannelEnum(): UpdateChannel =
        if (updateChannel.value == CHANNEL_NIGHTLY) UpdateChannel.NIGHTLY else UpdateChannel.STABLE

    // Loki push API base URL for sharing debug logs; set by the user (Account > About > Debug
    // Logging). Empty = disabled. See LokiLogger; KotifyApp reads this directly at boot via
    // [savedLokiEndpoint] since it runs before [load].
    val lokiEndpoint = MutableStateFlow("")

    // Download storage cap: 0 = unlimited. What happens on a new download once the cap is hit is
    // [downloadCapPolicy] — [CAP_POLICY_STOP] refuses it, [CAP_POLICY_EVICT_OLDEST] deletes the
    // oldest-added downloads first to make room. See TrackDownloader.
    const val CAP_POLICY_STOP = "stop"
    const val CAP_POLICY_EVICT_OLDEST = "evict_oldest"
    val downloadCapGb = MutableStateFlow(0f)
    val downloadCapPolicy = MutableStateFlow(CAP_POLICY_STOP)

    /** Null means unlimited. */
    fun downloadCapBytes(): Long? {
        val gb = downloadCapGb.value
        return if (gb <= 0f) null else (gb * 1_000_000_000L).toLong()
    }

    // Player background style: true = album-colour gradient, false (default) = flowing album art.
    val playerGradientBg = MutableStateFlow(false)

    // A tap on the player's cover flips it to the lyrics (#817); some find that jarring over a Canvas.
    val coverLyricsTap = MutableStateFlow(true)

    // Canvas background toggle (the URL itself is playback state on PlaybackViewModel).
    val canvasEnabled = MutableStateFlow(false)

    // Action assigned to the button beside the full-screen player's track details.
    val playerShortcut = MutableStateFlow(PlayerShortcut.LIKE)

    // How the equalizer is handled. One choice, because the options exclude each other: the in-app EQ
    // computes its own input gain from the curve, while the headroom attenuation exists only to give an
    // EXTERNAL equalizer (Wavelet & co.) room to boost into. Running both would attenuate twice.
    //   [EQ_OFF]      no EQ, no attenuation
    //   [EQ_IN_APP]   our 10-band EQ, which makes its own headroom
    //   [EQ_EXTERNAL] no in-app EQ, just [eqHeadroomDb] of attenuation for the external one
    // Defaults to [EQ_EXTERNAL] until someone picks a mode, so a system or third-party EQ works out of the box.
    val eqMode = MutableStateFlow(EQ_EXTERNAL)
    val eqHeadroomDb = MutableStateFlow(-6f)

    // Per-band gains in dB for the in-app EQ (see EqualizerHeadroom.FREQUENCIES).
    val eqBands = MutableStateFlow(FloatArray(ch.snepilatch.app.logic.playback.EqualizerHeadroom.BANDS))

    /** True when our own equalizer should be attached. */
    val eqInApp: Boolean get() = eqMode.value == EQ_IN_APP

    /** True when we should attenuate for someone else's equalizer. */
    val eqExternal: Boolean get() = eqMode.value == EQ_EXTERNAL

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The jam last listened along to via YouTube Music, so a cold boot still in it can offer to resume. */
    var listenAlongSession: String?
        get() = appContext?.let { prefs(it).getString("listen_along_session", null) }
        set(value) {
            appContext?.let { prefs(it).edit().putString("listen_along_session", value).apply() }
        }

    /**
     * One Connect device id for the life of the install. The web player mints a fresh id per page
     * load but DELETEs its registration on unload, so it never holds more than one; Android gives
     * no such hook on a kill, and a fresh id per process left every killed process's registration
     * behind as a ghost (71 in 30 hours, none ever removed). Re-registering the same id replaces the
     * previous registration instead.
     */
    fun persistedDeviceId(): String {
        // 40 hex chars, the web player's shape (`$C(40)`). An older install kept 32, replaced once here.
        fun newDeviceId(): String =
            ByteArray(20).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val ctx = appContext ?: return newDeviceId()
        val prefs = prefs(ctx)
        prefs.getString("device_id", null)?.takeIf { it.length == 40 }?.let { return it }
        return newDeviceId().also { prefs.edit().putString("device_id", it).apply() }
    }

    /**
     * The Widevine origin for the life of the install, in the shape Chrome gives its own (32
     * uppercase hex chars). The CDM provisions a certificate per origin, so a fresh one per process
     * would provision every time. Null before [load], when there is nowhere to keep it.
     */
    fun widevineOrigin(): String? {
        val prefs = prefs(appContext ?: return null)
        prefs.getString("widevine_origin", null)?.let { return it }
        val origin = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02X".format(it) }
        return origin.also { prefs.edit().putString("widevine_origin", it).apply() }
    }

    fun load(context: Context) {
        appContext = context.applicationContext
        WidevineOrigin.provider = ::widevineOrigin
        val prefs = prefs(context)
        // Before the order existed one source was chosen, kept under audio_source; it becomes an order of one.
        sourceOrder.value = sourceOrderFrom(prefs.getString("audio_source_order", null), prefs.getString("audio_source", null))
        preferredAudioSource.value = sourceOrder.value.first().takeIf { it != SOURCE_SPFY }
        downloadSource.value = prefs.getString("download_source", SOURCE_YTM) ?: SOURCE_YTM
        autoSaveListened.value = prefs.getBoolean("auto_save_listened", false)
        lyricsAnimDirection.value = prefs.getString("lyrics_anim_direction", "vertical") ?: "vertical"
        appLanguage.value = prefs.getString("app_language", "system") ?: "system"
        // Apply saved language on startup
        val lang = appLanguage.value
        if (lang != "system") {
            val locale = java.util.Locale.forLanguageTag(lang)
            val config = context.resources.configuration
            config.setLocale(locale)
            @Suppress("DEPRECATION")
            context.resources.updateConfiguration(config, context.resources.displayMetrics)
        }
        canvasEnabled.value = prefs.getBoolean("canvas_enabled", true)
        eqHeadroomDb.value = prefs.getFloat("eq_headroom_db", -6f)
        eqMode.value = prefs.getString("eq_mode", null) ?: migratedEqMode(prefs)
        eqBands.value = parseBands(prefs.getString("eq_bands", null))
        playerGradientBg.value = prefs.getBoolean("player_gradient_bg", false)
        coverLyricsTap.value = prefs.getBoolean("cover_lyrics_tap", true)
        playerShortcut.value = PlayerShortcut.fromId(prefs.getString("player_shortcut", null))
        GestureSettings.load(prefs)
        PlayerButtonSettings.load(prefs)
        contentRegion.value = prefs.getString("content_region", "nearest") ?: "nearest"
        updateChannel.value = prefs.getString("update_channel", CHANNEL_STABLE) ?: CHANNEL_STABLE
        lokiEndpoint.value = prefs.getString("loki_endpoint", "") ?: ""
        ch.snepilatch.app.logic.relay.RelaySettings.load(prefs)
        downloadCapGb.value = prefs.getFloat("download_cap_gb", 0f)
        downloadCapPolicy.value = prefs.getString("download_cap_policy", CAP_POLICY_STOP) ?: CAP_POLICY_STOP
        notificationLeftButton.value = prefs.getString("notification_left_button", "repeat") ?: "repeat"
        notificationRightButton.value = prefs.getString("notification_right_button", "like") ?: "like"
    }

    /**
     * The 2-letter region passed to the CDN resolver. "nearest" resolves to the
     * device's real country at call time, preferring the mobile-network country
     * (where you physically are, roaming-aware), then the SIM's home country,
     * then the system locale region. The telephony signals are tried first
     * because the locale region only reflects the language/region *setting* — a
     * user in Switzerland with an English phone would otherwise resolve to the
     * wrong region. Any value other than "nearest" is used as-is.
     */
    fun effectiveRegion(): String {
        if (contentRegion.value != "nearest") return contentRegion.value
        val tm = appContext?.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        val net = tm?.networkCountryIso
        val sim = tm?.simCountryIso
        val locale = android.content.res.Resources.getSystem().configuration.locales[0].country
        // Keep only letters so a dual-SIM phone's "ch," collapses to "ch", then
        // take the first signal that yields a 2-letter code.
        val region = listOf(net, sim, locale)
            .firstNotNullOfOrNull { it?.filter(Char::isLetter)?.take(2)?.takeIf { c -> c.length == 2 } }
            ?.uppercase(java.util.Locale.ROOT)
            ?: "US"
        LokiLogger.i(TAG, "Content region 'nearest' -> net='$net' sim='$sim' locale='$locale' -> $region")
        return region
    }

    /** Direct-from-prefs read for service wiring, which can run before [load] on a headphone cold-start. */
    fun savedNotificationButtons(ctx: Context): Pair<String, String> {
        val prefs = prefs(ctx)
        return (prefs.getString("notification_left_button", "repeat") ?: "repeat") to
            (prefs.getString("notification_right_button", "like") ?: "like")
    }

    /** Direct-from-prefs read for KotifyApp.onCreate, which runs before [load]. */
    fun savedLokiEndpoint(ctx: Context): String = prefs(ctx).getString("loki_endpoint", "") ?: ""

    /** [order] is the switched-on sources, first tried first; an empty one is ignored. */
    fun setSourceOrder(order: List<String>, context: Context) {
        if (order.isEmpty()) return
        sourceOrder.value = order
        preferredAudioSource.value = order.first().takeIf { it != SOURCE_SPFY }
        prefs(context).edit().putString("audio_source_order", order.joinToString(",")).remove("audio_source").apply()
    }

    fun setDownloadSource(source: String, context: Context) {
        downloadSource.value = source
        prefs(context).edit().putString("download_source", source).apply()
    }

    fun setAutoSaveListened(enabled: Boolean, context: Context) {
        autoSaveListened.value = enabled
        prefs(context).edit().putBoolean("auto_save_listened", enabled).apply()
    }

    fun setContentRegion(region: String, context: Context) {
        contentRegion.value = region
        prefs(context)
            .edit().putString("content_region", region).apply()
    }

    fun setUpdateChannel(channel: String, context: Context) {
        updateChannel.value = channel
        prefs(context)
            .edit().putString("update_channel", channel).apply()
    }

    fun setDownloadCapGb(gb: Float, context: Context) {
        downloadCapGb.value = gb
        prefs(context).edit().putFloat("download_cap_gb", gb).apply()
    }

    fun setDownloadCapPolicy(policy: String, context: Context) {
        downloadCapPolicy.value = policy
        prefs(context).edit().putString("download_cap_policy", policy).apply()
    }

    /** Applies immediately: starts/restarts LokiLogger with the new endpoint, or stops it when blank. */
    fun setLokiEndpoint(endpoint: String, context: Context) {
        val trimmed = endpoint.trim()
        lokiEndpoint.value = trimmed
        prefs(context).edit().putString("loki_endpoint", trimmed).apply()
        if (trimmed.isBlank()) {
            LokiLogger.stop()
        } else {
            LokiLogger.init(
                endpoint = trimmed,
                appName = "snepilatch",
                deviceId = android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.ANDROID_ID
                ),
                appVersion = ch.snepilatch.app.BuildConfig.VERSION_NAME
            )
        }
    }

    fun setLyricsAnimDirection(direction: String, context: Context) {
        lyricsAnimDirection.value = direction
        prefs(context)
            .edit().putString("lyrics_anim_direction", direction).apply()
    }

    /** The language spfy is asked for: the picked app language, or the device's when it follows the system. */
    fun effectiveLanguage(): String = spfyLanguage(appLanguage.value, java.util.Locale.getDefault().language)

    fun setAppLanguage(language: String, context: Context) {
        appLanguage.value = language
        prefs(context)
            .edit().putString("app_language", language).apply()
        // Apply locale change
        val locale = if (language == "system") {
            java.util.Locale.getDefault()
        } else {
            java.util.Locale.forLanguageTag(language)
        }
        val config = context.resources.configuration
        config.setLocale(locale)
        @Suppress("DEPRECATION")
        context.resources.updateConfiguration(config, context.resources.displayMetrics)
        // Restart activity to apply
        (context as? android.app.Activity)?.recreate()
    }

    /** One setter for both notification slots; pass only the side that changed. */
    fun setNotificationButtons(context: Context, left: String = notificationLeftButton.value, right: String = notificationRightButton.value) {
        notificationLeftButton.value = left
        notificationRightButton.value = right
        prefs(context).edit().putString("notification_left_button", left).putString("notification_right_button", right).apply()
        MusicPlaybackService.instance?.let { svc ->
            svc.notificationLeftButton = left
            svc.notificationRightButton = right
            svc.updateNotification()
        }
    }

    /** An on/off setting of the player's look: shown at once and kept under [key]. */
    fun setPlayerFlag(flag: MutableStateFlow<Boolean>, key: String, enabled: Boolean, context: Context) {
        flag.value = enabled
        prefs(context).edit().putBoolean(key, enabled).apply()
    }

    fun setPlayerShortcut(shortcut: PlayerShortcut, context: Context) {
        playerShortcut.value = shortcut
        prefs(context).edit().putString("player_shortcut", shortcut.id).apply()
    }

    /**
     * Persist the headroom toggle / attenuation and push the new gain to the service. It lands on the
     * next configure (track change or seek), so the level doesn't jump mid-track.
     */
    /**
     * The two booleans this replaced could both be set, which the UI had to paper over. Carry the old
     * state across once: the in-app EQ wins if it was on, otherwise headroom means an external one.
     *
     * Neither flag set means "never opened the screen" — the old booleans only ever recorded an
     * *enable* — so it lands on the [EQ_EXTERNAL] default. A deliberate off is stored as `eq_mode` and
     * never reaches here.
     */
    internal fun migratedEqMode(prefs: android.content.SharedPreferences): String = when {
        prefs.getBoolean("eq_enabled", false) -> EQ_IN_APP
        else -> EQ_EXTERNAL
    }

    /** Switch equalizer mode: re-attach or drop our EQ, and re-stage the gain for the new mode. */
    fun setEqMode(mode: String, context: Context) {
        eqMode.value = mode
        prefs(context).edit().putString("eq_mode", mode).apply()
        MusicPlaybackService.instance?.syncEqualizer()
        MusicPlaybackService.instance?.applyHeadroomGain()
    }

    /** Band gains persist as a comma-joined string; anything unparseable falls back to a flat curve. */
    private fun parseBands(raw: String?): FloatArray {
        val bands = ch.snepilatch.app.logic.playback.EqualizerHeadroom.BANDS
        val parsed = raw?.split(",")?.mapNotNull { it.trim().toFloatOrNull() } ?: emptyList()
        return if (parsed.size == bands) parsed.toFloatArray() else FloatArray(bands)
    }

    fun setEqBands(bands: FloatArray, context: Context) {
        eqBands.value = bands
        prefs(context).edit().putString("eq_bands", bands.joinToString(",")).apply()
        MusicPlaybackService.instance?.setEqCurve(bands)
    }

    fun setEqHeadroomDb(db: Float, context: Context) {
        eqHeadroomDb.value = db
        prefs(context).edit().putFloat("eq_headroom_db", db).apply()
        MusicPlaybackService.instance?.applyHeadroomGain()
    }

    /** Persist the canvas toggle. PlaybackViewModel.setCanvasEnabled wraps this to also clear the URL. */
    fun setCanvasEnabled(enabled: Boolean, context: Context) {
        canvasEnabled.value = enabled
        prefs(context)
            .edit().putBoolean("canvas_enabled", enabled).apply()
    }
}

/**
 * The language tag spfy serves for an app language setting. spfy has no Swiss German, so that picks
 * the German it does serve; "system" follows the device language.
 */
internal fun spfyLanguage(setting: String, systemLanguage: String): String = when (setting) {
    "system" -> systemLanguage
    "gsw" -> "de"
    else -> setting
}

private val ALL_SOURCES = setOf(AppSettings.SOURCE_SPFY, AppSettings.SOURCE_LOSSLESS, AppSettings.SOURCE_YTM)

/**
 * The saved source order, or the single source saved before there was one (null or "spotify" is
 * Spfy). Unknown names are dropped, and an order with nothing left falls back to Spfy.
 */
internal fun sourceOrderFrom(savedOrder: String?, savedSource: String?): List<String> {
    val order = savedOrder?.split(",")?.filter { it in ALL_SOURCES }?.distinct()
        ?: listOf(savedSource?.takeIf { it in ALL_SOURCES } ?: AppSettings.SOURCE_SPFY)
    return order.ifEmpty { listOf(AppSettings.SOURCE_SPFY) }
}
