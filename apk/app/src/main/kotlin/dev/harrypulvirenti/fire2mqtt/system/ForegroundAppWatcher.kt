package dev.harrypulvirenti.fire2mqtt.system

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityWindowInfo
import co.touchlab.kermit.Logger
import dev.harrypulvirenti.fire2mqtt.commands.Fire2MqttAccessibilityService
import dev.harrypulvirenti.fire2mqtt.data.DetectionSettings
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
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

// A pending focus check can be pushed back by new events, but never past this many delays
// after it was first scheduled, so a steady stream of events can't hold Current App forever.
internal const val MAX_CONFIRM_POSTPONE_FACTOR = 2L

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
    /** Whether a window of [pkg] has focus, e.g. a screensaver that was running before tracking. */
    private val packageHasFocus: (pkg: String) -> Boolean = { false },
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
        // Helpers run in their own child scope so they can be stopped when [source] ends. A
        // failing helper is logged and dropped; it must never take Current App down with it.
        val helperJob = SupervisorJob(coroutineContext[Job])
        val helperErrors = CoroutineExceptionHandler { _, e ->
            logger.e(e) { "Detection helper failed: ${e.message}" }
        }
        val helpers = CoroutineScope(coroutineContext + helperJob + helperErrors)
        // Unreadable settings mean the option's default (off): the original path.
        val settings = detection
            .catch { e ->
                logger.e(e) { "Detection settings unreadable, using defaults: ${e.message}" }
                emit(DetectionSettings())
            }
            .stateIn(helpers)

        // All state below is only touched while holding [lock].
        val lock = Mutex()
        var lastEmitted: String? = null
        var lastAppAtMs: Long? = null
        var screenState = ScreenState(on = true, dreaming = false)
        var pendingEvent: String? = null  // the package event a scheduled confirm is checking
        var pendingEventAtMs = 0L  // when [pendingEvent] arrived
        var lastChangeAtMs: Long? = null  // the latest window-list or screen change
        var pendingSinceMs: Long? = null  // when the pending check was first scheduled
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
            pendingSinceMs = null
        }

        // What is really on screen: the screensaver while it runs, else the focused app window.
        suspend fun confirm() {
            pendingSinceMs = null
            confirmJob = null
            // The option may have been turned off, or the screen turned off, since this was
            // scheduled; waking up schedules a fresh check.
            if (!settings.value.confirmWithFocus || !screenState.on) {
                pendingEvent = null
                return
            }
            // Something that happened less than a delay ago (the wait was capped by a stream of
            // events, or a change came in while this check was already pending) may not have
            // settled yet: check what is on screen now, and check again a full delay after it.
            // A young package event is kept for that later check.
            val event = pendingEvent
            val now = nowMs()
            val delayMs = settings.value.confirmDelayMs
            val eventYoung = event != null && now - pendingEventAtMs < delayMs
            val changeAt = lastChangeAtMs
            val changeYoung = changeAt != null && now - changeAt < delayMs
            if (!eventYoung) pendingEvent = null
            // The screensaver: from the screen broadcasts, or seen directly when it was already
            // running before tracking started (no public API reports that), or its own event.
            val dreamPkg = runCatching { dreamPackage() }.getOrNull()
            val dreaming = screenState.dreaming || (dreamPkg != null &&
                (runCatching { packageHasFocus(dreamPkg) }.getOrDefault(false) || event == dreamPkg))
            val truth = if (dreaming) dreamPkg else runCatching { focusedAppPackage() }.getOrNull()
            val checked = if (eventYoung) null else event
            when (truth) {
                // Can't tell. A real package event gets the original handling; a window or
                // screen change alone keeps the last confirmed app, so a stale event can't return.
                null -> { if (checked != null) handleEvent(checked) }
                OWN_PACKAGE -> {}  // our own setup screen; keep the last report
                else -> {
                    val changes = truth != lastEmitted
                    val what = if (dreaming) "screensaver" else "focus"
                    val outcome = if (changes) "-> reported $truth (was $lastEmitted)" else "-> kept $lastEmitted"
                    if (checked != null && checked != truth) {
                        logger.i { "Confirm: last event was $checked but $truth is on screen" }
                        recordCorrection("confirm: event=$checked $what=$truth $outcome")
                    } else if (checked == null && changes) {
                        logger.i { "Confirm: window change, $truth is on screen" }
                        recordCorrection("confirm: window change $what=$truth $outcome")
                    }
                    if (changes) publish(truth)
                }
            }
            if (eventYoung || changeYoung) {
                val settledAt = maxOf(
                    if (eventYoung) pendingEventAtMs else Long.MIN_VALUE,
                    if (changeYoung) changeAt!! else Long.MIN_VALUE,
                ) + delayMs
                pendingSinceMs = settledAt - delayMs
                confirmJob = helpers.launch {
                    delay(settledAt - now)
                    lock.withLock {
                        ensureActive()
                        confirm()
                    }
                }
            }
        }

        // Debounced: a burst of events leads to one check once things settle. Called under lock.
        // A package event restarts the wait, so the app it names gets the full delay to take
        // focus; a window or screen change never pushes a pending check back (the check sees
        // it is recent and checks again a delay later). A steady stream of package events can
        // postpone a check by at most one more delay.
        fun scheduleConfirm(packageEvent: Boolean) {
            if (!packageEvent) lastChangeAtMs = nowMs()
            if (!packageEvent && confirmJob?.isActive == true) return
            confirmJob?.cancel()
            val delayMs = settings.value.confirmDelayMs
            val now = nowMs()
            val since = pendingSinceMs ?: now.also { pendingSinceMs = it }
            val waitMs = minOf(delayMs, since + MAX_CONFIRM_POSTPONE_FACTOR * delayMs - now)
                .coerceAtLeast(0)
            confirmJob = helpers.launch {
                delay(waitMs)
                lock.withLock {
                    ensureActive()  // cancelled while waiting for the lock
                    confirm()
                }
            }
        }

        // Settings in force, logged only while the option is on (so nothing is written while off).
        helpers.launch {
            settings.collect { s ->
                if (s.confirmWithFocus) recordCorrection("settings: confirm=on (${s.confirmDelayMs} ms)")
            }
        }
        // Focus confirmation's helpers exist only while it's on, so with it off no screen
        // receiver is registered. Keyed on the toggle alone: changing the delay mustn't restart
        // screen tracking, which would forget a screensaver that is already running.
        helpers.launch {
            settings.map { it.confirmWithFocus }.distinctUntilChanged().collectLatest { on ->
                if (!on) {
                    lock.withLock { cancelConfirm() }
                    return@collectLatest
                }
                coroutineScope {
                    launch {
                        windowChanges
                            .catch { e -> logger.e(e) { "Window changes failed: ${e.message}" } }
                            .collect { lock.withLock { if (focusReadable()) scheduleConfirm(packageEvent = false) } }
                    }
                    // Waking from the screensaver may bring no app event, so re-confirm on
                    // screen changes (not on the first value, which is the state at start).
                    var first = true
                    screen
                        .catch { e -> logger.e(e) { "Screen state failed: ${e.message}" } }
                        .collect { state ->
                            lock.withLock {
                                screenState = state
                                if (first) first = false
                                else if (!state.on) cancelConfirm()
                                else if (focusReadable()) scheduleConfirm(packageEvent = false)
                            }
                        }
                }
            }
        }

        source.collect { pkg ->
            lock.withLock {
                if (settings.value.confirmWithFocus && focusReadable()) {
                    // The first package event of a pending check starts its cap afresh, so
                    // window changes before it can't use up the event's delay.
                    if (pendingEvent == null) pendingSinceMs = null
                    pendingEvent = pkg
                    pendingEventAtMs = nowMs()
                    scheduleConfirm(packageEvent = true)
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

        /** Whether a window of [pkg] (of any type, e.g. a screensaver) has input focus. */
        internal fun packageHasFocusedWindow(pkg: String): Boolean {
            val windows = Fire2MqttAccessibilityService.instance?.windows ?: return false
            return windows.any { w ->
                w.isFocused && (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    w.getRoot(0)
                } else {
                    w.root
                })?.packageName?.toString() == pkg
            }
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
