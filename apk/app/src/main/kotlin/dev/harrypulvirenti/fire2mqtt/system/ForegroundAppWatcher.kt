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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
 * An opt-in aid ([DetectionSettings.confirmWithFocus], off by default) covers what that misses
 * on slower devices: each change is confirmed against the focused window after a short delay.
 * It only runs while the accessibility service is bound; otherwise the original path is used.
 */
class ForegroundAppWatcher(
    private val context: Context,
    private val source: Flow<String> = Fire2MqttAccessibilityService.foregroundPackages,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val detection: Flow<DetectionSettings> = flowOf(DetectionSettings()),
    /** Ticks on window-list changes (a panel or overlay closing sends no app event). */
    private val windowChanges: Flow<Unit> = emptyFlow(),
    /** Collected only while focus confirmation is on (it registers a broadcast receiver). */
    private val screen: Flow<ScreenState> = emptyFlow(),
    /** Whether the focused window can be read at all (the accessibility service is bound). */
    private val focusReadable: () -> Boolean = { Fire2MqttAccessibilityService.instance != null },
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

        // All state below is only touched while holding [lock].
        val lock = Mutex()
        var lastEmitted: String? = null
        var lastAppAtMs: Long? = null
        var screenState = ScreenState(on = true, dreaming = false)
        var pendingEvent: String? = null  // the package event a scheduled confirm is checking
        var confirmJob: Job? = null

        suspend fun publish(pkg: String) {
            // Only an app *taking* focus opens the launcher flicker window; repeat events from
            // inside the same app mustn't swallow a real HOME press that follows them.
            if (pkg !in LAUNCHER_PACKAGES && pkg != lastEmitted) lastAppAtMs = nowMs()
            lastEmitted = pkg
            send(pkg)
        }

        // Original behaviour: trust each event, dropping launcher echoes inside the flicker window.
        suspend fun handleEvent(pkg: String) {
            if (pkg in LAUNCHER_PACKAGES) {
                val sinceApp = lastAppAtMs?.let { nowMs() - it }
                if (sinceApp != null && sinceApp < LAUNCHER_FLICKER_WINDOW_MS) {
                    logger.d { "Ignoring launcher event $pkg ${sinceApp}ms after an app took focus" }
                    return
                }
            }
            publish(pkg)
        }

        fun cancelConfirm() {
            confirmJob?.cancel()
            confirmJob = null
            pendingEvent = null
        }

        // What is really on screen: the screensaver while it runs, else the focused app window.
        suspend fun confirm() {
            val event = pendingEvent
            pendingEvent = null
            // The option may have been turned off, or the screen turned off, since this was
            // scheduled; waking up schedules a fresh check.
            if (!settings.value.confirmWithFocus || !screenState.on) return
            val dreaming = screenState.dreaming
            val truth = runCatching { if (dreaming) dreamPackage() else focusedAppPackage() }.getOrNull()
            when (truth) {
                // Can't tell. A real package event gets the original handling; a window or
                // screen change alone keeps the last confirmed app, so a stale event can't return.
                null -> { if (event != null) handleEvent(event); return }
                OWN_PACKAGE -> return  // our own setup screen; keep the last report
            }
            val changes = truth != lastEmitted
            val what = if (dreaming) "screensaver" else "focus"
            val outcome = if (changes) "-> reported $truth (was $lastEmitted)" else "-> kept $lastEmitted"
            if (event != null && event != truth) {
                logger.i { "Confirm: last event was $event but $truth is on screen" }
                recordCorrection("confirm: event=$event $what=$truth $outcome")
            } else if (event == null && changes) {
                logger.i { "Confirm: window change, $truth is on screen" }
                recordCorrection("confirm: window change $what=$truth $outcome")
            }
            if (changes) publish(truth)
        }

        // Debounced: a burst of events leads to one check once things settle. Called under lock.
        // A newer event, the option turning off or the screen changing cancels a pending check.
        fun scheduleConfirm() {
            confirmJob?.cancel()
            val delayMs = settings.value.confirmDelayMs
            confirmJob = helpers.launch {
                delay(delayMs)
                lock.withLock {
                    ensureActive()  // cancelled while waiting for the lock
                    confirm()
                }
            }
        }

        // Focus confirmation's helpers exist only while it's on, so with it off nothing is
        // logged and no screen receiver is registered.
        helpers.launch {
            settings.collectLatest { s ->
                if (!s.confirmWithFocus) {
                    lock.withLock { cancelConfirm() }
                    return@collectLatest
                }
                recordCorrection("settings: confirm=on (${s.confirmDelayMs} ms)")
                coroutineScope {
                    launch {
                        windowChanges.collect {
                            lock.withLock { if (focusReadable()) scheduleConfirm() }
                        }
                    }
                    // Waking from the screensaver may bring no app event, so re-confirm on
                    // screen changes (not on the first value, which is the state at start).
                    var first = true
                    screen.collect { state ->
                        lock.withLock {
                            screenState = state
                            if (first) first = false
                            else if (!state.on) cancelConfirm()
                            else if (focusReadable()) scheduleConfirm()
                        }
                    }
                }
            }
        }

        source.collect { pkg ->
            lock.withLock {
                if (settings.value.confirmWithFocus && focusReadable()) {
                    pendingEvent = pkg
                    scheduleConfirm()
                } else {
                    handleEvent(pkg)
                }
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
