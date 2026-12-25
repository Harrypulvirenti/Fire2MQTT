package dev.harrypulvirenti.fire2mqtt.service

import dev.harrypulvirenti.fire2mqtt.mqtt.Fire2MqttClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PipelineHandoverTest {
    @Test fun rapidRestartsWaitForBlockedFirstClient() = runTest {
        val pipeline = PipelineHandover(backgroundScope)
        val first = mockk<Fire2MqttClient>(relaxed = true)
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        every { first.disconnect() } answers { events += "A disconnected" }
        pipeline.start {
            pipeline.createClient { first }
            events += "A connecting"
            // A blocking connect does not return on cancellation.
            withContext(NonCancellable) { release.await() }
            events += "A returned"
        }
        runCurrent()
        pipeline.start { events += "B started" }
        runCurrent()
        pipeline.start { events += "C started" }
        runCurrent()
        release.complete(Unit)
        runCurrent()
        pipeline.destroy()
        assertEquals(listOf("A connecting", "A returned", "A disconnected", "C started"), events)
        verify(exactly = 1) { first.disconnect() }
    }

    @Test fun destroyDuringResolutionPreventsClientCreation() = runTest {
        val pipeline = PipelineHandover(backgroundScope)
        val release = CompletableDeferred<Unit>()
        var created = 0
        pipeline.start {
            // Model a hostname lookup that finishes after onDestroy.
            withContext(NonCancellable) { release.await() }
            pipeline.createClient {
                created++
                mockk(relaxed = true)
            }
        }
        runCurrent()
        pipeline.destroy()
        release.complete(Unit)
        runCurrent()
        assertEquals(0, created)
    }
}
