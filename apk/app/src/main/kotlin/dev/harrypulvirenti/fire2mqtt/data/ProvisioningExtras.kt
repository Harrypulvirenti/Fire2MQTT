package dev.harrypulvirenti.fire2mqtt.data

import android.content.Intent
import co.touchlab.kermit.Logger

private val logger = Logger.withTag("Fire2MQTT/Provisioning")

/**
 * Broker settings handed to the app by Home Assistant's ADB provisioning step.
 *
 * The integration launches [ProvisioningExtras.PROVISION_ENTRY] with these
 * values as Intent extras (see `custom_components/fire2mqtt/const.py` `EXTRA_*` and
 * `adb_provision._build_launch_cmd`), so the user configures the broker once in Home
 * Assistant instead of typing it on the TV remote. Fields are null when the matching
 * extra is absent; only non-null fields are persisted.
 */
data class ProvisioningConfig(
    val host: String? = null,
    val port: Int? = null,
    val username: String? = null,
    val password: String? = null,
    val deviceId: String? = null,
    val topicPrefix: String? = null,
    val useTls: Boolean? = null,
) {
    /**
     * A saved login belongs to the broker it was entered for. When [host] differs from
     * [savedHost], login fields that weren't provided are blanked instead of left as saved, so
     * the old login is never sent to a new address.
     */
    fun withoutLoginReuse(savedHost: String): ProvisioningConfig =
        if (host == null || host == savedHost) this
        else copy(username = username.orEmpty(), password = password.orEmpty())
}

/**
 * Parses the launch-intent wire contract. The extra keys here are the APK half of the
 * contract and must stay in sync with the integration's `EXTRA_*` constants. All extras
 * arrive as strings (`am start --es`); [port] and [useTls] are parsed from those strings.
 */
object ProvisioningExtras {
    /**
     * The only entry whose extras are trusted: an alias of MainActivity that the manifest
     * protects with a permission the adb shell holds and ordinary apps can't get. MainActivity
     * itself is the launcher entry, which any installed app can start with extras of its choosing.
     */
    const val PROVISION_ENTRY = "dev.harrypulvirenti.fire2mqtt.ui.ProvisionActivity"

    const val EXTRA_BROKER_HOST = "broker_host"
    const val EXTRA_BROKER_PORT = "broker_port"
    const val EXTRA_BROKER_USERNAME = "broker_username"
    const val EXTRA_BROKER_PASSWORD = "broker_password"
    const val EXTRA_TOPIC_PREFIX = "topic_prefix"
    const val EXTRA_DEVICE_ID = "device_id"
    const val EXTRA_USE_TLS = "use_tls"

    private val KEYS = listOf(
        EXTRA_BROKER_HOST, EXTRA_BROKER_PORT, EXTRA_BROKER_USERNAME, EXTRA_BROKER_PASSWORD,
        EXTRA_TOPIC_PREFIX, EXTRA_DEVICE_ID, EXTRA_USE_TLS,
    )

    /** Pure parse from a key→value map. Returns null if no broker extras are present. */
    fun parse(values: Map<String, String?>): ProvisioningConfig? {
        if (KEYS.none { values[it] != null }) return null
        return ProvisioningConfig(
            host        = values[EXTRA_BROKER_HOST],
            port        = values[EXTRA_BROKER_PORT]?.toIntOrNull(),
            username    = values[EXTRA_BROKER_USERNAME],
            password    = values[EXTRA_BROKER_PASSWORD],
            deviceId    = values[EXTRA_DEVICE_ID],
            topicPrefix = values[EXTRA_TOPIC_PREFIX],
            useTls      = values[EXTRA_USE_TLS]?.equals("true", ignoreCase = true),
        )
    }

    /**
     * Intent adapter over [parse]; reads each known extra as a string. Null unless the intent
     * came in through [PROVISION_ENTRY]; settings sent elsewhere are ignored with a warning,
     * since that is also what an integration older than this entry does.
     */
    fun parse(intent: Intent?): ProvisioningConfig? {
        if (intent == null) return null
        if (intent.component?.className != PROVISION_ENTRY) {
            // Reading extras can throw on a crafted Parcelable, and any app can get here.
            if (runCatching { KEYS.any(intent::hasExtra) }.getOrDefault(false)) {
                logger.w {
                    "Ignored broker settings from an unprotected launch. If Home Assistant sent " +
                        "them, update the Fire2MQTT integration and re-provision."
                }
            }
            return null
        }
        return parse(KEYS.associateWith { intent.getStringExtra(it) })
    }
}
