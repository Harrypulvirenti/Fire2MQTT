package dev.harrypulvirenti.fire2mqtt.mqtt

import co.touchlab.kermit.Logger
import com.hivemq.client.mqtt.MqttGlobalPublishFilter
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient
import com.hivemq.client.mqtt.mqtt5.Mqtt5Client
import com.hivemq.client.mqtt.mqtt5.message.disconnect.Mqtt5DisconnectReasonCode
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5WillPublish
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import org.koin.core.annotation.Factory
import org.koin.core.annotation.InjectedParam
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private val logger = Logger.withTag("Fire2MQTT/MqttClient")

data class MqttConfig(
    val host: String,
    val port: Int = 1883,
    val username: String? = null,
    val password: String? = null,
    val useTls: Boolean = false,
    val willTopic: String,
    val willPayload: String = "offline",
    val prefix: String,
    val deviceId: String,
) {
    /**
     * Stable per device, so a reconnect after a fast reboot *takes over* the old session: the
     * broker drops the half-open connection at once and fires its LWT before our new "online".
     * A random ID per connect left the old session alive until its keepalive expired, which
     * could land the stale LWT "offline" after the new "online" and leave HA showing the device
     * unavailable while it was publishing normally.
     */
    val clientId: String get() = "fire2mqtt_$deviceId"
}

@Factory
class Fire2MqttClient(@InjectedParam private val config: MqttConfig) {

    @Volatile private var client: Mqtt5AsyncClient? = null
    internal var onStatus: (BrokerStatus) -> Unit = {}
    private var onConnected: (() -> Unit)? = null
    /** Set by [disconnect]: from then on this client must not (re)connect. */
    @Volatile private var closed = false
    // Bounded so a broker-side retained-storm or runaway publisher can't grow
    // the channel without limit. CommandRouter consumes O(1) per message and the
    // realistic command rate is well under 1/s, so 64 slots is generous; overflow
    // trips the trySend.isFailure log path in registerIncomingPublishCallback.
    private val incomingMessageChannel = Channel<Pair<String, String>>(capacity = 64)
    private val retainedCache = ConcurrentHashMap<String, ByteArray>()
    // Serializes retained publish + replay so a concurrent republishRetained()
    // can't overwrite a fresh watcher payload with an older cached one on the
    // broker. The lock is held only across an in-memory cache write and a
    // HiveMQ send() enqueue, both sub-ms.
    private val retainedLock = ReentrantLock()

    // A failed attempt can still deliver callbacks after the next client has been built.
    @Synchronized private fun report(source: Mqtt5AsyncClient?, status: BrokerStatus) {
        if (!closed && client === source) onStatus(status)
    }

    fun setOnConnected(callback: () -> Unit) {
        onConnected = callback
    }

    /**
     * One connection attempt; the caller retries until the first success, and only then does
     * auto-reconnect take over. HiveMQ would otherwise retry a refused login by itself without
     * ever completing the connect future: this call would block forever, and new settings could
     * never replace the ones being refused.
     */
    fun connect(): Boolean {
        var newClient: Mqtt5AsyncClient? = null
        val connectedOnce = AtomicBoolean(false)
        return try {
            val builder = Mqtt5Client.builder()
                .identifier(config.clientId)
                .serverHost(config.host)
                .serverPort(config.port)
                .automaticReconnectWithDefaultConfig()
                .addConnectedListener {
                    connectedOnce.set(true)
                    // A reconnect already scheduled when disconnect() was called can't be
                    // cancelled, so drop its connection instead.
                    if (closed || client !== newClient) newClient?.disconnect() else {
                        report(newClient, BrokerStatus.Publishing)
                        onConnected?.invoke()
                    }
                }
                .addDisconnectedListener { ctx ->
                    val reconnect = connectedOnce.get() && !closed
                    if (!reconnect) ctx.reconnector.reconnect(false)
                    if (reconnect) {
                        val status = when {
                            ctx.cause.failureStatus() == BrokerStatus.LoginRefused -> BrokerStatus.LoginRefused
                            ctx.reconnector.attempts == 0 -> BrokerStatus.Reconnecting
                            else -> BrokerStatus.Unreachable
                        }
                        report(newClient, status)
                    }
                    logger.w {
                        "Disconnected from broker: ${ctx.cause.safeReason()}" +
                            if (reconnect) "; auto-reconnect armed" else ""
                    }
                }
                .willPublish(
                    Mqtt5WillPublish.builder()
                        .topic(config.willTopic)
                        .payload(config.willPayload.toByteArray())
                        .qos(MqttQos.AT_LEAST_ONCE)
                        .retain(true)
                        .build()
                )

            // TLS uses the JVM default trust store (publicly-trusted certs). Self-signed /
            // custom-CA brokers aren't supported yet — there's no CA-upload path.
            if (config.useTls) {
                builder.sslWithDefaultConfig()
            }

            if (config.username != null) {
                val auth = builder.simpleAuth().username(config.username)
                config.password?.let { auth.password(it.toByteArray()) }
                auth.applySimpleAuth()
            }

            newClient = builder.buildAsync()
            synchronized(this) { client = newClient }
            registerIncomingPublishCallback(newClient)
            newClient.connectWith()
                .cleanStart(false)
                .send()
                .get()
            logger.i { "Connected to ${config.host}:${config.port}" }
            true
        } catch (e: Exception) {
            runCatching {
                newClient?.disconnectWith()
                    ?.sessionExpiryInterval(0)
                    ?.send()
                    ?.get()
            }
            synchronized(this) {
                report(newClient, e.failureStatus())
                if (client === newClient) client = null
            }
            logger.e { "Connection failed: ${e.safeReason()}" }
            false
        }
    }

    /**
     * Closes the connection for good, also when it is currently waiting to reconnect. The broker
     * publishes our will ("offline"): on a normal disconnect it would drop it, and the retained
     * "online" would stay on the status topic of a stopped app or a prefix no longer in use.
     */
    fun disconnect() {
        synchronized(this) { closed = true }
        client?.disconnectWith()
            ?.reasonCode(Mqtt5DisconnectReasonCode.DISCONNECT_WITH_WILL_MESSAGE)
            ?.sessionExpiryInterval(0)
            ?.send()
        client = null
    }

    fun publish(topic: String, payload: String, retain: Boolean = false) {
        val bytes = payload.toByteArray(StandardCharsets.UTF_8)
        if (retain) {
            // Cache write and broker enqueue happen under the same lock as
            // republishRetained() to keep on-wire order matching call order;
            // otherwise replay could re-send a stale cached payload after a
            // newer live publish.
            retainedLock.withLock {
                retainedCache[topic] = bytes
                val c = client ?: return  // pre-connect seed: cache only, no send
                c.publishWith()
                    .topic(topic)
                    .payload(bytes)
                    .qos(MqttQos.AT_LEAST_ONCE)
                    .retain(true)
                    .send()
            }
            return
        }
        val c = client
        if (c == null) {
            logger.w { "Publish dropped (disconnected, non-retained): $topic" }
            return
        }
        c.publishWith()
            .topic(topic)
            .payload(bytes)
            .qos(MqttQos.AT_LEAST_ONCE)
            .retain(false)
            .send()
    }

    fun republishRetained() {
        retainedLock.withLock {
            val c = client ?: return
            retainedCache.forEach { (topic, bytes) ->
                c.publishWith()
                    .topic(topic)
                    .payload(bytes)
                    .qos(MqttQos.AT_LEAST_ONCE)
                    .retain(true)
                    .send()
            }
        }
    }

    fun incomingMessages(): Flow<Pair<String, String>> = incomingMessageChannel.receiveAsFlow()

    private fun registerIncomingPublishCallback(client: Mqtt5AsyncClient) {
        client.publishes(MqttGlobalPublishFilter.ALL) { msg: Mqtt5Publish ->
            val topic = msg.topic.toString()
            val payload = msg.payload.map { buf: ByteBuffer ->
                StandardCharsets.UTF_8.decode(buf).toString()
            }.orElse("")
            val result = incomingMessageChannel.trySend(topic to payload)
            if (result.isFailure) {
                logger.w { "Incoming MQTT message dropped: $topic" }
            }
        }
    }

    fun subscribe(vararg topics: String) {
        topics.forEach { topic ->
            client?.subscribeWith()
                ?.topicFilter(topic)
                ?.qos(MqttQos.AT_LEAST_ONCE)
                ?.send()
        }
    }
}
