package ch.snepilatch.wear

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import ch.snepilatch.app.logic.shared.LokiLogger
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Where the watch's audio goes. Wear OS discourages the watch speaker for media, so a play started
 * on the watch with no headphones connected first offers the system's output switcher, or the
 * speaker, which is then kept for the rest of the process.
 */
object WatchOutput {
    private const val TAG = "WearOutput"

    // The intents Media3 itself launches for an unsuitable output on Wear OS.
    private const val OUTPUT_SWITCHER = "com.android.settings.panel.action.MEDIA_OUTPUT"
    private const val OUTPUT_SWITCHER_PACKAGE = "com.android.settings.panel.extra.PACKAGE_NAME"
    private const val BLUETOOTH_SETTINGS = "android.settings.BLUETOOTH_SETTINGS"
    private const val FILTER_TYPE_AUDIO = 1

    /** The headphones' name, or null while only the watch speaker is there. */
    val headphones = MutableStateFlow<String?>(null)

    /** True while the "connect headphones" prompt is up. */
    val prompt = MutableStateFlow(false)

    @Volatile var speakerChosen = false
        private set

    // A play waiting on the prompt's answer; runs only when the speaker is chosen on the prompt.
    @Volatile private var waiting: (() -> Unit)? = null

    fun watch(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java)
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refresh(audio)
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refresh(audio)
        }
        audio.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        refresh(audio)
    }

    private fun refresh(audio: AudioManager) {
        val found = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in headphoneTypes() }
        val name = found?.let { it.productName?.toString()?.takeIf(String::isNotBlank) ?: "Headphones" }
        if (name != headphones.value) LokiLogger.i(TAG, "Output: ${name ?: "watch speaker"}")
        headphones.value = name
        // Headphones connecting answers the prompt, but the play waits for the user: a connect much
        // later must never start the music on its own.
        if (name != null) dismiss()
    }

    private fun headphoneTypes(): Set<Int> = buildSet {
        add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        add(AudioDeviceInfo.TYPE_USB_HEADSET)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
        }
    }

    /**
     * Runs [play] now when headphones are connected or the speaker was chosen; otherwise raises the
     * prompt, and runs it if the speaker is chosen there.
     */
    fun whenSuitable(play: () -> Unit) {
        if (headphones.value != null || speakerChosen) return play()
        LokiLogger.i(TAG, "No headphones connected, asking where to play")
        waiting = play
        prompt.value = true
    }

    /** Remote started playback: it plays, and the prompt still offers headphones. */
    fun suggestHeadphones() {
        if (headphones.value == null && !speakerChosen) prompt.value = true
    }

    fun useSpeaker() {
        LokiLogger.i(TAG, "Watch speaker chosen for this session")
        speakerChosen = true
        release()
    }

    private fun release() {
        prompt.value = false
        waiting?.also { waiting = null }?.invoke()
    }

    private fun dismiss() {
        prompt.value = false
        waiting = null
    }

    /** The system output switcher, or Bluetooth settings on a watch without one. */
    fun openSwitcher(context: Context) {
        val switcher = Intent(OUTPUT_SWITCHER)
            .putExtra(OUTPUT_SWITCHER_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val bluetooth = Intent(BLUETOOTH_SETTINGS)
            .putExtra("EXTRA_CONNECTION_ONLY", true)
            .putExtra("EXTRA_CLOSE_ON_CONNECT", true)
            .putExtra("android.bluetooth.devicepicker.extra.FILTER_TYPE", FILTER_TYPE_AUDIO)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(switcher)
        } catch (_: ActivityNotFoundException) {
            LokiLogger.i(TAG, "No output switcher, opening Bluetooth settings")
            try {
                context.startActivity(bluetooth)
            } catch (e: ActivityNotFoundException) {
                LokiLogger.w(TAG, "No Bluetooth settings either: ${e.message}")
            }
        }
    }
}
