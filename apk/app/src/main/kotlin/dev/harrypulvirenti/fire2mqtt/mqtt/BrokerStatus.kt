package dev.harrypulvirenti.fire2mqtt.mqtt

import com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5ConnAckException
import com.hivemq.client.mqtt.mqtt5.message.connect.connack.Mqtt5ConnAckReasonCode

internal enum class BrokerStatus { Stopped, Connecting, Publishing, Reconnecting, LoginRefused, Unreachable }

// Futures wrap the broker response. Neither exception messages nor broker reason strings
// are safe to display or log.
private fun Throwable.refusal() = generateSequence(this) { it.cause }
    .filterIsInstance<Mqtt5ConnAckException>().firstOrNull()?.mqttMessage?.reasonCode

internal fun Throwable.safeReason(): String =
    refusal()?.name ?: generateSequence(this) { it.cause }.last().javaClass.simpleName

internal fun Throwable.failureStatus() = when (refusal()) {
    Mqtt5ConnAckReasonCode.BAD_USER_NAME_OR_PASSWORD,
    Mqtt5ConnAckReasonCode.NOT_AUTHORIZED -> BrokerStatus.LoginRefused
    else -> BrokerStatus.Unreachable
}
