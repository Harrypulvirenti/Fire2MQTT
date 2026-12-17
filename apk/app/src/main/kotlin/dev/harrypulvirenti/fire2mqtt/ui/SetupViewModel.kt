package dev.harrypulvirenti.fire2mqtt.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.harrypulvirenti.fire2mqtt.R
import dev.harrypulvirenti.fire2mqtt.data.DetectionSettings
import dev.harrypulvirenti.fire2mqtt.data.PermissionChecker
import dev.harrypulvirenti.fire2mqtt.data.ProvisioningConfig
import dev.harrypulvirenti.fire2mqtt.data.SettingsRepository
import dev.harrypulvirenti.fire2mqtt.mqtt.ConnectionTester
import dev.harrypulvirenti.fire2mqtt.mqtt.TestResult
import dev.harrypulvirenti.fire2mqtt.service.Fire2MqttService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.annotation.KoinViewModel

@KoinViewModel
class SetupViewModel(
    private val app: Application,
    private val repository: SettingsRepository,
    private val permissionChecker: PermissionChecker,
    private val connectionTester: ConnectionTester,
    /** Dispatchers.IO in production (AppModule); injectable so tests stay deterministic. */
    private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val _state: MutableStateFlow<SetupUiState>

    /** Collected by the Compose UI. */
    val state: StateFlow<SetupUiState>

    /**
     * The initial DataStore load below. [applyProvisioning] joins it before writing so a slow
     * first load can't resolve last and clobber the pushed broker config back to the defaults.
     */
    private val initialLoad: Job

    init {
        // Seed an empty (ready = false) state, then populate off the main thread. The
        // launch splash (MainActivity) stays up until ready = true, so the settings read +
        // Settings.Secure writes + network enumeration below never block the first frame.
        _state = MutableStateFlow(SetupUiState())
        state = _state.asStateFlow()
        initialLoad = viewModelScope.launch {
            val s = repository.load() // DataStore reads on its own IO executor
            val detection = repository.detectionSettings.first()
            val snap = permSnapshot()
            _state.value = _state.value.copy(
                host        = s.host,
                port        = s.port,
                username    = s.username,
                password    = s.password,
                useTls      = s.useTls,
                deviceId    = s.deviceId,
                topicPrefix = s.topicPrefix,
                detection   = detection,
                connection  = ConnState.Disconnected,
                connectionMessage = if (s.host.isBlank()) TextValue.TextResource(R.string.msg_no_broker)
                                    else TextValue.TextResource(R.string.msg_not_tested),
                ready       = true,
            ).withPerms(snap)
                // Re-assert live service state in case the collector below ran first
                // (the copy above resets connection to Disconnected).
                .applyServiceRunning(Fire2MqttService.running.value)
        }
        // Mirror the service's actual lifecycle instead of setting flags optimistically:
        // this also catches the service stopping itself (blank host, fatal MQTT error).
        viewModelScope.launch {
            Fire2MqttService.running.collect { running ->
                _state.value = _state.value.applyServiceRunning(running)
            }
        }
    }

    private fun SetupUiState.applyServiceRunning(running: Boolean): SetupUiState = when {
        running -> copy(
            isServiceRunning  = true,
            connection        = ConnState.Running,
            connectionMessage = TextValue.TextResource(R.string.msg_publishing),
        )
        // Falling edge: the service was running and is now gone. The broker was
        // reachable while it ran, so fall back to Connected (matches pre-flow behavior).
        isServiceRunning -> copy(
            isServiceRunning  = false,
            connection        = ConnState.Connected,
            connectionMessage = TextValue.TextResource(R.string.msg_service_stopped),
        )
        else -> this
    }

    // -------------------------------------------------------------------------
    // Field setters (hoisted to the UI as lambdas). UI state updates synchronously
    // so typing stays responsive; persistence is a suspend DataStore write
    // (serialized in launch order on the main-dispatcher viewModelScope).
    // -------------------------------------------------------------------------

    fun updateHost(value: String) {
        viewModelScope.launch { repository.setHost(value) }
        _state.value = _state.value.copy(
            host = value,
            connection = ConnState.Disconnected,
            connectionMessage = if (value.isBlank()) TextValue.TextResource(R.string.msg_no_broker)
                                else TextValue.TextResource(R.string.msg_not_tested),
        )
    }

    fun updatePort(value: Int) {
        val clamped = value.coerceIn(1, 65535)
        viewModelScope.launch { repository.setPort(clamped) }
        _state.value = _state.value.copy(port = clamped)
    }

    fun updateUsername(value: String) {
        viewModelScope.launch { repository.setUsername(value) }
        _state.value = _state.value.copy(username = value)
    }

    fun updatePassword(value: String) {
        viewModelScope.launch { repository.setPassword(value) }
        _state.value = _state.value.copy(password = value)
    }

    fun updateDeviceId(value: String) {
        viewModelScope.launch { repository.setDeviceId(value) }
        _state.value = _state.value.copy(deviceId = value)
    }

    fun updateTopicPrefix(value: String) {
        viewModelScope.launch { repository.setTopicPrefix(value) }
        _state.value = _state.value.copy(topicPrefix = value)
    }

    // Current-app detection aids. Values are clamped here and in the repository; the
    // watcher picks changes up from the DataStore flow straight away.

    private fun updateDetection(change: (DetectionSettings) -> DetectionSettings) {
        val next = change(_state.value.detection).let {
            it.copy(
                confirmDelayMs = DetectionSettings.clampDelay(it.confirmDelayMs),
                periodicIntervalS = DetectionSettings.clampInterval(it.periodicIntervalS),
            )
        }
        _state.value = _state.value.copy(detection = next)
        viewModelScope.launch {
            repository.setConfirmWithFocus(next.confirmWithFocus)
            repository.setConfirmDelayMs(next.confirmDelayMs)
            repository.setPeriodicCheck(next.periodicCheck)
            repository.setPeriodicIntervalS(next.periodicIntervalS)
        }
    }

    fun updateConfirmWithFocus(value: Boolean) = updateDetection { it.copy(confirmWithFocus = value) }

    fun stepConfirmDelay(steps: Int) = updateDetection {
        it.copy(confirmDelayMs = it.confirmDelayMs + steps * DetectionSettings.CONFIRM_DELAY_STEP_MS)
    }

    fun updatePeriodicCheck(value: Boolean) = updateDetection { it.copy(periodicCheck = value) }

    fun stepPeriodicInterval(steps: Int) = updateDetection {
        it.copy(periodicIntervalS = it.periodicIntervalS + steps * DetectionSettings.PERIODIC_INTERVAL_STEP_S)
    }

    fun updateUseTls(value: Boolean) {
        val current = _state.value
        // Auto-switch between the well-known plaintext/TLS default ports, but only when the
        // current port is one of those defaults — never clobber a deliberately customized port.
        val newPort = when {
            value && current.port == PORT_PLAIN_DEFAULT -> PORT_TLS_DEFAULT
            !value && current.port == PORT_TLS_DEFAULT -> PORT_PLAIN_DEFAULT
            else -> current.port
        }
        viewModelScope.launch {
            repository.setUseTls(value)
            if (newPort != current.port) repository.setPort(newPort)
        }
        _state.value = current.copy(
            useTls = value,
            port = newPort,
            // Toggling transport invalidates any prior probe result.
            connection = ConnState.Disconnected,
            connectionMessage = if (current.host.isBlank())
                TextValue.TextResource(R.string.msg_no_broker)
            else TextValue.TextResource(R.string.msg_not_tested),
        )
    }

    /**
     * Apply broker settings pushed by HA's ADB provisioning (parsed in [MainActivity]).
     * Persists the provided fields, then reflects them in the UI so the dashboard opens
     * pre-filled with no remote typing. See [dev.harrypulvirenti.fire2mqtt.data.ProvisioningConfig].
     */
    fun applyProvisioning(config: ProvisioningConfig) {
        viewModelScope.launch {
            // Wait out the init load first: both write _state with no inherent ordering, and on a
            // fresh install the init load yields blanks — letting it land last would erase the
            // pushed config. Joining makes provisioning deterministically win.
            initialLoad.join()
            repository.applyProvisioning(config)
            val s = repository.load()
            _state.value = _state.value.copy(
                host        = s.host,
                port        = s.port,
                username    = s.username,
                password    = s.password,
                useTls      = s.useTls,
                deviceId    = s.deviceId,
                topicPrefix = s.topicPrefix,
                connection  = ConnState.Disconnected,
                connectionMessage = if (s.host.isBlank())
                    TextValue.TextResource(R.string.msg_no_broker)
                else TextValue.TextResource(R.string.msg_not_tested),
            )
            // A provisioned device should come online unattended — start the service as soon as
            // we have a broker host, instead of waiting for an on-TV Test → Start. The service's
            // own connect/retry loop handles reachability.
            if (s.host.isNotBlank()) launchService()
        }
    }

    // -------------------------------------------------------------------------
    // Connection / service control
    // -------------------------------------------------------------------------

    fun testConnection() {
        val current = _state.value
        if (current.host.isBlank()) {
            _state.value = current.copy(
                connection        = ConnState.Failed,
                connectionMessage = TextValue.TextResource(R.string.msg_no_host),
            )
            return
        }

        _state.value = current.copy(
            connection        = ConnState.Testing,
            connectionMessage = TextValue.TextResource(R.string.msg_connecting, listOf(current.host, current.port)),
        )

        viewModelScope.launch {
            val settings = repository.load()
            val result = connectionTester.test(settings)
            _state.value = _state.value.copy(
                connection        = when (result) {
                    is TestResult.Connected -> ConnState.Connected
                    else                   -> ConnState.Failed
                },
                connectionMessage = when (result) {
                    is TestResult.Connected ->
                        TextValue.TextResource(R.string.msg_connected, listOf(result.host, result.port))
                    is TestResult.TimedOut  ->
                        TextValue.TextResource(R.string.msg_timed_out, listOf(result.host, result.port))
                    is TestResult.BadHost   ->
                        TextValue.TextResource(R.string.msg_bad_host, listOf(result.host))
                    is TestResult.NoHost    ->
                        TextValue.TextResource(R.string.msg_no_host)
                    is TestResult.Failed    ->
                        TextValue.TextResource(R.string.msg_failed, listOf(result.reason))
                },
            )
        }
    }

    fun startService() {
        if (!_state.value.canStart) return
        launchService()
    }

    /**
     * Starts the foreground service without the [SetupUiState.canStart] UI gate (which requires a
     * prior successful Test Connection). Provisioning uses this so a device configured from Home
     * Assistant comes online unattended — the service runs its own connect/retry loop, so no
     * on-TV "Test → Start" step is needed.
     */
    private fun launchService() {
        // ContextCompat handles the API < 26 path (plain startService) — minSdk is 25.
        // UI state follows via the Fire2MqttService.running collector in init.
        androidx.core.content.ContextCompat.startForegroundService(
            app, Intent(app, Fire2MqttService::class.java),
        )
    }

    fun stopService() {
        // UI state follows via the Fire2MqttService.running collector in init.
        app.stopService(Intent(app, Fire2MqttService::class.java))
    }

    /**
     * Re-read live permission state (call from MainActivity.onResume and the "Re-check"
     * button). Auto-runs self-enable when WRITE_SECURE_SETTINGS is held. Off the main thread.
     */
    fun refreshPermissions() {
        viewModelScope.launch {
            val snap = permSnapshot()
            _state.value = _state.value.withPerms(snap)
        }
    }

    /** Live permission snapshot. Reads (and self-enables) on the IO dispatcher. */
    private data class PermSnapshot(
        val perms: Perms,
        val wss: Boolean,
        val adbIp: String,
    )

    private suspend fun permSnapshot(): PermSnapshot = withContext(ioDispatcher) {
        val wss = permissionChecker.hasWriteSecureSettings()
        // Once WRITE_SECURE_SETTINGS is held, self-enable both accesses automatically.
        if (wss) permissionChecker.enableAll()
        val accessibility = permissionChecker.hasAccessibility()
        PermSnapshot(
            perms = Perms(
                accessibility        = accessibility,
                notification         = permissionChecker.hasNotification(),
                accessibilityBlocked = accessibility && !awaitAccessibilityBound(),
                usageAccess          = permissionChecker.hasUsageAccess(),
            ),
            wss   = wss,
            adbIp = localIp(),
        )
    }

    /**
     * A just-enabled service binds a moment later, so give it [ACCESSIBILITY_BIND_WAIT_MS]
     * before calling it blocked. A device that refuses it (Fire OS 6.7) never binds.
     */
    private suspend fun awaitAccessibilityBound(): Boolean {
        repeat((ACCESSIBILITY_BIND_WAIT_MS / ACCESSIBILITY_BIND_POLL_MS).toInt()) {
            if (permissionChecker.isAccessibilityBound()) return true
            delay(ACCESSIBILITY_BIND_POLL_MS)
        }
        return permissionChecker.isAccessibilityBound()
    }

    private fun SetupUiState.withPerms(snap: PermSnapshot): SetupUiState = copy(
        perms               = snap.perms,
        writeSecureSettings = snap.wss,
        adbIp               = snap.adbIp,
    )

    /** This device's LAN IPv4 (mirrors Fire2MqttService.getLocalIpAddress) for the ADB command. */
    private fun localIp(): String = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { !it.isLoopbackAddress && it.hostAddress?.contains(':') == false }
            ?.hostAddress ?: "<device-ip>"
    } catch (_: Exception) {
        "<device-ip>"
    }

    companion object {
        private const val PORT_PLAIN_DEFAULT = 1883
        private const val PORT_TLS_DEFAULT = 8883
        private const val ACCESSIBILITY_BIND_WAIT_MS = 3_000L
        private const val ACCESSIBILITY_BIND_POLL_MS = 250L
    }
}
