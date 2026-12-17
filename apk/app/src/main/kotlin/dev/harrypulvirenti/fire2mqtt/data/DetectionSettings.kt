package dev.harrypulvirenti.fire2mqtt.data

/**
 * Optional current-app detection aids, both off by default so the original detection stays
 * unchanged unless the user opts in on the setup screen.
 *
 * - [confirmWithFocus]: after any window event (or a window-list change), wait
 *   [confirmDelayMs] and report the app whose window actually has focus, instead of trusting
 *   the event's package. Fixes stale launcher / System UI / panel events on slow devices.
 * - [periodicCheck]: while the screen is on, compare the focused app with the reported one
 *   every [periodicIntervalS] seconds and correct (and log) any mismatch.
 */
data class DetectionSettings(
    val confirmWithFocus: Boolean = false,
    val confirmDelayMs: Long = DEFAULT_CONFIRM_DELAY_MS,
    val periodicCheck: Boolean = false,
    val periodicIntervalS: Int = DEFAULT_PERIODIC_INTERVAL_S,
) {
    companion object {
        const val DEFAULT_CONFIRM_DELAY_MS = 500L
        const val MIN_CONFIRM_DELAY_MS = 100L
        const val MAX_CONFIRM_DELAY_MS = 3_000L
        const val CONFIRM_DELAY_STEP_MS = 100L

        const val DEFAULT_PERIODIC_INTERVAL_S = 30
        const val MIN_PERIODIC_INTERVAL_S = 5
        const val MAX_PERIODIC_INTERVAL_S = 600
        const val PERIODIC_INTERVAL_STEP_S = 5

        fun clampDelay(ms: Long): Long = ms.coerceIn(MIN_CONFIRM_DELAY_MS, MAX_CONFIRM_DELAY_MS)
        fun clampInterval(s: Int): Int = s.coerceIn(MIN_PERIODIC_INTERVAL_S, MAX_PERIODIC_INTERVAL_S)
    }
}
