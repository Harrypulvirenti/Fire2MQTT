package dev.harrypulvirenti.fire2mqtt.system

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityWindowInfo
import co.touchlab.kermit.Logger
import dev.harrypulvirenti.fire2mqtt.commands.Fire2MqttAccessibilityService
import dev.harrypulvirenti.fire2mqtt.data.DetectionSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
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

// A pending focus check can be pushed back by new events, but never past this many delays
// after it was first scheduled, so a steady stream of events can't hold Current App forever.
internal const val MAX_CONFIRM_POSTPONE_FACTOR = 2L

// Most package events a pending check holds; older ones beyond this get the original handling.
internal const val MAX_PENDING_EVENTS = 32

// A failing lookup reads as "can't tell"; cancellation still cancels.
private inline fun <T> orNull(block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    logger.w(e) { "Focus lookup failed: ${e.message}" }
    null
}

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
    /** The focused app window's package. Called outside the watcher's lock; may be slow. */
    private val focusedAppPackage: suspend () -> String? = {
        withContext(Dispatchers.Default) { focusedApplicationPackage() }
    },
    /** The screensaver's package, reported while it runs (its window may not be an app window). */
    private val dreamPackage: suspend () -> String? = { null },
    /** Whether a window of [pkg] has focus, e.g. a screensaver that was running before tracking. */
    private val packageHasFocus: suspend (pkg: String) -> Boolean = { false },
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

        // All state below is only touched while holding [lock]. Focus lookups run outside it.
        val lock = Mutex()
        var lastEmitted: String? = null
        var lastAppAtMs: Long? = null
        var screenState = ScreenState(on = true, dreaming = false)
        // Package events a scheduled confirm is checking, with when each arrived, oldest first.
        val pendingEvents = ArrayDeque<Pair<String, Long>>()
        var lastChangeAtMs: Long? = null  // the latest window-list or screen change
        var pendingSinceMs: Long? = null  // when the pending check was first scheduled
        var confirmJob: Job? = null

        suspend fun publish(pkg: String, atMs: Long) {
            // Only an app *taking* focus opens the launcher flicker window; repeat events from
            // inside the same app mustn't swallow a real HOME press that follows them.
            if (pkg !in LAUNCHER_PACKAGES && pkg != lastEmitted) lastAppAtMs = atMs
            lastEmitted = pkg
            send(pkg)
        }

        // Original behaviour: trust each event, dropping launcher echoes inside the flicker
        // window. A delayed fallback passes [atMs], when the event arrived, so it filters the
        // same way the original path would have at that moment.
        suspend fun handleEvent(pkg: String, atMs: Long = nowMs()) {
            if (pkg in LAUNCHER_PACKAGES) {
                val sinceApp = lastAppAtMs?.let { atMs - it }
                if (sinceApp != null && sinceApp < LAUNCHER_FLICKER_WINDOW_MS) {
                    logger.d { "Ignoring launcher event $pkg ${sinceApp}ms after an app took focus" }
                    return
                }
            }
            publish(pkg, atMs)
        }

        fun cancelConfirm() {
            confirmJob?.cancel()
            confirmJob = null
            pendingEvents.clear()
            pendingSinceMs = null
        }

        // Starts a check after [waitMs]; set once [confirm] exists (they refer to each other).
        var launchConfirm: (Long) -> Unit = {}

        fun stillOn() = settings.value.confirmWithFocus && screenState.on

        // Debounced: a burst of events leads to one check once things settle. Called under lock.
        // A package event restarts the wait, so the app it names gets the full delay to take
        // focus; a window or screen change never pushes a pending check back (the check sees
        // it is recent and checks again a delay later). A steady stream of package events can
        // postpone a check by at most one more delay. Nothing is scheduled while the screen is off.
        fun scheduleConfirm(packageEvent: Boolean) {
            if (!packageEvent) lastChangeAtMs = nowMs()
            if (!packageEvent && confirmJob?.isActive == true) return
            confirmJob?.cancel()
            val delayMs = settings.value.confirmDelayMs
            val now = nowMs()
            val since = pendingSinceMs ?: now.also { pendingSinceMs = it }
            val waitMs = minOf(delayMs, since + MAX_CONFIRM_POSTPONE_FACTOR * delayMs - now)
                .coerceAtLeast(0)
            launchConfirm(waitMs)
        }

        // What is really on screen: the screensaver while it runs, else the focused app window.
        // Cancelled (by a newer event, the option turning off or the screen going off) at any
        // point up to publishing, including during the focus lookup.
        suspend fun confirm() {
            // This check's own job: inside this function a bare ensureActive() would check the
            // whole flow's scope instead.
            val self = currentCoroutineContext()[Job]
            fun finishedHere() { if (confirmJob === self) confirmJob = null }

            // What is being checked, read under the lock.
            var lookupStartedAtMs = 0L
            val (lastEvent, knownDreaming) = lock.withLock {
                self?.ensureActive()
                if (!stillOn()) {
                    pendingEvents.clear(); pendingSinceMs = null; finishedHere()
                    return
                }
                lookupStartedAtMs = nowMs()
                pendingEvents.lastOrNull()?.first to screenState.dreaming
            }

            // The lookups, outside the lock: they can be slow, and must not hold up events.
            // The screensaver: from the screen broadcasts, or seen directly when it was already
            // running before tracking started (no public API reports that), or its own event.
            val dreamPkg = orNull { dreamPackage() }
            val dreaming = knownDreaming || (dreamPkg != null &&
                (orNull { packageHasFocus(dreamPkg) } == true || lastEvent == dreamPkg))
            val truth = if (dreaming) dreamPkg else orNull { focusedAppPackage() }

            lock.withLock {
                // Anything that cancelled this check during the lookup wins, and the option or
                // the screen may have changed without cancelling it yet: check both again.
                self?.ensureActive()
                pendingSinceMs = null
                finishedHere()
                if (!stillOn()) {
                    pendingEvents.clear()
                    return
                }
                // Something that happened less than a delay ago (the wait was capped by a
                // stream of events, or a change came in while this check was pending) may not
                // have settled yet: report what is on screen now, and check again a full delay
                // after it. Events that have settled are handled now; young ones are kept for
                // that later check, so a steady stream can't hold older events back.
                val now = nowMs()
                val delayMs = settings.value.confirmDelayMs
                val checked = mutableListOf<Pair<String, Long>>()
                while (pendingEvents.isNotEmpty() && now - pendingEvents.first().second >= delayMs) {
                    checked += pendingEvents.removeFirst()
                }
                val lastEventAt = pendingEvents.lastOrNull()?.second
                val eventYoung = lastEventAt != null
                val changeAt = lastChangeAtMs
                val changeYoung = changeAt != null && now - changeAt < delayMs
                // A change during a lookup slower than the delay is no longer young, but the
                // lookup may have read focus before it: check again now.
                val changedDuringLookup = changeAt != null && changeAt >= lookupStartedAtMs
                val event = checked.lastOrNull()?.first
                when (truth) {
                    // Can't tell. Package events get the original handling, replayed in order
                    // with their arrival times so launcher echoes are filtered as before; a
                    // window or screen change alone keeps the last confirmed app.
                    null -> checked.forEach { (pkg, at) -> handleEvent(pkg, at) }
                    OWN_PACKAGE -> {}  // our own setup screen; keep the last report
                    else -> {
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
                        if (changes) publish(truth, now)
                    }
                }
                if (eventYoung || changeYoung || changedDuringLookup) {
                    val settledAt = maxOf(
                        if (eventYoung) lastEventAt!! + delayMs else Long.MIN_VALUE,
                        if (changeYoung || changedDuringLookup) changeAt!! + delayMs else Long.MIN_VALUE,
                        now,
                    )
                    pendingSinceMs = settledAt - delayMs
                    launchConfirm(settledAt - now)
                }
            }
        }

        launchConfirm = { waitMs ->
            confirmJob = helpers.launch {
                delay(waitMs)
                confirm()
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
                            .collect {
                                lock.withLock {
                                    if (screenState.on && focusReadable()) scheduleConfirm(packageEvent = false)
                                }
                            }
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
                // With the screen off there is nothing to confirm against: original handling.
                if (settings.value.confirmWithFocus && screenState.on && focusReadable()) {
                    // The first package event of a pending check starts its cap afresh, so
                    // window changes before it can't use up the event's delay.
                    if (pendingEvents.isEmpty()) pendingSinceMs = null
                    pendingEvents.addLast(pkg to nowMs())
                    // A bound on what a check holds: the oldest get the original handling.
                    while (pendingEvents.size > MAX_PENDING_EVENTS) {
                        val (old, at) = pendingEvents.removeFirst()
                        handleEvent(old, at)
                    }
                    scheduleConfirm(packageEvent = true)
                } else {
                    // The confirm path can't take this event (e.g. the accessibility service
                    // disconnected and UsageStats took over). Events a check still holds go to
                    // the original handling first, in order, so none of them can later
                    // overwrite this newer one.
                    if (pendingEvents.isNotEmpty() || confirmJob != null) {
                        val held = pendingEvents.toList()
                        cancelConfirm()
                        held.forEach { (old, at) -> handleEvent(old, at) }
                    }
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
