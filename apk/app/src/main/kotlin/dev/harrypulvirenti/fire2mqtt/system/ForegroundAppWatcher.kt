package dev.harrypulvirenti.fire2mqtt.system

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityWindowInfo
import co.touchlab.kermit.Logger
import dev.harrypulvirenti.fire2mqtt.commands.Fire2MqttAccessibilityService
import dev.harrypulvirenti.fire2mqtt.data.DetectionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val logger = Logger.withTag("Fire2MQTT/ForegroundApp")

// How long after another app takes the foreground a launcher window event is treated as a
// stale echo rather than a real return to the home screen.
internal const val LAUNCHER_FLICKER_WINDOW_MS = 1_000L

// Home-screen packages whose window events can trail behind the app the user just opened.
internal val LAUNCHER_PACKAGES = setOf(
    "com.amazon.tv.launcher",
    "com.amazon.firetv.launcher",
    "com.google.android.apps.tv.launcherx",  // Google TV
    "com.google.android.tvlauncher",  // Android TV (pre-Google TV)
)

internal const val OWN_PACKAGE = "dev.harrypulvirenti.fire2mqtt"

data class ForegroundAppEvent(val packageName: String, val appName: String)

/**
 * Reports the foreground app. Detection is driven by [Fire2MqttAccessibilityService],
 * which emits the package of each window that comes to the foreground
 * (TYPE_WINDOW_STATE_CHANGED). Where Fire OS refuses to bind that service (Fire OS 6.7),
 * [UsageStatsForegroundSource] fills in; both feed [source] (see AppModule).
 *
 * On Google TV the launcher fires a window event *after* the app it just opened (same second),
 * which would report "Google TV" while YouTube is on screen; such launcher echoes are dropped.
 *
 * Two opt-in aids ([DetectionSettings], both off by default) cover what that misses on slower
 * devices: confirming each change against the focused window, and a periodic re-check.
 */
class ForegroundAppWatcher(
    private val context: Context,
    private val source: Flow<String> = Fire2MqttAccessibilityService.foregroundPackages,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val detection: Flow<DetectionSettings> = flowOf(DetectionSettings()),
    /** Ticks on window-list changes (a panel or overlay closing sends no app event). */
    private val windowChanges: Flow<Unit> = emptyFlow(),
    private val screen: Flow<ScreenState> = emptyFlow(),
    private val focusedAppPackage: () -> String? = ::focusedApplicationPackage,
    /** The screensaver's package, reported while it runs (its window may not be an app window). */
    private val dreamPackage: () -> String? = { null },
    /** Persistent record of corrections and setting changes (see [CorrectionLog]). */
    private val recordCorrection: (String) -> Unit = {},
) {

    private val pm = context.packageManager

    fun foregroundAppFlow(): Flow<ForegroundAppEvent> =
        resolvedPackages()
            .distinctUntilChanged()
            .map { pkg ->
                val name = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrElse {
                    logger.d { "No label for $pkg — falling back to package name" }
                    pkg
                }
                ForegroundAppEvent(pkg, name)
            }
            .onEach { current = it.packageName }

    private fun resolvedPackages(): Flow<String> = channelFlow {
        // Helpers run in their own child scope so they can be stopped when [source] ends.
        val helperJob = SupervisorJob(coroutineContext[Job])
        val helpers = CoroutineScope(coroutineContext + helperJob)
        val settings = detection.stateIn(helpers)
        val screenState = screen.stateIn(
            helpers, SharingStarted.Eagerly, ScreenState(on = true, dreaming = false),
        )

        val lock = Mutex()
        var lastEmitted: String? = null
        var lastAppAtMs: Long? = null
        var lastEventPkg: String? = null
        var confirmJob: Job? = null

        suspend fun publish(pkg: String) {
            lastEmitted = pkg
            send(pkg)
        }

        // Original behaviour: trust each event, dropping launcher echoes inside the flicker window.
        suspend fun handleEvent(pkg: String) {
            val now = nowMs()
            if (pkg in LAUNCHER_PACKAGES) {
                val sinceApp = lastAppAtMs?.let { now - it }
                if (sinceApp != null && sinceApp < LAUNCHER_FLICKER_WINDOW_MS) {
                    logger.d { "Ignoring launcher event $pkg ${sinceApp}ms after an app took focus" }
                    return
                }
            } else if (pkg != lastEmitted) {
                // Only an app *taking* focus opens the window; repeat events from inside the
                // same app mustn't swallow a real HOME press that follows them.
                lastAppAtMs = now
            }
            publish(pkg)
        }

        // What is really on screen: the screensaver while it runs, else the focused app window.
        // Null focus (service not bound, usage-stats fallback) falls back to the last event.
        suspend fun confirm() {
            val truth = if (screenState.value.dreaming) {
                runCatching { dreamPackage() }.getOrNull() ?: lastEventPkg
            } else {
                when (val focused = runCatching { focusedAppPackage() }.getOrNull()) {
                    null -> lastEventPkg
                    OWN_PACKAGE -> null  // our own setup screen; keep the last report
                    else -> focused
                }
            } ?: return
            val changes = truth != lastEmitted
            if (truth != lastEventPkg) {
                logger.i { "Confirm: last event was $lastEventPkg but $truth is on screen" }
                val source = if (screenState.value.dreaming) "screensaver" else "focus"
                recordCorrection(
                    "confirm: event=$lastEventPkg $source=$truth " +
                        if (changes) "-> reported $truth (was $lastEmitted)" else "-> kept $lastEmitted"
                )
            }
            if (changes) publish(truth)
        }

        // Debounced: a burst of events leads to one check once things settle. Called under lock.
        fun scheduleConfirm() {
            confirmJob?.cancel()
            val delayMs = settings.value.confirmDelayMs
            confirmJob = helpers.launch {
                delay(delayMs)
                withContext(NonCancellable) { lock.withLock { confirm() } }
            }
        }

        suspend fun periodicCheck() {
            val focused = runCatching { focusedAppPackage() }.getOrNull() ?: return
            if (focused == OWN_PACKAGE || focused == lastEmitted) return
            logger.i { "Periodic check: reported $lastEmitted but $focused has focus; correcting" }
            recordCorrection("periodic: reported=$lastEmitted focus=$focused -> reported $focused")
            publish(focused)
        }

        // Settings at start and on every change, so the log shows what was active when.
        helpers.launch {
            settings.collect { s ->
                recordCorrection(
                    "settings: confirm=${if (s.confirmWithFocus) "on" else "off"} (${s.confirmDelayMs} ms), " +
                        "periodic=${if (s.periodicCheck) "on" else "off"} (${s.periodicIntervalS} s)"
                )
            }
        }
        helpers.launch {
            windowChanges.collect {
                lock.withLock { if (settings.value.confirmWithFocus) scheduleConfirm() }
            }
        }
        // Waking from the screensaver may bring no app event, so re-confirm on screen changes.
        helpers.launch {
            screenState.drop(1).collect {
                lock.withLock { if (settings.value.confirmWithFocus) scheduleConfirm() }
            }
        }
        helpers.launch {
            combine(settings, screenState) { s, sc ->
                if (s.periodicCheck && sc.on && !sc.dreaming) s.periodicIntervalS else 0
            }
                .distinctUntilChanged()
                .collectLatest { intervalS ->
                    if (intervalS <= 0) return@collectLatest
                    while (true) {
                        delay(intervalS * 1_000L)
                        lock.withLock { periodicCheck() }
                    }
                }
        }

        source.collect { pkg ->
            lock.withLock {
                lastEventPkg = pkg
                if (settings.value.confirmWithFocus) scheduleConfirm() else handleEvent(pkg)
            }
        }

        // The source ended (tests; the service cancels the whole flow instead): let a pending
        // confirmation finish, then stop the helpers so the flow can complete.
        lock.withLock { confirmJob }?.join()
        helpers.cancel()
    }

    companion object {
        /**
         * Package of the focused application window, read from the accessibility service's
         * window list, or null when it isn't bound or can't tell.
         */
        internal fun focusedApplicationPackage(): String? {
            val windows = Fire2MqttAccessibilityService.instance?.windows ?: return null
            val window = windows.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
            } ?: windows.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive
            } ?: return null
            // Only the root node is needed; skip prefetching its neighbours where possible.
            val root = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                window.getRoot(0)
            } else {
                window.root
            }
            return root?.packageName?.toString()
        }

        /** Package of the configured screensaver (e.g. Ambient Mode), or null if unknown. */
        internal fun screensaverPackage(context: Context): String? =
            Settings.Secure.getString(context.contentResolver, "screensaver_components")
                ?.split(',')
                ?.firstOrNull { it.isNotBlank() }
                ?.substringBefore('/')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

        /**
         * The last reported foreground package, whichever source detected it. MediaTransport
         * reads this; the accessibility flow alone is empty on Fire OS 6.7.
         */
        @Volatile
        var current: String? = null
            private set
    }
}
