package dev.harrypulvirenti.fire2mqtt.system

import android.content.Context
import android.content.pm.PackageManager
import dev.harrypulvirenti.fire2mqtt.data.DetectionSettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
        var dreamFocused: Boolean = false,
        var focusChecks: Int = 0,
        /** While set, focus lookups wait for it, ignoring cancellation like a blocking system call. */
        var focusGate: CompletableDeferred<Unit>? = null,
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
            focusedAppPackage = {
                // Reads focus when it starts, then may be slow to return, like the real lookup.
                rig.focusChecks++
                val seen = rig.focused
                rig.focusGate?.let { withContext(NonCancellable) { it.await() } }
                seen
            },
            dreamPackage = { dreamPkg },
            packageHasFocus = { rig.dreamFocused },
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
        repeat(3) { advanceTimeBy(300); rig.windows.emit(Unit) }  // every 300 ms...
        advanceTimeBy(100); runCurrent()

        // ...yet by 1000 ms (two delays) YouTube is reported, while the stream goes on.
        assertEquals(listOf(youtube), rig.out)
        repeat(10) { advanceTimeBy(300); rig.windows.emit(Unit) }
        runCurrent()
        assertEquals(listOf(youtube), rig.out)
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

    // ── Third review ────────────────────────────────────────────────────────

    @Test
    fun `window changes before an app event don't shorten its delay`() = runTest {
        val rig = start(confirmOn)
        rig.focused = launcher
        repeat(3) { rig.windows.emit(Unit); advanceTimeBy(300) }  // 0, 300, 600 ms

        rig.events.emit(youtube)  // at 900 ms; YouTube takes focus 300 ms later
        advanceTimeBy(300); rig.focused = youtube
        advanceTimeBy(1_000); runCurrent()

        assertEquals(true, youtube in rig.out)
        assertEquals(youtube, rig.out.last())
    }

    @Test
    fun `an event cut short by the wait cap still gets its own check`() = runTest {
        val rig = start(confirmOn)
        // Each app takes focus 300 ms after its event; events come every 400 ms.
        rig.focused = launcher
        rig.events.emit(app); advanceTimeBy(300); rig.focused = app
        advanceTimeBy(100); rig.events.emit(settingsApp); advanceTimeBy(300); rig.focused = settingsApp
        advanceTimeBy(100); rig.events.emit(youtube)  // at 800 ms; the cap runs a check at 1000 ms
        advanceTimeBy(300); rig.focused = youtube
        advanceTimeBy(1_000); runCurrent()

        assertEquals(youtube, rig.out.last())
    }

    @Test
    fun `a screensaver seen directly stays reported until it ends`() = runTest {
        val rig = start(confirmOn, dreamPkg = dream)  // screen state never says dreaming
        rig.focused = launcher  // the window under the screensaver
        rig.dreamFocused = true

        rig.windows.emit(Unit); advanceTimeBy(1_000); runCurrent()
        rig.windows.emit(Unit); advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf(dream), rig.out)

        rig.dreamFocused = false  // woken up
        rig.windows.emit(Unit); advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf(dream, launcher), rig.out)
    }

    @Test
    fun `a window change just before a pending check gets a check of its own`() = runTest {
        val rig = start(confirmOn)
        rig.focused = settingsApp
        rig.events.emit(settingsApp)
        advanceTimeBy(1_000); runCurrent()

        rig.windows.emit(Unit)  // at 1000 ms: a check is scheduled for 1500 ms
        advanceTimeBy(450)
        rig.windows.emit(Unit)  // at 1450 ms the Settings panel closes; focus moves at 1600 ms
        advanceTimeBy(150); rig.focused = launcher
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(settingsApp, launcher), rig.out)
    }

    @Test
    fun `a steady stream of window changes still gets checked every delay`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.events.emit(youtube)
        advanceTimeBy(1_000); runCurrent()

        rig.focused = launcher
        repeat(10) { rig.windows.emit(Unit); advanceTimeBy(200) }  // 2 s of changes

        assertEquals(listOf(youtube, launcher), rig.out)  // seen during the stream, not after
    }

    // ── Second maintainer review ────────────────────────────────────────────

    private val screenOff = ScreenState(on = false, dreaming = false)

    @Test
    fun `turning the option off during a slow focus lookup publishes nothing`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.focusGate = CompletableDeferred()
        rig.events.emit(youtube)
        advanceTimeBy(600); runCurrent()  // the check is waiting on the lookup
        assertEquals(1, rig.focusChecks)

        rig.settings.value = DetectionSettings()
        rig.focusGate!!.complete(Unit)
        advanceTimeBy(2_000); runCurrent()

        assertEquals(emptyList<String>(), rig.out)
    }

    @Test
    fun `the screen going off during a slow focus lookup publishes nothing`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.focusGate = CompletableDeferred()
        rig.events.emit(youtube)
        advanceTimeBy(600); runCurrent()
        assertEquals(1, rig.focusChecks)

        rig.screen.value = screenOff
        runCurrent()
        rig.focusGate!!.complete(Unit)
        advanceTimeBy(2_000); runCurrent()

        assertEquals(emptyList<String>(), rig.out)
    }

    @Test
    fun `a newer event during a slow focus lookup stops it from publishing`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.events.emit(youtube)
        advanceTimeBy(1_000); runCurrent()

        rig.focused = settingsApp
        rig.focusGate = CompletableDeferred()
        rig.events.emit(settingsApp)
        advanceTimeBy(600); runCurrent()  // the lookup has seen Settings and is slow to return

        rig.focused = youtube  // back to YouTube before the lookup returns
        rig.events.emit(youtube)
        runCurrent()
        rig.focusGate!!.complete(Unit)
        rig.focusGate = null
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(youtube), rig.out)  // the superseded result was never published
    }

    @Test
    fun `a launcher echo with unreadable focus is filtered as before`() = runTest {
        val rig = start(confirmOn)
        rig.focused = null  // focus can't be read when the check runs

        rig.events.emit(youtube)
        advanceTimeBy(300); rig.events.emit(launcher)  // the echo
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(youtube), rig.out)
    }

    @Test
    fun `nothing is scheduled while the screen is off`() = runTest {
        val rig = start(confirmOn)
        rig.focused = settingsApp  // would change the answer if it were read
        rig.screen.value = screenOff
        runCurrent()

        rig.events.emit(youtube)
        rig.windows.emit(Unit)
        advanceTimeBy(2_000); runCurrent()

        assertEquals(listOf(youtube), rig.out)  // original handling
        assertEquals(0, rig.focusChecks)
    }

    // ── Third maintainer review ─────────────────────────────────────────────

    @Test
    fun `a window change during a lookup slower than the delay gets a follow-up check`() = runTest {
        val rig = start(confirmOn)
        rig.focused = youtube
        rig.events.emit(youtube)
        advanceTimeBy(1_000); runCurrent()

        rig.focusGate = CompletableDeferred()
        rig.windows.emit(Unit)  // at 1000 ms: a check at 1500 ms, whose lookup sees YouTube
        advanceTimeBy(600); runCurrent()
        rig.focused = launcher
        rig.windows.emit(Unit)  // at 1600 ms, during the lookup
        advanceTimeBy(1_000); runCurrent()  // the lookup returns at 2600 ms: over a delay later
        rig.focusGate!!.complete(Unit)
        rig.focusGate = null
        runCurrent()
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(youtube, launcher), rig.out)
    }

    @Test
    fun `an event held by a check can't overwrite a newer fallback event`() = runTest {
        val rig = start(confirmOn)
        rig.focused = null
        rig.events.emit(youtube)  // held by a check due at 500 ms

        advanceTimeBy(200)
        rig.focusReadable = false  // the accessibility service disconnected
        rig.events.emit(settingsApp)  // from UsageStats, the original path
        advanceTimeBy(1_000); runCurrent()

        assertEquals(listOf(youtube, settingsApp), rig.out)
    }

    @Test
    fun `settled events are handled during a steady stream when focus is unreadable`() = runTest {
        val rig = start(confirmOn)
        rig.focused = null
        // A new event every 300 ms: the newest is always younger than the delay.
        val apps = listOf(youtube, app, settingsApp)
        repeat(9) { rig.events.emit(apps[it % 3]); advanceTimeBy(300) }
        runCurrent()

        // By now (2.7 s in) the events older than a delay have been handled.
        assertEquals(true, rig.out.size >= 5, "handled so far: ${rig.out}")
        assertEquals(apps, rig.out.take(3))
    }

    @Test
    fun `a check holds a bounded number of events`() = runTest {
        val rig = start(confirmOn)
        rig.focused = null
        // A burst at one instant, larger than the bound: the oldest get the original handling.
        repeat(MAX_PENDING_EVENTS + 2) { rig.events.emit(if (it % 2 == 0) youtube else app) }
        runCurrent()

        assertEquals(listOf(youtube, app), rig.out)
    }
}
