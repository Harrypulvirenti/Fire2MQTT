package dev.harrypulvirenti.fire2mqtt.commands

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

private val logger = Logger.withTag("Fire2MQTT/Accessibility")

/**
 * AccessibilityService used for two things:
 *   1. Key event injection (HOME, BACK, DPAD, etc.) via [sendKey].
 *   2. Foreground-app detection via TYPE_WINDOW_STATE_CHANGED — published on
 *      [foregroundPackages]. This replaces UsageStatsManager (PACKAGE_USAGE_STATS),
 *      which cannot be granted on Fire OS for a sideloaded app.
 *
 * Note: INJECT_EVENTS requires system signature for a sideloaded APK. This service
 * provides the only viable alternative — AccessibilityService global actions + key events.
 * The service is enabled programmatically via WRITE_SECURE_SETTINGS (see SecureSettingsManager).
 *
 * Key presses are dispatched by calling the static [sendKey] method from the service,
 * which is called by [CommandRouter].
 */
class Fire2MqttAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        logger.i { "Accessibility service connected" }
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            windowChangesMutable.tryEmit(Unit)
        }
        val pkg = event?.let { decideForegroundPackage(it, packageName, windows) } ?: return
        foregroundPackagesMutable.tryEmit(pkg)
    }

    override fun onInterrupt() = Unit

    fun dispatchKey(keyCode: Int) {
        // A sideloaded app can't inject raw key events (needs system INJECT_EVENTS), so
        // navigation/system keys go through AccessibilityService global actions.
        val action = globalActionFor(keyCode, Build.VERSION.SDK_INT)
        if (action != null && performGlobalAction(action)) return
        // The DPAD global actions are only in the public SDK from API 33, so older devices may
        // reject them. Fall back to moving accessibility focus through the UI ourselves.
        if (focusMoveFor(keyCode) != null) {
            if (!moveFocus(keyCode)) logger.w { "DPAD key $keyCode could not be delivered" }
            return
        }
        // Media transport keys still route through the active media session. Anything else
        // landing here is dropped by MediaSessionService, so say so for field debugging.
        if (keyCode !in MediaTransport.MEDIA_KEYS) {
            logger.w { "Key $keyCode has no usable global action on SDK ${Build.VERSION.SDK_INT}; it will be ignored" }
        }
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    /**
     * Delivers a DPAD key by acting on the input-focused node: CENTER clicks it, a direction
     * moves focus to the nearest focusable node that way. Needs `canRetrieveWindowContent`.
     */
    private fun moveFocus(keyCode: Int): Boolean {
        val move = focusMoveFor(keyCode) ?: return false
        val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return when (move) {
            FocusMove.Click -> focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            is FocusMove.Direction ->
                focused.focusSearch(move.direction)?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ?: false
        }
    }

    internal sealed interface FocusMove {
        data object Click : FocusMove
        data class Direction(val direction: Int) : FocusMove
    }

    companion object {
        var instance: Fire2MqttAccessibilityService? = null

        /** How [moveFocus] delivers a DPAD key, or null for non-DPAD keys. Pure for testing. */
        internal fun focusMoveFor(keyCode: Int): FocusMove? = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> FocusMove.Direction(View.FOCUS_UP)
            KeyEvent.KEYCODE_DPAD_DOWN -> FocusMove.Direction(View.FOCUS_DOWN)
            KeyEvent.KEYCODE_DPAD_LEFT -> FocusMove.Direction(View.FOCUS_LEFT)
            KeyEvent.KEYCODE_DPAD_RIGHT -> FocusMove.Direction(View.FOCUS_RIGHT)
            KeyEvent.KEYCODE_DPAD_CENTER -> FocusMove.Click
            else -> null
        }

        /**
         * Maps a key code to the AccessibilityService global action that delivers it, or null
         * when none applies (those keys fall back to focus navigation or the media-session path).
         * The DPAD actions are public from API 33 but are attempted from API 30 (Fire OS 8),
         * where some builds honour them; a rejected attempt falls back to focus navigation.
         * Pure for testing.
         */
        internal fun globalActionFor(keyCode: Int, sdkInt: Int): Int? = when (keyCode) {
            KeyEvent.KEYCODE_HOME -> GLOBAL_ACTION_HOME
            KeyEvent.KEYCODE_BACK -> GLOBAL_ACTION_BACK
            KeyEvent.KEYCODE_APP_SWITCH -> GLOBAL_ACTION_RECENTS
            // KEYCODE_SLEEP can't be injected or sent as a media key; locking the screen is the
            // closest global action (API 28+) and sends the device to sleep.
            KeyEvent.KEYCODE_SLEEP ->
                if (sdkInt >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else null
            KeyEvent.KEYCODE_DPAD_UP -> dpadAction(GLOBAL_ACTION_DPAD_UP, sdkInt)
            KeyEvent.KEYCODE_DPAD_DOWN -> dpadAction(GLOBAL_ACTION_DPAD_DOWN, sdkInt)
            KeyEvent.KEYCODE_DPAD_LEFT -> dpadAction(GLOBAL_ACTION_DPAD_LEFT, sdkInt)
            KeyEvent.KEYCODE_DPAD_RIGHT -> dpadAction(GLOBAL_ACTION_DPAD_RIGHT, sdkInt)
            KeyEvent.KEYCODE_DPAD_CENTER -> dpadAction(GLOBAL_ACTION_DPAD_CENTER, sdkInt)
            else -> null
        }

        private fun dpadAction(action: Int, sdkInt: Int): Int? =
            if (sdkInt >= Build.VERSION_CODES.R) action else null

        /**
         * The full decision behind [onAccessibilityEvent]: which package (if any) counts as a
         * genuine foreground-app change. Pulled out as a pure function — taking the event,
         * this service's own package name, and the current window list as plain arguments —
         * so the exact logic the override runs in production is what gets exercised in tests,
         * not a reimplementation of it. Returns null when the event should be ignored.
         */
        internal fun decideForegroundPackage(
            event: AccessibilityEvent,
            ownPackageName: String,
            windows: List<AccessibilityWindowInfo>?,
        ): String? {
            if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return null
            val pkg = event.packageName?.toString() ?: return null
            // Ignore our own UI and obvious non-app windows (system UI / IME overlays).
            if (pkg == ownPackageName || pkg.isBlank()) return null
            // Quick-settings panels, System UI chrome, and IME popups fire this same event type
            // but aren't app switches — e.g. a player's captions/audio overlay on top of the app
            // that's actually still playing. Only trust windows the framework tags as
            // TYPE_APPLICATION.
            if (!isApplicationWindow(event.windowId, windows)) return null
            return pkg
        }

        /**
         * True unless the window list positively identifies [windowId] as non-application
         * chrome (TYPE_SYSTEM, TYPE_INPUT_METHOD, TYPE_ACCESSIBILITY_OVERLAY, …). Requires
         * `flagRetrieveInteractiveWindows`; if the window list is unavailable we allow the
         * event through rather than silently dropping all foreground-app detection.
         */
        internal fun isApplicationWindow(
            windowId: Int,
            windows: List<AccessibilityWindowInfo>?,
        ): Boolean {
            val window = windows?.firstOrNull { it.id == windowId } ?: return true
            return window.type == AccessibilityWindowInfo.TYPE_APPLICATION
        }

        // Buffered (replay=1) so a late collector still sees the current foreground app.
        private val foregroundPackagesMutable = MutableSharedFlow<String>(
            replay = 1,
            extraBufferCapacity = 8,
        )

        /** Emits the package name of each app that comes to the foreground. */
        val foregroundPackages: SharedFlow<String> = foregroundPackagesMutable.asSharedFlow()

        // No replay: only changes after collection starts matter. Ticks may be dropped when
        // nobody keeps up, which is fine because consumers debounce them anyway.
        private val windowChangesMutable = MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
        )

        /** Ticks when the window list changes (TYPE_WINDOWS_CHANGED), e.g. a panel closing. */
        val windowChanges: SharedFlow<Unit> = windowChangesMutable.asSharedFlow()

        fun sendKey(keyCode: Int): Boolean {
            return instance?.let {
                it.dispatchKey(keyCode)
                true
            } ?: run {
                logger.w { "AccessibilityService not connected — key $keyCode dropped" }
                false
            }
        }
    }
}
