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
import dev.harrypulvirenti.fire2mqtt.mqtt.BrokerStatus
import dev.harrypulvirenti.fire2mqtt.service.BrokerSession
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
import kotlinx.coroutines.isActive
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
    private var probe: Job? = null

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
            val current = _state.value
            _state.value = current.copy(
                host        = s.host,
                port        = s.port,
                username    = s.username,
                password    = s.password,
                useTls      = s.useTls,
                deviceId    = s.deviceId,
                topicPrefix = s.topicPrefix,
                detection   = detection,
                // A service stop can arrive while the initial settings read is suspended.
                connectionMessage = if (current.canRestart) current.connectionMessage
                    else TextValue.TextResource(if (s.host.isBlank()) R.string.msg_no_broker else R.string.msg_not_tested),
                ready       = true,
            ).withPerms(snap)
                .withBroker(BrokerSession.status.value)
        }
        viewModelScope.launch {
            BrokerSession.status.collect { status ->
                if (_state.value.isServiceRunning != (status != BrokerStatus.Stopped)) probe?.cancel()
                _state.value = _state.value.withBroker(status)
            }
        }
    }

    private fun SetupUiState.withBroker(status: BrokerStatus): SetupUiState {
        val (state, message) = when (status) {
            BrokerStatus.Stopped -> {
                if (!isServiceRunning) return this
                ConnState.Disconnected to R.string.msg_service_stopped
            }
            BrokerStatus.Connecting -> ConnState.Connecting to R.string.msg_connecting_live
            BrokerStatus.Publishing -> ConnState.Running to R.string.msg_publishing
            BrokerStatus.Reconnecting -> ConnState.Reconnecting to R.string.msg_retrying
            BrokerStatus.LoginRefused -> ConnState.LoginRefused to R.string.msg_retrying
            BrokerStatus.Unreachable -> ConnState.Unreachable to R.string.msg_retrying
        }
        val running = status != BrokerStatus.Stopped
        return copy(
            isServiceRunning = running,
            connection = state,
            connectionMessage = TextValue.TextResource(message),
            canRestart = !running,
            testing = testing && running && isServiceRunning,
            probeMessage = null,
        )
    }

    private fun SetupUiState.settingsChanged(): SetupUiState {
        probe?.cancel()
        return copy(
            testing = false,
            probeMessage = null,
            canRestart = false,
            connection = ConnState.Disconnected,
            connectionMessage = TextValue.TextResource(
                if (host.isBlank()) R.string.msg_no_broker else R.string.msg_not_tested
            ),
        ).withBroker(BrokerSession.status.value)
    }

    // -------------------------------------------------------------------------
    // Field setters (hoisted to the UI as lambdas). UI state updates synchronously
    // so typing stays responsive; persistence is a suspend DataStore write
    // (serialized in launch order on the main-dispatcher viewModelScope).
    // -------------------------------------------------------------------------

    fun updateHost(value: String) {
        viewModelScope.launch { repository.setHost(value) }
        _state.value = _state.value.copy(host = value).settingsChanged()
    }

    fun updatePort(value: Int) {
        val clamped = value.coerceIn(1, 65535)
        viewModelScope.launch { repository.setPort(clamped) }
        _state.value = _state.value.copy(port = clamped).settingsChanged()
    }

    fun updateUsername(value: String) {
        viewModelScope.launch { repository.setUsername(value) }
        _state.value = _state.value.copy(username = value).settingsChanged()
    }

    fun updatePassword(value: String) {
        viewModelScope.launch { repository.setPassword(value) }
        _state.value = _state.value.copy(password = value).settingsChanged()
    }

    fun updateDeviceId(value: String) {
        viewModelScope.launch { repository.setDeviceId(value) }
        _state.value = _state.value.copy(deviceId = value)
    }

    fun updateTopicPrefix(value: String) {
        viewModelScope.launch { repository.setTopicPrefix(value) }
        _state.value = _state.value.copy(topicPrefix = value)
    }

    // Current-app detection aid. Values are clamped here and in the repository; the
    // watcher picks changes up from the DataStore flow straight away.

    private fun updateDetection(change: (DetectionSettings) -> DetectionSettings) {
        val next = change(_state.value.detection).let {
            it.copy(confirmDelayMs = DetectionSettings.clampDelay(it.confirmDelayMs))
        }
        _state.value = _state.value.copy(detection = next)
        viewModelScope.launch { repository.setDetection(next) }
    }

    fun updateConfirmWithFocus(value: Boolean) = updateDetection { it.copy(confirmWithFocus = value) }

    fun stepConfirmDelay(steps: Int) = updateDetection {
        it.copy(confirmDelayMs = it.confirmDelayMs + steps * DetectionSettings.CONFIRM_DELAY_STEP_MS)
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
        _state.value = current.copy(useTls = value, port = newPort).settingsChanged()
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
            ).settingsChanged()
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
        if (current.testing) return
        if (current.host.isBlank()) {
            showProbe(TestResult.NoHost)
            return
        }
        _state.value = if (current.isServiceRunning) current.copy(testing = true, probeMessage = null)
        else current.copy(
            testing = true,
            canRestart = false,
            connection = ConnState.Testing,
            connectionMessage = TextValue.TextResource(R.string.msg_connecting, listOf(current.host, current.port)),
        )
        probe = viewModelScope.launch {
            val result = connectionTester.test(repository.load())
            if (isActive) showProbe(result)
        }
    }

    private fun showProbe(result: TestResult) {
        val message = when (result) {
            is TestResult.Connected ->
                TextValue.TextResource(R.string.msg_connected, listOf(result.host, result.port))
            is TestResult.TimedOut  ->
                TextValue.TextResource(R.string.msg_timed_out, listOf(result.host, result.port))
            is TestResult.BadHost   ->
                TextValue.TextResource(R.string.msg_bad_host, listOf(result.host))
            is TestResult.NoHost    ->
                TextValue.TextResource(R.string.msg_no_host)
            is TestResult.Failed ->
                TextValue.TextResource(if (result.loginRefused) R.string.login_refused else R.string.broker_unreachable)
        }
        val current = _state.value
        _state.value = if (current.isServiceRunning) current.copy(testing = false, probeMessage = message)
        else current.copy(
            testing = false,
            connection = if (result is TestResult.Connected) ConnState.Connected else ConnState.Failed,
            connectionMessage = message,
        )
    }

    fun startService() {
        if (!_state.value.canStart) return
        launchService()
    }

    /**
     * Starts the foreground service without the [SetupUiState.canStart] UI gate (which requires a
     * prior successful Test Connection or a restart). Provisioning uses this so a device configured from Home
     * Assistant comes online unattended — the service runs its own connect/retry loop, so no
     * on-TV "Test → Start" step is needed.
     */
    private fun launchService() {
        // ContextCompat handles the API < 26 path (plain startService) — minSdk is 25.
        // UI state follows via the BrokerSession.status collector in init.
        androidx.core.content.ContextCompat.startForegroundService(
            app, Intent(app, Fire2MqttService::class.java),
        )
    }

    fun stopService() {
        // UI state follows via the BrokerSession.status collector in init.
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
