package dev.harrypulvirenti.fire2mqtt.data

/**
 * Optional current-app detection aid, off by default so the original detection stays
 * unchanged unless the user opts in on the setup screen.
 *
 * [confirmWithFocus]: after a window event (or a window-list change), wait [confirmDelayMs]
 * and report the app whose window actually has focus, instead of trusting the event's
 * package. Fixes stale launcher / System UI / panel events on slow devices.
 */
data class DetectionSettings(
    val confirmWithFocus: Boolean = false,
    val confirmDelayMs: Long = DEFAULT_CONFIRM_DELAY_MS,
) {
    companion object {
        const val DEFAULT_CONFIRM_DELAY_MS = 500L
        const val MIN_CONFIRM_DELAY_MS = 100L
        const val MAX_CONFIRM_DELAY_MS = 3_000L
        const val CONFIRM_DELAY_STEP_MS = 100L

        fun clampDelay(ms: Long): Long = ms.coerceIn(MIN_CONFIRM_DELAY_MS, MAX_CONFIRM_DELAY_MS)
    }
}
