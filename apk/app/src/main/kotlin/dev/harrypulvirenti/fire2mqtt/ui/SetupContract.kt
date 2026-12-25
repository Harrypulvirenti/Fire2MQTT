package dev.harrypulvirenti.fire2mqtt.ui

import androidx.compose.runtime.Immutable
import dev.harrypulvirenti.fire2mqtt.R
import dev.harrypulvirenti.fire2mqtt.data.DetectionSettings

/**
 * The frozen state contract between the setup UI (Compose) and its logic (SetupViewModel).
 *
 * The UI is a pure function of [SetupUiState] and emits events through plain lambdas
 * hoisted from the ViewModel (see SetupDashboard's parameters). Keeping the screen
 * stateless lets it render in @Preview with no-op lambdas and no Android dependencies.
 * Status text is carried as a [TextValue] the UI resolves at render time.
 */

/** Live connection / service status, driving the status panel + global badge. */
enum class ConnState(val label: Int) {
    Disconnected(R.string.conn_disconnected),
    Testing(R.string.status_testing),
    Connected(R.string.status_connected),
    Failed(R.string.conn_failed),
    Connecting(R.string.connecting),
    Running(R.string.status_connected),
    Reconnecting(R.string.reconnecting),
    LoginRefused(R.string.login_refused),
    Unreachable(R.string.broker_unreachable),
}

/**
 * Permission state. On Fire OS the app self-enables Accessibility + Notification-listener
 * access via WRITE_SECURE_SETTINGS (see SecureSettingsManager) — these two are all that's
 * needed. [accessibilityBlocked] flags a device that has the setting but refuses to bind the
 * service (Fire OS 6.7); Current App then needs [usageAccess] (granted over ADB).
 */
@Immutable
data class Perms(
    val accessibility: Boolean = false,
    val notification: Boolean = false,
    val accessibilityBlocked: Boolean = false,
    val usageAccess: Boolean = false,
) {
    val grantedCount: Int = listOf(accessibility, notification).count { it }
    val allGranted: Boolean = accessibility && notification
}

@Immutable
data class SetupUiState(
    val host: String = "",
    val port: Int = 1883,
    val username: String = "",
    val password: String = "",
    val useTls: Boolean = false,
    val deviceId: String = "fire_tv",
    val topicPrefix: String = "fire2mqtt",
    val connection: ConnState = ConnState.Disconnected,
    /** Status subline as a resource ref, e.g. msg_connected(host, port). Resolved by the UI. */
    val connectionMessage: TextValue = TextValue.TextResource(R.string.msg_no_broker),
    val perms: Perms = Perms(),
    /** Whether WRITE_SECURE_SETTINGS is held — the one-time ADB grant that unlocks self-enable. */
    val writeSecureSettings: Boolean = false,
    /** This device's LAN IP, shown in the one-time ADB command. */
    val adbIp: String = "",
    val isServiceRunning: Boolean = false,
    val canRestart: Boolean = false,
    val testing: Boolean = false,
    val probeMessage: TextValue? = null,
    /** Opt-in current-app detection aid (off by default). */
    val detection: DetectionSettings = DetectionSettings(),
    /** False until the off-thread initial load completes; gates the launch splash. */
    val ready: Boolean = false,
) {
    /** Only the first manual start requires a successful probe and both permissions. */
    val canStart: Boolean
        get() = canRestart || (perms.allGranted &&
            (connection == ConnState.Connected || connection == ConnState.Running))

    // A broker transition must never disable the focused Stop button.
    val serviceButtonEnabled get() = isServiceRunning || canStart
}
