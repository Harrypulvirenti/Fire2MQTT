package dev.harrypulvirenti.fire2mqtt.service

import dev.harrypulvirenti.fire2mqtt.mqtt.BrokerHostValidator
import dev.harrypulvirenti.fire2mqtt.mqtt.BrokerStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One owner per service start. Retire the previous owner before waiting for its pipeline. */
internal class BrokerSession private constructor() {
    companion object {
        private var active: BrokerSession? = null
        private val current = MutableStateFlow(BrokerStatus.Stopped)
        val status = current.asStateFlow()

        @Synchronized fun start() = BrokerSession().also {
            active = it
            current.value = BrokerStatus.Connecting
        }

        @Synchronized fun stop() {
            active = null
            current.value = BrokerStatus.Stopped
        }
    }

    fun report(status: BrokerStatus) = synchronized(Companion) {
        if (active === this) current.value = status
    }

    // Pin cleartext connections to a validated LAN address. Keep the hostname for TLS.
    fun targetHost(host: String, tls: Boolean): String? {
        val target = when {
            host.isBlank() -> null
            tls -> host
            else -> BrokerHostValidator.resolveToPrivateAddress(host)
        }
        if (target == null) synchronized(Companion) {
            if (active === this) stop()
        }
        return target
    }
}
