package dev.harrypulvirenti.fire2mqtt.system

import android.content.Context
import android.content.pm.PackageManager
import dev.harrypulvirenti.fire2mqtt.data.DetectionSettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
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

/** The opt-in detection aid: confirming the current app against the focused window. */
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
        val settings: MutableStateFlow<DetectionSettings> = MutableStateFlow(DetectionSettings()),
        var focusReadable: Boolean = true,
        var focused: String? = null,
        var focusChecks: Int = 0,
        val out: MutableList<String> = mutableListOf(),
        val log: MutableList<String> = mutableListOf(),
    )

    private fun TestScope.start(
        settings: DetectionSettings,
        dreamPkg: String? = null,
        detection: Flow<DetectionSettings>? = null,
        screen: Flow<ScreenState>? = null,
    ): Rig {
        val rig = Rig()
        rig.settings.value = settings
        val watcher = ForegroundAppWatcher(
            context,
            source = rig.events,
            nowMs = { testScheduler.currentTime },
            detection = detection ?: rig.settings,
            windowChanges = rig.windows,
            screen = screen ?: rig.screen,
            focusReadable = { rig.focusReadable },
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

    // ── Both off: the original behaviour ─────────────────────────────────────

    @Test
    fun `with the aid off, focus is never consulted and events are reported as before`() = runTest {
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

    @Test
    fun `with the aid off, nothing is logged and the screen is not watched`() = runTest {
        val rig = start(DetectionSettings())
        rig.events.emit(youtube)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(emptyList<String>(), rig.log)
        assertEquals(0, rig.screen.subscriptionCount.value)
    }

    @Test
    fun `turning the aid on and off starts and stops watching the screen`() = runTest {
        val rig = start(DetectionSettings())
        rig.settings.value = confirmOn; runCurrent()
        assertEquals(1, rig.screen.subscriptionCount.value)
        rig.settings.value = DetectionSettings(); runCurrent()
        assertEquals(0, rig.screen.subscriptionCount.value)
    }

    @Test
    fun `with the accessibility service unbound the original path is used`() = runTest {
        val rig = start(confirmOn)
        rig.focusReadable = false  // Fire OS 6.7: usage stats feed the events, focus can't be read

        rig.events.emit(youtube)
        advanceTimeBy(300); rig.events.emit(launcher)  // echo inside 1 s: dropped as before
        advanceTimeBy(2_000); rig.events.emit(launcher)  // late: reported as before
        rig.windows.emit(Unit)
        advanceTimeBy(5_000); runCurrent()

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
            listOf("confirm: window change focus=$launcher -> reported $launcher (was $settingsApp)"),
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
    fun `unknown focus gives a package event the original handling`() = runTest {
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

    @Test
    fun `unknown focus on a window change keeps the last confirmed app`() = runTest {
        val rig = start(confirmOn)
        rig.focused = app
        rig.events.emit(app)
        advanceTimeBy(1_400); rig.events.emit(launcher)  // late echo, overruled by focus
        advanceTimeBy(1_000); runCurrent()

        rig.focused = null  // focus briefly unreadable: the stale launcher event must not return
        rig.windows.emit(Unit)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(app), rig.out)
    }

    @Test
    fun `a newer event cancels the pending check`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.events.emit(launcher)
        advanceTimeBy(499); rig.events.emit(youtube)
        advanceTimeBy(499); runCurrent()
        assertEquals(0, rig.focusChecks)
        advanceTimeBy(1); runCurrent()

        assertEquals(listOf(youtube), rig.out)
        assertEquals(1, rig.focusChecks)
    }

    @Test
    fun `turning the aid off cancels a pending check`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.events.emit(youtube)
        advanceTimeBy(200)
        rig.settings.value = DetectionSettings()
        advanceTimeBy(1_000); runCurrent()

        assertEquals(emptyList<String>(), rig.out)
        assertEquals(0, rig.focusChecks)
    }

    @Test
    fun `the screen turning off cancels a pending check`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.events.emit(youtube)
        advanceTimeBy(200)
        rig.screen.value = ScreenState(on = false, dreaming = false)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(emptyList<String>(), rig.out)
        assertEquals(0, rig.focusChecks)
    }

    @Test
    fun `the active settings are recorded when the aid is on`() = runTest {
        val rig = start(confirmOn.copy(confirmDelayMs = 700))

        assertEquals(listOf("settings: confirm=on (700 ms)"), rig.log)
    }

    // ── Robustness (second review) ──────────────────────────────────────────

    @Test
    fun `unreadable settings fall back to the original path`() = runTest {
        val rig = start(confirmOn, detection = flow { throw java.io.IOException("datastore") })
        rig.focused = settingsApp  // would change the answer if it were read

        rig.events.emit(youtube)
        advanceTimeBy(300); rig.events.emit(launcher)  // echo inside 1 s: dropped as before
        advanceTimeBy(5_000); runCurrent()

        assertEquals(listOf(youtube), rig.out)
        assertEquals(0, rig.focusChecks)
    }

    @Test
    fun `a failing screen flow doesn't stop detection`() = runTest {
        val failingScreen = flow<ScreenState> {
            emit(ScreenState(on = true, dreaming = false))
            throw IllegalStateException("receiver")
        }
        val rig = start(confirmOn, screen = failingScreen)
        rig.focused = youtube

        rig.events.emit(youtube)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(youtube), rig.out)
    }

    @Test
    fun `a steady stream of window changes can't postpone the check past two delays`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.events.emit(youtube)
        repeat(20) { advanceTimeBy(300); rig.windows.emit(Unit) }  // every 300 ms, for 6 s

        // First scheduled at 0: the check must run by 1000 ms, not wait for the stream to stop.
        assertEquals(listOf(youtube), rig.out)
        assertEquals(true, rig.focusChecks in 1..12)
    }

    @Test
    fun `changing the delay keeps a running screensaver known`() = runTest {
        // Like ScreenWatcher: every new collection starts as "not dreaming" (no API says
        // otherwise), then follows the broadcasts.
        val broadcasts = MutableSharedFlow<ScreenState>(extraBufferCapacity = 4)
        val screenWatcherLike = flow {
            emit(ScreenState(on = true, dreaming = false))
            broadcasts.collect { emit(it) }
        }
        val rig = start(confirmOn, dreamPkg = dream, screen = screenWatcherLike)
        broadcasts.emit(ScreenState(on = true, dreaming = true))
        advanceTimeBy(1_000); runCurrent()

        rig.settings.value = confirmOn.copy(confirmDelayMs = 600)
        rig.focused = launcher  // the window under the screensaver
        rig.windows.emit(Unit)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(dream), rig.out)
    }

    @Test
    fun `the screensaver's own event is trusted when the dream wasn't seen starting`() = runTest {
        val rig = start(confirmOn, dreamPkg = dream)  // screen state says not dreaming
        rig.focused = launcher  // the window under the screensaver

        rig.events.emit(dream)
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(dream), rig.out)
    }
}
