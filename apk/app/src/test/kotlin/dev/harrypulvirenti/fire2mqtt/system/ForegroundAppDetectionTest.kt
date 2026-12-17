package dev.harrypulvirenti.fire2mqtt.system

import android.content.Context
import android.content.pm.PackageManager
import dev.harrypulvirenti.fire2mqtt.data.DetectionSettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** The opt-in detection aids: focus confirmation and the periodic re-check. */
@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundAppDetectionTest {

    private lateinit var context: Context

    private val app = "com.nvidia.geforcenow"
    private val youtube = "com.google.android.youtube.tv"
    private val launcher = "com.google.android.apps.tv.launcherx"
    private val settingsApp = "com.android.tv.settings"
    private val systemUi = "com.android.systemui"
    private val dream = "com.google.android.apps.tv.dreamx"

    @BeforeEach
    fun setUp() {
        val pm = mockk<PackageManager>()
        // Labels aren't under test: fall back to the package name.
        every { pm.getApplicationInfo(any<String>(), 0) } throws PackageManager.NameNotFoundException()
        context = mockk()
        every { context.packageManager } returns pm
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private class Rig(
        val events: MutableSharedFlow<String> = MutableSharedFlow(extraBufferCapacity = 16),
        val windows: MutableSharedFlow<Unit> = MutableSharedFlow(extraBufferCapacity = 16),
        val screen: MutableStateFlow<ScreenState> = MutableStateFlow(ScreenState(on = true, dreaming = false)),
        var focused: String? = null,
        var focusChecks: Int = 0,
        val out: MutableList<String> = mutableListOf(),
        val log: MutableList<String> = mutableListOf(),
    )

    private fun TestScope.start(settings: DetectionSettings, dreamPkg: String? = null): Rig {
        val rig = Rig()
        val watcher = ForegroundAppWatcher(
            context,
            source = rig.events,
            nowMs = { testScheduler.currentTime },
            detection = flowOf(settings),
            windowChanges = rig.windows,
            screen = rig.screen,
            focusedAppPackage = { rig.focusChecks++; rig.focused },
            dreamPackage = { dreamPkg },
            recordCorrection = { rig.log += it },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            watcher.foregroundAppFlow().collect { rig.out += it.packageName }
        }
        runCurrent()
        return rig
    }

    private val confirmOn = DetectionSettings(confirmWithFocus = true)
    private val periodicOn = DetectionSettings(periodicCheck = true)

    // ── Both off: the original behaviour ─────────────────────────────────────

    @Test
    fun `with both aids off, focus is never consulted and events are reported as before`() = runTest {
        val rig = start(DetectionSettings())
        rig.focused = settingsApp  // would change the answer if it were read

        rig.events.emit(youtube)
        advanceTimeBy(300); rig.events.emit(launcher)  // echo inside 1 s: dropped as before
        advanceTimeBy(2_000); rig.events.emit(launcher)  // late: reported as before
        rig.windows.emit(Unit)
        advanceTimeBy(120_000); runCurrent()

        assertEquals(listOf(youtube, launcher), rig.out)
        assertEquals(0, rig.focusChecks)
    }

    // ── Focus confirmation ──────────────────────────────────────────────────

    @Test
    fun `late launcher echo is dropped when the app still has focus`() = runTest {
        val rig = start(confirmOn)
        rig.focused = app

        rig.events.emit(app)
        advanceTimeBy(1_400); rig.events.emit(launcher)
        advanceTimeBy(5_000); runCurrent()

        assertEquals(listOf(app), rig.out)
        assertEquals(
            listOf("confirm: event=$launcher focus=$app -> kept $app"),
            rig.log.filterNot { it.startsWith("settings:") },
        )
    }

    @Test
    fun `a real home press is reported after the confirm delay`() = runTest {
        val rig = start(confirmOn)
        rig.focused = app
        rig.events.emit(app)
        advanceTimeBy(1_000); runCurrent()

        rig.focused = launcher
        rig.events.emit(launcher)
        advanceTimeBy(499); runCurrent()
        assertEquals(listOf(app), rig.out)
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(app, launcher), rig.out)
    }

    @Test
    fun `the configured confirm delay is used`() = runTest {
        val rig = start(confirmOn.copy(confirmDelayMs = 1_500))
        rig.focused = youtube
        rig.events.emit(youtube)

        advanceTimeBy(1_499); runCurrent()
        assertEquals(emptyList<String>(), rig.out)
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(youtube), rig.out)
    }

    @Test
    fun `a burst of events leads to a single check`() = runTest {
        val rig = start(confirmOn)
        rig.focused = app
        repeat(5) { rig.events.emit(launcher); advanceTimeBy(100) }
        rig.events.emit(app)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(app), rig.out)
        assertEquals(1, rig.focusChecks)
    }

    @Test
    fun `a panel closing with no app event is picked up from the window change`() = runTest {
        val rig = start(confirmOn)
        rig.focused = settingsApp
        rig.events.emit(settingsApp)
        advanceTimeBy(1_000); runCurrent()

        rig.focused = launcher  // Settings panel closed: no app event, only a window change
        rig.windows.emit(Unit)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(settingsApp, launcher), rig.out)
        assertEquals(
            listOf("confirm: event=$settingsApp focus=$launcher -> reported $launcher (was $settingsApp)"),
            rig.log.filterNot { it.startsWith("settings:") },
        )
    }

    @Test
    fun `a System UI overlay event is ignored while the app keeps focus`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.events.emit(youtube)
        advanceTimeBy(60_000)
        rig.events.emit(systemUi)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(youtube), rig.out)
    }

    @Test
    fun `unknown focus falls back to the event package`() = runTest {
        val rig = start(confirmOn)
        rig.focused = null
        rig.events.emit(youtube)
        advanceTimeBy(5_000); rig.events.emit(launcher)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(youtube, launcher), rig.out)
    }

    @Test
    fun `our own setup screen having focus keeps the last report`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.events.emit(youtube)
        advanceTimeBy(1_000); runCurrent()

        rig.focused = OWN_PACKAGE
        rig.windows.emit(Unit)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(youtube), rig.out)
    }

    @Test
    fun `while the screensaver runs it is reported, not a stale app event`() = runTest {
        val rig = start(confirmOn, dreamPkg = dream)
        rig.focused = launcher
        rig.events.emit(launcher)
        advanceTimeBy(1_000); runCurrent()

        rig.focused = settingsApp  // whatever focus says, the screensaver is on screen
        rig.screen.value = ScreenState(on = true, dreaming = true)
        rig.events.emit(dream)
        advanceTimeBy(500); rig.events.emit(settingsApp)  // stale echo after the dream started
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(launcher, dream), rig.out)
    }

    @Test
    fun `waking from the screensaver re-checks focus without an app event`() = runTest {
        val rig = start(confirmOn, dreamPkg = dream)
        rig.screen.value = ScreenState(on = true, dreaming = true)
        rig.events.emit(dream)
        advanceTimeBy(1_000); runCurrent()

        rig.focused = launcher
        rig.screen.value = ScreenState(on = true, dreaming = false)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(dream, launcher), rig.out)
    }

    // ── Periodic re-check ───────────────────────────────────────────────────

    @Test
    fun `periodic check corrects a stuck report at the interval`() = runTest {
        val rig = start(periodicOn)
        rig.events.emit(youtube)
        advanceTimeBy(1_000); rig.events.emit(systemUi)  // stuck on System UI
        rig.focused = youtube

        advanceTimeBy(28_000); runCurrent()
        assertEquals(listOf(youtube, systemUi), rig.out)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf(youtube, systemUi, youtube), rig.out)
        assertEquals(
            listOf("periodic: reported=$systemUi focus=$youtube -> reported $youtube"),
            rig.log.filterNot { it.startsWith("settings:") },
        )
    }

    @Test
    fun `the active settings are recorded at start`() = runTest {
        val rig = start(DetectionSettings(confirmWithFocus = true, periodicCheck = true, periodicIntervalS = 45))

        assertEquals(listOf("settings: confirm=on (500 ms), periodic=on (45 s)"), rig.log)
    }

    @Test
    fun `the configured interval is used`() = runTest {
        val rig = start(periodicOn.copy(periodicIntervalS = 10))
        rig.events.emit(settingsApp)
        rig.focused = launcher

        advanceTimeBy(9_999); runCurrent()
        assertEquals(listOf(settingsApp), rig.out)
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(settingsApp, launcher), rig.out)
    }

    @Test
    fun `periodic check pauses while the screen is off or dreaming`() = runTest {
        val rig = start(periodicOn)
        rig.events.emit(youtube)
        rig.focused = launcher

        rig.screen.value = ScreenState(on = false, dreaming = false)
        advanceTimeBy(120_000); runCurrent()
        rig.screen.value = ScreenState(on = true, dreaming = true)
        advanceTimeBy(120_000); runCurrent()

        assertEquals(listOf(youtube), rig.out)
        assertEquals(0, rig.focusChecks)
    }

    @Test
    fun `periodic check does nothing when the report is right`() = runTest {
        val rig = start(periodicOn)
        rig.events.emit(youtube)
        rig.focused = youtube

        advanceTimeBy(95_000); runCurrent()

        assertEquals(listOf(youtube), rig.out)
        assertEquals(3, rig.focusChecks)
    }
}
