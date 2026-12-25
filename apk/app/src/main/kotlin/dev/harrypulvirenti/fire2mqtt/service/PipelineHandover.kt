package dev.harrypulvirenti.fire2mqtt.service

import dev.harrypulvirenti.fire2mqtt.mqtt.Fire2MqttClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

/** Service lifecycle calls are on main. Only the pipeline holding the mutex can own a client. */
internal class PipelineHandover(private val scope: CoroutineScope) {
    private val owner = Mutex()
    private val client = AtomicReference<Fire2MqttClient?>()
    private var pipelineJob: Job? = null

    fun start(block: suspend () -> Unit) {
        pipelineJob?.cancel()
        pipelineJob = scope.launch {
            // Cancelling a waiting restart cannot release the previous pipeline's lock.
            owner.withLock {
                ensureActive()
                try {
                    block()
                } finally {
                    disconnect()
                }
            }
        }
    }

    suspend fun createClient(factory: () -> Fire2MqttClient): Fire2MqttClient {
        val context = currentCoroutineContext()
        context.ensureActive()
        val created = factory()
        client.set(created)
        context.ensureActive() // If destroyed during creation, finally owns cleanup.
        return created
    }

    fun destroy() {
        pipelineJob?.cancel()
        disconnect() // Also close a client currently blocked in connect().
    }

    private fun disconnect() = client.getAndSet(null)?.disconnect()
}
