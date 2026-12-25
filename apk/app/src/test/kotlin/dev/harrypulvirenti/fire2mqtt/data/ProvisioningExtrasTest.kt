package dev.harrypulvirenti.fire2mqtt.data

import android.content.Intent
import dev.harrypulvirenti.fire2mqtt.data.ProvisioningExtras.EXTRA_BROKER_HOST
import dev.harrypulvirenti.fire2mqtt.data.ProvisioningExtras.EXTRA_BROKER_PASSWORD
import dev.harrypulvirenti.fire2mqtt.data.ProvisioningExtras.EXTRA_BROKER_PORT
import dev.harrypulvirenti.fire2mqtt.data.ProvisioningExtras.EXTRA_BROKER_USERNAME
import dev.harrypulvirenti.fire2mqtt.data.ProvisioningExtras.EXTRA_DEVICE_ID
import dev.harrypulvirenti.fire2mqtt.data.ProvisioningExtras.EXTRA_TOPIC_PREFIX
import dev.harrypulvirenti.fire2mqtt.data.ProvisioningExtras.EXTRA_USE_TLS
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import io.mockk.every
import io.mockk.mockk
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.w3c.dom.Element

class ProvisioningExtrasTest {

    @Test fun `returns null when no broker extras present`() {
        assertNull(ProvisioningExtras.parse(emptyMap()))
        assertNull(ProvisioningExtras.parse(mapOf("unrelated" to "x")))
    }

    @Test fun `parses all provided fields`() {
        val cfg = ProvisioningExtras.parse(
            mapOf(
                EXTRA_BROKER_HOST to "192.168.1.10",
                EXTRA_BROKER_PORT to "8883",
                EXTRA_BROKER_USERNAME to "user",
                EXTRA_BROKER_PASSWORD to "pass",
                EXTRA_DEVICE_ID to "living_room",
                EXTRA_TOPIC_PREFIX to "fire2mqtt",
                EXTRA_USE_TLS to "true",
            )
        )!!
        assertEquals("192.168.1.10", cfg.host)
        assertEquals(8883, cfg.port)
        assertEquals("user", cfg.username)
        assertEquals("pass", cfg.password)
        assertEquals("living_room", cfg.deviceId)
        assertEquals("fire2mqtt", cfg.topicPrefix)
        assertEquals(true, cfg.useTls)
    }

    @Test fun `absent fields stay null when only some extras are present`() {
        val cfg = ProvisioningExtras.parse(mapOf(EXTRA_BROKER_HOST to "h"))!!
        assertEquals("h", cfg.host)
        assertNull(cfg.port)
        assertNull(cfg.username)
        assertNull(cfg.useTls)
    }

    @Test fun `invalid port becomes null rather than throwing`() {
        val cfg = ProvisioningExtras.parse(
            mapOf(EXTRA_BROKER_HOST to "h", EXTRA_BROKER_PORT to "notanumber")
        )!!
        assertNull(cfg.port)
    }

    @Test fun `use_tls parses case-insensitively and defaults non-true to false`() {
        assertEquals(true, ProvisioningExtras.parse(mapOf(EXTRA_USE_TLS to "TRUE"))!!.useTls)
        assertEquals(false, ProvisioningExtras.parse(mapOf(EXTRA_USE_TLS to "false"))!!.useTls)
        assertEquals(false, ProvisioningExtras.parse(mapOf(EXTRA_USE_TLS to "garbage"))!!.useTls)
    }

    // ── who may provision ────────────────────────────────────────────────────

    private fun intent(componentClass: String?): Intent = mockk {
        every { component } returns componentClass?.let { name -> mockk { every { className } returns name } }
        every { getStringExtra(any()) } returns null
        every { getStringExtra(EXTRA_BROKER_HOST) } returns "192.168.1.10"
        every { hasExtra(any()) } returns false
        every { hasExtra(EXTRA_BROKER_HOST) } returns true
    }

    private fun warningsFrom(block: () -> Unit): List<String> {
        val messages = mutableListOf<String>()
        val before = Logger.config.logWriterList
        Logger.setLogWriters(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if (severity == Severity.Warn) messages += message
            }
        })
        try { block() } finally { Logger.setLogWriters(before) }
        return messages
    }

    @Test fun `extras are read when launched through the protected entry`() {
        assertEquals("192.168.1.10", ProvisioningExtras.parse(intent(ProvisioningExtras.PROVISION_ENTRY))?.host)
    }

    @Test fun `extras on the launcher activity are ignored`() {
        // Any installed app can start MainActivity with extras of its choosing.
        assertNull(ProvisioningExtras.parse(intent("dev.harrypulvirenti.fire2mqtt.ui.MainActivity")))
        assertNull(ProvisioningExtras.parse(intent(null)))
        assertNull(ProvisioningExtras.parse(null as Intent?))
    }

    @Test fun `ignored extras leave a warning without their values`() {
        // An integration that predates the protected entry still sends the extras here.
        val warnings = warningsFrom {
            ProvisioningExtras.parse(intent("dev.harrypulvirenti.fire2mqtt.ui.MainActivity"))
        }
        assertEquals(1, warnings.size)
        assertFalse("192.168.1.10" in warnings.single())
    }

    @Test fun `a normal launch leaves no warning`() {
        val launcher = mockk<Intent> {
            every { component } returns mockk { every { className } returns "dev.harrypulvirenti.fire2mqtt.ui.MainActivity" }
            every { hasExtra(any()) } returns false
        }
        assertEquals(emptyList<String>(), warningsFrom { ProvisioningExtras.parse(launcher) })
    }

    @Test fun `an intent whose extras can't be read is ignored`() {
        // A crafted Parcelable makes any extras access throw; that must not crash the app.
        val broken = mockk<Intent> {
            every { component } returns mockk { every { className } returns "dev.harrypulvirenti.fire2mqtt.ui.MainActivity" }
            every { hasExtra(any()) } throws RuntimeException("bad parcel")
        }
        assertNull(ProvisioningExtras.parse(broken))
    }

    @Test fun `the manifest protects the provisioning entry with a permission only adb holds`() {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val aliases = doc.getElementsByTagName("activity-alias")
        val alias = (0 until aliases.length).map { aliases.item(it) as Element }.single {
            "dev.harrypulvirenti.fire2mqtt" + it.getAttributeNS(ns, "name") == ProvisioningExtras.PROVISION_ENTRY
        }
        assertEquals("android.permission.DUMP", alias.getAttributeNS(ns, "permission"))
        assertEquals("true", alias.getAttributeNS(ns, "exported"))
        assertEquals(".ui.MainActivity", alias.getAttributeNS(ns, "targetActivity"))
    }

    // ── a saved login never follows a new broker address ─────────────────────

    @Test fun `a new host without a login drops the saved one`() {
        val cfg = ProvisioningConfig(host = "evil.example").withoutLoginReuse(savedHost = "192.168.1.10")
        assertEquals("", cfg.username)
        assertEquals("", cfg.password)
    }

    @Test fun `a new host with only a username drops the saved password`() {
        val cfg = ProvisioningConfig(host = "new", username = "u").withoutLoginReuse(savedHost = "old")
        assertEquals("u", cfg.username)
        assertEquals("", cfg.password)
    }

    @Test fun `a new host with its own login keeps that login`() {
        val cfg = ProvisioningConfig(host = "new", username = "u", password = "p")
        assertEquals(cfg, cfg.withoutLoginReuse(savedHost = "old"))
    }

    @Test fun `the same or an absent host leaves the saved login alone`() {
        val same = ProvisioningConfig(host = "h", port = 1884)
        assertEquals(same, same.withoutLoginReuse(savedHost = "h"))
        val none = ProvisioningConfig(topicPrefix = "p")
        assertEquals(none, none.withoutLoginReuse(savedHost = "h"))
    }
}
