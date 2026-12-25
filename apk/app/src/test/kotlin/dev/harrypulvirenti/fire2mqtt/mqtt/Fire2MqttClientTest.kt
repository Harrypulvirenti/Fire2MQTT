package dev.harrypulvirenti.fire2mqtt.mqtt

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/** Runs the real HiveMQ client against a minimal broker that only answers CONNECT. */
@Timeout(30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Fire2MqttClientTest {

    private class FakeBroker(@Volatile var accept: Boolean) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val port = server.localPort
        val connects = AtomicInteger()
        val open = AtomicInteger()
        /** Reason codes of the DISCONNECT packets received. */
        val disconnects = CopyOnWriteArrayList<Int>()

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    sockets += s
                    thread(isDaemon = true) { runCatching { serve(s) } }
                }
            }
        }

        private fun serve(s: Socket) {
            val buf = ByteArray(1024)
            if (s.getInputStream().read(buf) <= 0) return
            connects.incrementAndGet()
            // MQTT 5 CONNACK: success, or 0x87 "not authorized".
            val reason = if (accept) 0x00 else 0x87
            s.getOutputStream().write(byteArrayOf(0x20, 0x03, 0x00, reason.toByte(), 0x00))
            if (reason != 0) return s.close()
            open.incrementAndGet()
            try { while (true) {
                    val n = s.getInputStream().read(buf)
                    if (n <= 0) break
                    // DISCONNECT: type, length, reason (left out when it is 0x00).
                    if (buf[0] == 0xE0.toByte()) disconnects += if (n > 2) buf[2].toInt() else 0
                } } finally { open.decrementAndGet() }
        }

        fun dropClients() = sockets.forEach { runCatching { it.close() } }

        override fun close() {
            server.close()
            dropClients()
        }
    }

    private var broker: FakeBroker? = null

    @AfterEach fun tearDown() { broker?.close() }

    private fun clientFor(b: FakeBroker) = Fire2MqttClient(
        MqttConfig(
            host = "127.0.0.1", port = b.port, username = "u", password = "p", useTls = false,
            willTopic = "t/d/status", willPayload = "offline", prefix = "t", deviceId = "d",
        )
    )

    private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(condition())
    }

    @Test fun refusedLoginRecoversAfterCorrection() {
        val b = FakeBroker(accept = false).also { broker = it }
        val events = CopyOnWriteArrayList<BrokerStatus>()
        val client = clientFor(b)
        client.onStatus = { events += it }
        try {
            assertFalse(client.connect())
            assertEquals(BrokerStatus.LoginRefused, events.lastOrNull())
            b.accept = true
            assertTrue(client.connect())
            assertEquals(BrokerStatus.Publishing, events.last())
        } finally { client.disconnect() }
    }

    @Test fun unreachableBrokerDoesNotShowPublishing() {
        val b = FakeBroker(accept = true)
        b.close()
        val client = clientFor(b)
        val events = CopyOnWriteArrayList<BrokerStatus>()
        client.onStatus = { events += it }
        assertFalse(client.connect())
        assertEquals(BrokerStatus.Unreachable, events.lastOrNull())
    }

    @Test fun connectionFailuresDoNotExposeCredentials() {
        val error = java.util.concurrent.ExecutionException(java.io.IOException("synthetic-user synthetic-password"))
        assertEquals("IOException", error.safeReason())
    }

    @Test fun `a refused connect does not keep retrying on its own`() {
        val b = FakeBroker(accept = false).also { broker = it }
        assertFalse(clientFor(b).connect())
        // The caller owns retries until the first success. HiveMQ's first retry comes after ~1 s.
        Thread.sleep(3_500)
        assertEquals(1, b.connects.get())
    }

    /** Connected once, then dropped and refused, so auto-reconnect is running. */
    private fun reconnectingClient(b: FakeBroker): Fire2MqttClient {
        val client = clientFor(b)
        val events = CopyOnWriteArrayList<BrokerStatus>()
        client.onStatus = { events += it }
        assertTrue(client.connect())
        b.accept = false
        b.dropClients()
        waitUntil { events.lastOrNull() == BrokerStatus.LoginRefused }
        return client
    }

    @Test fun `disconnect stops a client that is waiting to reconnect`() {
        val b = FakeBroker(accept = true).also { broker = it }
        val client = reconnectingClient(b)
        client.disconnect()
        val before = b.connects.get()
        // The attempt already scheduled (~2 s) may still go out; the one after it (~4 s) must not.
        Thread.sleep(8_000)
        assertTrue(b.connects.get() <= before + 1) { "${b.connects.get() - before} more attempts" }
    }

    @Test fun `a late reconnect after disconnect does not stay connected`() {
        val b = FakeBroker(accept = true).also { broker = it }
        val client = reconnectingClient(b)
        val events = CopyOnWriteArrayList<BrokerStatus>()
        client.onStatus = { events += it }
        val announced = AtomicInteger()
        client.setOnConnected { announced.incrementAndGet() }
        client.disconnect()
        b.accept = true
        val before = b.connects.get()
        waitUntil { b.connects.get() > before }
        waitUntil { b.open.get() == 0 }
        assertEquals(0, announced.get())
        assertTrue(events.isEmpty())
    }

    @Test fun `disconnect has the broker announce offline`() {
        val b = FakeBroker(accept = true).also { broker = it }
        val client = clientFor(b)
        assertTrue(client.connect())
        client.disconnect()
        waitUntil { b.disconnects.isNotEmpty() }
        // 0x04, "disconnect with will message": a normal disconnect makes the broker drop the
        // will, which leaves the retained "online" on the status topic for good.
        assertEquals(listOf(0x04), b.disconnects.toList())
    }

    @Test fun `a dropped connection still reconnects`() {
        val b = FakeBroker(accept = true).also { broker = it }
        val client = clientFor(b)
        val events = CopyOnWriteArrayList<BrokerStatus>()
        client.onStatus = { events += it }
        try {
            assertTrue(client.connect())
            b.dropClients()
            waitUntil { b.connects.get() >= 2 }
            waitUntil { events.lastOrNull() == BrokerStatus.Publishing }
            assertEquals(listOf(BrokerStatus.Publishing, BrokerStatus.Reconnecting, BrokerStatus.Publishing), events)
        } finally { client.disconnect() }
    }
}
