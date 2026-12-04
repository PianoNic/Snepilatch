package ch.snepilatch.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import ch.snepilatch.app.logic.playback.AutoPlayRequest
import ch.snepilatch.app.logic.playback.MediaButtonReceiver
import ch.snepilatch.app.logic.playback.MusicPlaybackService
import ch.snepilatch.app.logic.shared.AccountStore
import ch.snepilatch.app.logic.shared.SessionResume
import ch.snepilatch.app.logic.shared.StartupCache
import ch.snepilatch.app.viewmodel.handleDeepLink
import ch.snepilatch.app.logic.shared.SessionHolder
import ch.snepilatch.app.ui.shared.UpdateDialog
import ch.snepilatch.app.ui.screens.SpfyApp
import ch.snepilatch.app.ui.screens.SpfyLoginScreen
import ch.snepilatch.app.ui.theme.SnepilatchTheme
import ch.snepilatch.app.ui.theme.SnepilatchBlack
import ch.snepilatch.app.logic.shared.UpdateInfo
import ch.snepilatch.app.logic.shared.UpdateService
import ch.snepilatch.app.logic.shared.loadCookies
import ch.snepilatch.app.logic.download.DownloadFolder
import ch.snepilatch.app.logic.download.DownloadNotifier
import ch.snepilatch.app.logic.download.Downloads
import ch.snepilatch.app.logic.shared.AppSettings
import ch.snepilatch.app.viewmodel.PlaybackViewModel
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {
    private val vm: PlaybackViewModel by viewModels()
    private val pendingDeepLink = MutableStateFlow<Uri?>(null)

    // A resume that follows a pause is a return to the foreground. The first resume is the start,
    // where initialize already pulls state and devices.
    private var pausedBefore = false

    /**
     * Set when the download notification is tapped. A flow rather than a read of `intent`: the
     * notification's intent is SINGLE_TOP against a singleTop Activity, so with the app already open it
     * arrives at [onNewIntent] and `getIntent()` still holds whatever launched the Activity.
     */
    private val pendingOpenDownloads = MutableStateFlow(false)

    companion object {
        // Process-scoped so the update check fires once per app start, not per Activity recreation.
        private val updateChecked = AtomicBoolean(false)

        // Process-scoped too: a press read from the intent must outlive a rotation before the session is up.
        private val autoPlay = AutoPlayRequest()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDeepLinkIntent(intent)
    }

    private fun handleDeepLinkIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_VIEW) {
            pendingDeepLink.value = intent.data
        }
        // Outside the ACTION_VIEW branch: the notification launches the app's own launcher intent,
        // which is ACTION_MAIN.
        if (intent.getBooleanExtra(DownloadNotifier.EXTRA_OPEN_DOWNLOADS, false)) {
            intent.removeExtra(DownloadNotifier.EXTRA_OPEN_DOWNLOADS)
            pendingOpenDownloads.value = true
        }
        if (intent.hasExtra(MediaButtonReceiver.EXTRA_AUTO_PLAY)) {
            val ticket = intent.getStringExtra(MediaButtonReceiver.EXTRA_AUTO_PLAY)
            intent.removeExtra(MediaButtonReceiver.EXTRA_AUTO_PLAY)
            if (AutoPlayRequest.Ticket.redeem(ticket)) autoPlay.offer()
        }
    }

    /** Plays, or does nothing when something already plays; a press must never pause (#1024). */
    private fun playIfAsked(initialized: Boolean) {
        if (autoPlay.take(initialized)) vm.resumePlayback()
    }

    override fun onPause() {
        super.onPause()
        pausedBefore = true
        val shown = vm.playback.value
        lifecycleScope.launch(Dispatchers.IO) { StartupCache.savePlayback(shown) }
    }

    override fun onResume() {
        super.onResume()
        if (pausedBefore) vm.resyncOnForeground()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            // App is actually closing (not config change) — kill everything
            MusicPlaybackService.instance?.let { svc ->
                svc.player.stop()
                svc.stopSelf()
            }
            SessionHolder.clear()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleDeepLinkIntent(intent)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        // A signed-in launch opens straight on what the screens last showed; the session is built behind
        // them, and trouble starting it is a note above the tabs rather than a screen in their place.
        StartupCache.init(this)
        val saved = loadCookies(this)
        if (saved != null) {
            vm._playback.value = StartupCache.restore(saved, vm._playback.value)
        } else if (!vm.isInitialized.value) {
            vm.showLogin()
        }

        // Request notification permission for Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }

        setContent {
            val initialized by vm.isInitialized.collectAsState()
            val error by vm.initError.collectAsState()
            val needsLogin by vm.needsLogin.collectAsState()

            // Auto-update check
            var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }

            val context = this@MainActivity
            LaunchedEffect(Unit) {
                AppSettings.load(context)
                AccountStore.init(context)
                SessionResume.init(context)
                // Off the main thread: opening the database and reading the index is disk work, and
                // this effect runs on the UI dispatcher. Deliberately no prune here — validating every
                // downloaded row costs one content-resolver round trip each, which would grow into a
                // stall at startup. AudioSourceResolver.localOrNull already drops a row whose file has
                // gone, at the moment it matters.
                withContext(Dispatchers.IO) {
                    Downloads.init(context)
                    DownloadFolder.load(context)
                    ch.snepilatch.app.logic.download.LocalFiles.load(context)
                    ch.snepilatch.app.logic.playback.RecentPlays.load(context)
                    // Only a folder listing; tells the user if it holds songs the index does not know (#930).
                    ch.snepilatch.app.logic.download.FolderScan.check(context)
                    // A download lives in viewModelScope, so one killed with the app never cleared its
                    // own ongoing progress bar. Once per process, so a rotation mid-download keeps it.
                    DownloadNotifier.clearStaleProgress(context)
                }
                if (!initialized && error == null && !needsLogin) {
                    val savedCookies = loadCookies(context)
                    if (savedCookies != null) {
                        vm.startService(context)
                        vm.initialize(savedCookies)
                    } else {
                        vm.showLogin()
                    }
                }

                // Check for updates in background — once per process. This LaunchedEffect(Unit) re-runs
                // on every Activity recreation (e.g. config changes), which would otherwise refire the
                // network + TLS update check each time.
                // Not in a dev build: built locally it is always named 3.1.1-dev, and the update it
                // offered installs the release app beside it, not over it.
                if (BuildConfig.FLAVOR != "dev" && updateChecked.compareAndSet(false, true)) {
                    withContext(Dispatchers.IO) {
                        val info = UpdateService.checkForUpdates(context, AppSettings.updateChannelEnum())
                        if (info != null) {
                            val dismissed = UpdateService.getDismissedVersion(context)
                            if (dismissed != info.latestVersion) {
                                updateInfo = info
                            }
                        }
                    }
                }
            }

            // Tapping the download notification lands on the manager rather than the last screen.
            // Keyed on the flow, not on `initialized`: the notification usually arrives while the app is
            // already open and initialized never changes again, so an effect keyed on it would not re-run.
            val openDownloads by pendingOpenDownloads.collectAsState()
            LaunchedEffect(initialized, openDownloads) {
                if (initialized && openDownloads) {
                    pendingOpenDownloads.value = false
                    vm.navigateTo(ch.snepilatch.app.data.Screen.DOWNLOADS)
                }
            }

            // Wire service controls once initialized and service is ready
            // Wait for the service to actually be up (instance published) rather than guessing with a
            // fixed delay, then wire controls and — for a headphone cold-launch started by the
            // MediaButtonReceiver with an autoplay extra — start playback. Kept as ONE effect so wiring
            // is guaranteed to finish before autoplay reaches the cold-start onReady handoff.
            LaunchedEffect(initialized) {
                if (initialized) {
                    MusicPlaybackService.serviceReady.first { it }
                    vm.wireServiceControls()
                    playIfAsked(initialized)
                }
            }

            // A press while the app is open but its service has stopped. Not keyed on `initialized`, so
            // before the session is up this leaves the request to the effect above. It does not wait for
            // serviceReady: nothing would start the service, and the resume starts it and rewires it.
            val autoPlayPending by autoPlay.pending.collectAsState()
            LaunchedEffect(autoPlayPending) {
                if (autoPlayPending) playIfAsked(initialized)
            }

            // Handle deep links reactively (works for both initial launch and onNewIntent)
            val deepLinkUri by pendingDeepLink.collectAsState()
            LaunchedEffect(deepLinkUri, initialized) {
                if (initialized && deepLinkUri != null) {
                    val uri = deepLinkUri!!
                    pendingDeepLink.value = null
                    vm.handleDeepLink(uri)
                }
            }

            SnepilatchTheme {
                Surface(
                    modifier = Modifier
                        .fillMaxSize(),
                    color = SnepilatchBlack
                ) {
                    // Update dialog
                    if (updateInfo != null) {
                        UpdateDialog(
                            updateInfo = updateInfo!!,
                            onDismiss = { updateInfo = null }
                        )
                    }

                    when {
                        needsLogin -> SpfyLoginScreen(vm)
                        else -> SpfyApp(vm)
                    }
                }
            }
        }
    }
}
