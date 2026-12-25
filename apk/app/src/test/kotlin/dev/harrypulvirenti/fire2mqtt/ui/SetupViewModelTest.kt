package dev.harrypulvirenti.fire2mqtt.ui

import dev.harrypulvirenti.fire2mqtt.data.DetectionSettings
import kotlinx.coroutines.flow.flowOf
import android.app.Application
import dev.harrypulvirenti.fire2mqtt.R
import dev.harrypulvirenti.fire2mqtt.data.PermissionChecker
import dev.harrypulvirenti.fire2mqtt.data.ProvisioningConfig
import dev.harrypulvirenti.fire2mqtt.data.SettingsRepository
import dev.harrypulvirenti.fire2mqtt.data.SettingsRepository.MqttSettings
import dev.harrypulvirenti.fire2mqtt.mqtt.ConnectionTester
import dev.harrypulvirenti.fire2mqtt.mqtt.TestResult
import dev.harrypulvirenti.fire2mqtt.service.BrokerSession
import dev.harrypulvirenti.fire2mqtt.mqtt.BrokerStatus
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

private val SETTINGS = MqttSettings(
    host = "192.168.1.10",
    port = 1883,
    username = "user",
    password = "pass",
    deviceId = "fire_tv",
    topicPrefix = "fire2mqtt",
)

@OptIn(ExperimentalCoroutinesApi::class)
class SetupViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var app: Application
    private lateinit var repository: SettingsRepository
    private lateinit var permissionChecker: PermissionChecker
    private lateinit var connectionTester: ConnectionTester

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        app = mockk(relaxed = true)
        repository = mockk(relaxed = true)
        coEvery { repository.load() } returns SETTINGS
        every { repository.detectionSettings } returns flowOf(DetectionSettings())
        permissionChecker = mockk {
            every { hasWriteSecureSettings() } returns true
            every { enableAll() } returns true
            every { hasAccessibility() } returns true
            every { hasNotification() } returns true
            every { isAccessibilityBound() } returns true
            every { hasUsageAccess() } returns false
        }
        connectionTester = mockk()
    }

    @AfterEach
    fun tearDown() {
        BrokerSession.stop()
        Dispatchers.resetMain()
        unmockkAll()
    }

    private fun vm() = SetupViewModel(app, repository, permissionChecker, connectionTester, dispatcher)

    // --- initial load ---

    @Test fun `initial load populates settings and permissions then flips ready`() = runTest(dispatcher) {
        val vm = vm()
        assertFalse(vm.state.value.ready)

        advanceUntilIdle()
        val s = vm.state.value
        assertEquals("192.168.1.10", s.host)
        assertEquals(1883, s.port)
        assertEquals("user", s.username)
        assertEquals("fire_tv", s.deviceId)
        assertEquals("fire2mqtt", s.topicPrefix)
        assertTrue(s.ready)
        assertTrue(s.perms.allGranted)
        assertTrue(s.writeSecureSettings)
        assertEquals(ConnState.Disconnected, s.connection)
        assertEquals(TextValue.TextResource(R.string.msg_not_tested), s.connectionMessage)
    }

    @Test fun `initial load with blank host shows no-broker message`() = runTest(dispatcher) {
        coEvery { repository.load() } returns SETTINGS.copy(host = "")
        val vm = vm()
        advanceUntilIdle()
        assertEquals(TextValue.TextResource(R.string.msg_no_broker), vm.state.value.connectionMessage)
    }

    @Test fun `held WRITE_SECURE_SETTINGS triggers self-enable on load`() = runTest(dispatcher) {
        vm()
        advanceUntilIdle()
        verify { permissionChecker.enableAll() }
    }

    @Test fun `enabled accessibility that never binds is reported as blocked`() = runTest(dispatcher) {
        every { permissionChecker.isAccessibilityBound() } returns false
        every { permissionChecker.hasUsageAccess() } returns true
        val vm = vm()
        advanceUntilIdle()
        val perms = vm.state.value.perms
        assertTrue(perms.accessibilityBlocked)
        assertTrue(perms.usageAccess)
        // Blocked doesn't gate Start: the setting is on and the fallbacks still work.
        assertTrue(perms.allGranted)
    }

    @Test fun `accessibility that binds within the wait is not blocked`() = runTest(dispatcher) {
        every { permissionChecker.isAccessibilityBound() } returnsMany listOf(false, false, true)
        val vm = vm()
        advanceUntilIdle()
        assertFalse(vm.state.value.perms.accessibilityBlocked)
    }

    // --- field setters ---

    @Test fun `updateHost persists and resets connection state`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()

        vm.updateHost("10.0.0.5")
        val s = vm.state.value
        assertEquals("10.0.0.5", s.host)
        assertEquals(ConnState.Disconnected, s.connection)
        assertEquals(TextValue.TextResource(R.string.msg_not_tested), s.connectionMessage)

        advanceUntilIdle()
        coVerify { repository.setHost("10.0.0.5") }
    }

    @Test fun `clearing host shows no-broker message`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.updateHost("")
        assertEquals(TextValue.TextResource(R.string.msg_no_broker), vm.state.value.connectionMessage)
    }

    @Test fun `updatePort persists the new value`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.updatePort(8883)
        assertEquals(8883, vm.state.value.port)
        advanceUntilIdle()
        coVerify { repository.setPort(8883) }
    }

    @Test fun `updatePort clamps out-of-range values`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.updatePort(99999)
        assertEquals(65535, vm.state.value.port)
        advanceUntilIdle()
        coVerify { repository.setPort(65535) }
    }

    @Test fun `updatePort clamps below the minimum`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.updatePort(0)
        assertEquals(1, vm.state.value.port)
        advanceUntilIdle()
        coVerify { repository.setPort(1) }
    }

    @Test fun `updateUseTls persists and resets connection state`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        vm.updateUseTls(true)
        assertTrue(vm.state.value.useTls)
        assertEquals(ConnState.Disconnected, vm.state.value.connection)
        advanceUntilIdle()
        coVerify { repository.setUseTls(true) }
    }

    @Test
    fun `detection changes are saved in one edit`() = runTest {
        val vm = vm()
        advanceUntilIdle()

        vm.updateConfirmWithFocus(true)
        vm.stepConfirmDelay(3)
        advanceUntilIdle()

        assertEquals(DetectionSettings(confirmWithFocus = true, confirmDelayMs = 800), vm.state.value.detection)
        coVerify(exactly = 1) { repository.setDetection(DetectionSettings(confirmWithFocus = true, confirmDelayMs = 500)) }
        coVerify(exactly = 1) { repository.setDetection(DetectionSettings(confirmWithFocus = true, confirmDelayMs = 800)) }
    }

    @Test
    fun `confirm delay is clamped to its bounds`() = runTest {
        val vm = vm()
        advanceUntilIdle()

        vm.stepConfirmDelay(-100)
        assertEquals(DetectionSettings.MIN_CONFIRM_DELAY_MS, vm.state.value.detection.confirmDelayMs)
        vm.stepConfirmDelay(100)
        assertEquals(DetectionSettings.MAX_CONFIRM_DELAY_MS, vm.state.value.detection.confirmDelayMs)
    }

    @Test fun `enabling TLS on the default plaintext port switches to 8883`() = runTest(dispatcher) {
        val vm = vm() // SETTINGS has port = 1883, useTls defaults false
        advanceUntilIdle()
        vm.updateUseTls(true)
        assertEquals(8883, vm.state.value.port)
        advanceUntilIdle()
        coVerify { repository.setPort(8883) }
    }

    @Test fun `disabling TLS on the default TLS port switches back to 1883`() = runTest(dispatcher) {
        coEvery { repository.load() } returns SETTINGS.copy(port = 8883, useTls = true)
        val vm = vm()
        advanceUntilIdle()
        vm.updateUseTls(false)
        assertEquals(1883, vm.state.value.port)
        advanceUntilIdle()
        coVerify { repository.setPort(1883) }
    }

    @Test fun `enabling TLS on a custom port leaves the port untouched`() = runTest(dispatcher) {
        coEvery { repository.load() } returns SETTINGS.copy(port = 1234)
        val vm = vm()
        advanceUntilIdle()
        vm.updateUseTls(true)
        assertEquals(1234, vm.state.value.port)
        advanceUntilIdle()
        coVerify(exactly = 0) { repository.setPort(any()) }
    }

    // --- applyProvisioning (HA ADB credential injection) ---

    @Test fun `applyProvisioning persists config and reflects it in state`() = runTest(dispatcher) {
        val provisioned = SETTINGS.copy(
            host = "10.0.0.9", port = 8883, useTls = true, deviceId = "den_tv",
        )
        coEvery { repository.load() } returnsMany listOf(SETTINGS, provisioned)
        val vm = vm()
        advanceUntilIdle()

        val config = ProvisioningConfig(
            host = "10.0.0.9", port = 8883, useTls = true, deviceId = "den_tv",
        )
        vm.applyProvisioning(config)
        advanceUntilIdle()

        coVerify { repository.applyProvisioning(config) }
        val s = vm.state.value
        assertEquals("10.0.0.9", s.host)
        assertEquals(8883, s.port)
        assertTrue(s.useTls)
        assertEquals("den_tv", s.deviceId)
    }

    @Test fun `applyProvisioning waits for the initial load so it can't be clobbered by blanks`() =
        runTest(dispatcher) {
            // Reproduces the provisioning race: MainActivity calls applyProvisioning right after the
            // ViewModel is built, while the init load is still in flight. Gate the first load so it
            // resolves LAST with blanks — without initialLoad.join() that erases the pushed host.
            val provisioned = SETTINGS.copy(host = "10.0.0.9", port = 8883, useTls = true)
            val loadGate = CompletableDeferred<Unit>()
            var loadCount = 0
            coEvery { repository.load() } coAnswers {
                if (++loadCount == 1) {
                    loadGate.await()
                    SETTINGS.copy(host = "") // fresh-install defaults: blank host
                } else {
                    provisioned
                }
            }

            val vm = vm()
            val config = ProvisioningConfig(host = "10.0.0.9", port = 8883, useTls = true)
            vm.applyProvisioning(config)
            advanceUntilIdle()

            // The init load is still gated; provisioning must be parked on initialLoad.join().
            coVerify(exactly = 0) { repository.applyProvisioning(any()) }

            loadGate.complete(Unit)
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.applyProvisioning(config) }
            val s = vm.state.value
            assertEquals("10.0.0.9", s.host)
            assertEquals(8883, s.port)
            assertTrue(s.useTls)
        }

    // --- testConnection ---

    @Test fun `testConnection success maps to Connected`() = runTest(dispatcher) {
        coEvery { connectionTester.test(any()) } returns TestResult.Connected("192.168.1.10", 1883)
        val vm = vm()
        advanceUntilIdle()

        vm.testConnection()
        assertEquals(ConnState.Testing, vm.state.value.connection)

        advanceUntilIdle()
        val s = vm.state.value
        assertEquals(ConnState.Connected, s.connection)
        assertEquals(
            TextValue.TextResource(R.string.msg_connected, listOf("192.168.1.10", 1883)),
            s.connectionMessage,
        )
    }

    @Test fun `testConnection timeout maps to Failed with timed-out message`() = runTest(dispatcher) {
        coEvery { connectionTester.test(any()) } returns TestResult.TimedOut("192.168.1.10", 1883)
        val vm = vm()
        advanceUntilIdle()
        vm.testConnection()
        advanceUntilIdle()
        assertEquals(ConnState.Failed, vm.state.value.connection)
        assertEquals(
            TextValue.TextResource(R.string.msg_timed_out, listOf("192.168.1.10", 1883)),
            vm.state.value.connectionMessage,
        )
    }

    @Test fun `testConnection bad host maps to Failed with bad-host message`() = runTest(dispatcher) {
        coEvery { connectionTester.test(any()) } returns TestResult.BadHost("192.168.1.10")
        val vm = vm()
        advanceUntilIdle()
        vm.testConnection()
        advanceUntilIdle()
        assertEquals(ConnState.Failed, vm.state.value.connection)
        assertEquals(
            TextValue.TextResource(R.string.msg_bad_host, listOf("192.168.1.10")),
            vm.state.value.connectionMessage,
        )
    }

    @Test fun `testConnection error maps to Failed with reason`() = runTest(dispatcher) {
        coEvery { connectionTester.test(any()) } returns TestResult.Failed(loginRefused = true)
        val vm = vm()
        advanceUntilIdle()
        vm.testConnection()
        advanceUntilIdle()
        assertEquals(ConnState.Failed, vm.state.value.connection)
        assertEquals(
            TextValue.TextResource(R.string.login_refused),
            vm.state.value.connectionMessage,
        )
    }

    @Test fun `testConnection with blank host fails fast without probing`() = runTest(dispatcher) {
        coEvery { repository.load() } returns SETTINGS.copy(host = "")
        val vm = vm()
        advanceUntilIdle()

        vm.testConnection()
        advanceUntilIdle()
        assertEquals(ConnState.Failed, vm.state.value.connection)
        assertEquals(TextValue.TextResource(R.string.msg_no_host), vm.state.value.connectionMessage)
        coVerify(exactly = 0) { connectionTester.test(any()) }
    }

    // --- service state ---

    @Test fun provisioningWhileRunningPreservesLiveStatus() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        BrokerSession.start().report(BrokerStatus.Publishing)
        advanceUntilIdle()
        coEvery { repository.load() } returns SETTINGS.copy(host = "10.0.0.9")
        vm.applyProvisioning(ProvisioningConfig(host = "10.0.0.9"))
        advanceUntilIdle()
        assertEquals("10.0.0.9", vm.state.value.host)
        assertEquals(ConnState.Running, vm.state.value.connection)
        assertEquals(TextValue.TextResource(R.string.msg_publishing), vm.state.value.connectionMessage)
    }

    @Test fun staleClientCallbacksAreIgnored() {
        val old = BrokerSession.start()
        val active = BrokerSession.start()
        active.report(BrokerStatus.Publishing)
        old.report(BrokerStatus.LoginRefused)
        assertEquals(BrokerStatus.Publishing, BrokerSession.status.value)
        BrokerSession.stop()
        active.report(BrokerStatus.Publishing)
        assertEquals(BrokerStatus.Stopped, BrokerSession.status.value)
    }

    @Test fun invalidSettingsStopConnecting() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        for (host in listOf("", "203.0.113.1")) {
            val session = BrokerSession.start()
            advanceUntilIdle()
            assertEquals(null, session.targetHost(host, false))
            advanceUntilIdle()
            assertFalse(vm.state.value.isServiceRunning)
            assertEquals(ConnState.Disconnected, vm.state.value.connection)
            assertEquals(TextValue.TextResource(R.string.msg_service_stopped), vm.state.value.connectionMessage)
        }
    }

    @Test fun lateTestCannotReplaceNewSettings() = runTest(dispatcher) {
        val pending = CompletableDeferred<TestResult>()
        coEvery { connectionTester.test(any()) } coAnswers { pending.await() }
        val vm = vm()
        advanceUntilIdle()
        vm.testConnection()
        advanceUntilIdle()
        BrokerSession.start().report(BrokerStatus.LoginRefused)
        vm.applyProvisioning(ProvisioningConfig(host = SETTINGS.host))
        advanceUntilIdle()
        pending.complete(TestResult.Connected(SETTINGS.host, SETTINGS.port))
        advanceUntilIdle()
        assertTrue(vm.state.value.isServiceRunning)
        assertEquals(ConnState.LoginRefused, vm.state.value.connection)
        assertEquals(null, vm.state.value.probeMessage)

        vm.applyProvisioning(ProvisioningConfig(host = SETTINGS.host, password = "corrected"))
        advanceUntilIdle()
        val replacement = BrokerSession.start()
        advanceUntilIdle()
        assertEquals(ConnState.Connecting, vm.state.value.connection)
        replacement.report(BrokerStatus.Publishing)
        advanceUntilIdle()
        assertEquals(ConnState.Running, vm.state.value.connection)
    }

    @Test fun stopDuringInitialLoadSurvivesSettingsRead() = runTest(dispatcher) {
        val pending = CompletableDeferred<MqttSettings>()
        coEvery { repository.load() } coAnswers { pending.await() }
        BrokerSession.start()
        val vm = vm()
        advanceUntilIdle()
        BrokerSession.stop()
        advanceUntilIdle()
        pending.complete(SETTINGS)
        advanceUntilIdle()
        assertEquals(TextValue.TextResource(R.string.msg_service_stopped), vm.state.value.connectionMessage)
        assertTrue(vm.state.value.canStart)
    }

    @Test fun badgeAndPanelShareLabelAndServiceButtonStaysEnabled() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        val session = BrokerSession.start()
        for ((status, label) in listOf(
            BrokerStatus.Connecting to R.string.connecting,
            BrokerStatus.LoginRefused to R.string.login_refused,
            BrokerStatus.Publishing to R.string.status_connected,
            BrokerStatus.Reconnecting to R.string.reconnecting,
            BrokerStatus.Unreachable to R.string.broker_unreachable,
            BrokerStatus.Publishing to R.string.status_connected,
        )) {
            session.report(status)
            advanceUntilIdle()
            assertTrue(vm.state.value.serviceButtonEnabled)
            assertEquals(label, vm.state.value.connection.label)
        }
    }

    @Test fun restartWithoutPermissionsKeepsServiceButtonEnabled() = runTest(dispatcher) {
        every { permissionChecker.hasNotification() } returns false
        coEvery { connectionTester.test(any()) } returns TestResult.Connected(SETTINGS.host, SETTINGS.port)
        val vm = vm()
        advanceUntilIdle()
        vm.testConnection()
        advanceUntilIdle()
        assertEquals(ConnState.Connected, vm.state.value.connection)
        assertFalse(vm.state.value.canStart)

        BrokerSession.start().report(BrokerStatus.Publishing)
        advanceUntilIdle()
        assertTrue(vm.state.value.serviceButtonEnabled)
        BrokerSession.stop()
        advanceUntilIdle()
        assertFalse(vm.state.value.perms.allGranted)
        assertTrue(vm.state.value.canStart)
        assertTrue(vm.state.value.serviceButtonEnabled)
    }

    @Test fun serviceStartShowsConnectingUntilAccepted() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        BrokerSession.start()
        advanceUntilIdle()
        assertTrue(vm.state.value.isServiceRunning)
        assertEquals(ConnState.Connecting, vm.state.value.connection)
    }

    @Test fun manualTestCannotOverwriteLiveStatus() = runTest(dispatcher) {
        val session = BrokerSession.start()
        session.report(BrokerStatus.Publishing)
        coEvery { connectionTester.test(any()) } returns TestResult.TimedOut(SETTINGS.host, SETTINGS.port)
        val vm = vm()
        advanceUntilIdle()
        vm.testConnection()
        assertTrue(vm.state.value.testing)
        assertEquals(ConnState.Running, vm.state.value.connection)
        advanceUntilIdle()
        assertEquals(ConnState.Running, vm.state.value.connection)
        assertEquals(TextValue.TextResource(R.string.msg_timed_out, listOf(SETTINGS.host, SETTINGS.port)),
            vm.state.value.probeMessage)
        session.report(BrokerStatus.Reconnecting)
        advanceUntilIdle()
        assertEquals(null, vm.state.value.probeMessage)
    }

    @Test fun `service running flow drives connection state both ways`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()

        BrokerSession.start().report(BrokerStatus.Publishing)
        advanceUntilIdle()
        var s = vm.state.value
        assertTrue(s.isServiceRunning)
        assertEquals(ConnState.Running, s.connection)
        assertEquals(TextValue.TextResource(R.string.msg_publishing), s.connectionMessage)

        BrokerSession.stop()
        advanceUntilIdle()
        s = vm.state.value
        assertFalse(s.isServiceRunning)
        assertTrue(s.canStart)
        assertEquals(ConnState.Disconnected, s.connection)
        assertEquals(TextValue.TextResource(R.string.msg_service_stopped), s.connectionMessage)
    }

    @Test fun `service already running at startup survives the initial load`() = runTest(dispatcher) {
        BrokerSession.start().report(BrokerStatus.Publishing)
        val vm = vm()
        advanceUntilIdle()
        assertTrue(vm.state.value.isServiceRunning)
        assertEquals(ConnState.Running, vm.state.value.connection)
        assertTrue(vm.state.value.ready)
    }

    @Test fun `startService is a no-op while canStart is false`() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()

        assertFalse(vm.state.value.canStart) // never tested -> Disconnected
        vm.startService()
        verify { app wasNot Called }
    }

    // --- contract ---

    @Test fun `canStart requires a reachable broker and both permissions`() {
        val ok = SetupUiState(connection = ConnState.Connected, perms = Perms(true, true))
        assertTrue(ok.canStart)
        assertTrue(ok.copy(connection = ConnState.Running).canStart)
        assertFalse(ok.copy(connection = ConnState.Disconnected).canStart)
        assertFalse(ok.copy(connection = ConnState.Failed).canStart)
        assertFalse(ok.copy(perms = Perms(accessibility = true, notification = false)).canStart)
        assertFalse(ok.copy(perms = Perms(accessibility = false, notification = true)).canStart)
    }
}
