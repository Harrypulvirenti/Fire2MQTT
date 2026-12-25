"""Tests for the Fire2MQTT config flow and options flow."""
from __future__ import annotations

from contextlib import contextmanager
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

import pytest
import voluptuous as vol
from homeassistant.core import HomeAssistant
from pytest_homeassistant_custom_component.common import MockConfigEntry

from custom_components.fire2mqtt.config_flow import Fire2MqttConfigFlow
from custom_components.fire2mqtt.const import (
    CONF_BROKER_HOST,
    CONF_BROKER_PASSWORD,
    CONF_BROKER_PORT,
    CONF_BROKER_USERNAME,
    CONF_CUSTOM_MQTT_USER,
    CONF_DEVICE_ID,
    CONF_ENABLED_APPS,
    CONF_FIRE_TV_IP,
    CONF_IDLE_TIMEOUT,
    CONF_TOPIC_PREFIX,
    CONF_USE_TLS,
    DEFAULT_IDLE_TIMEOUT,
    DEFAULT_TOPIC_PREFIX,
    DOMAIN,
)
from custom_components.fire2mqtt.data.apps import CURATED_APPS


# ── helpers ──────────────────────────────────────────────────────────────────

def _patch_mqtt_client(available: bool = True):
    return patch(
        "homeassistant.components.mqtt.async_wait_for_mqtt_client",
        AsyncMock(return_value=available),
    )


def _patch_apk_check(online: bool = True):
    return patch.object(
        Fire2MqttConfigFlow,
        "_check_apk_reachable",
        AsyncMock(return_value=online),
    )


def _schema_defaults(result) -> dict:
    """Extract {key: default value} from a returned form's voluptuous schema."""
    return {
        marker.schema: marker.default()
        for marker in result["data_schema"].schema
        if getattr(marker, "default", vol.UNDEFINED) is not vol.UNDEFINED
    }


def _add_mqtt_entry(hass: HomeAssistant, **data) -> MockConfigEntry:
    """Register a fake HA MQTT config entry so the provisioning form can read its broker."""
    entry = MockConfigEntry(domain="mqtt", data=data)
    entry.add_to_hass(hass)
    return entry


VALID_INPUT = {
    "device_name": "Living Room",
    CONF_DEVICE_ID: "living_room",
    CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
}

# The comprehensive one-form ADB branch collects device + broker fields together.
PROVISION_INPUT = {
    CONF_FIRE_TV_IP: "10.0.0.50",
    "device_name": "Living Room",
    CONF_DEVICE_ID: "living_room",
    CONF_BROKER_HOST: "192.168.1.10",
    CONF_BROKER_PORT: 1883,
    CONF_BROKER_USERNAME: "user",
    CONF_BROKER_PASSWORD: "pass",
    CONF_USE_TLS: False,
    CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
}


# ── config flow ──────────────────────────────────────────────────────────────

async def _advance_to_config_form(hass: HomeAssistant) -> str:
    """Drive user (install-choice menu) → manual_install → manual_grant_permissions →
    manual_configure_app → config form; return flow_id."""
    with _patch_mqtt_client():
        await hass.config_entries.flow.async_init(DOMAIN, context={"source": "user"})
        flow_id = list(hass.config_entries.flow.async_progress())[0]["flow_id"]
        await hass.config_entries.flow.async_configure(
            flow_id, user_input={"next_step_id": "manual_install"}
        )
        await hass.config_entries.flow.async_configure(flow_id, user_input={})
        await hass.config_entries.flow.async_configure(flow_id, user_input={})
        result = await hass.config_entries.flow.async_configure(flow_id, user_input={})
    assert result["type"] == "form"
    assert result["step_id"] == "config"
    return flow_id


async def test_install_menu_shown_on_init(hass: HomeAssistant):
    with _patch_mqtt_client():
        result = await hass.config_entries.flow.async_init(
            DOMAIN, context={"source": "user"}
        )
    assert result["type"] == "menu"
    assert result["step_id"] == "user"
    assert set(result["menu_options"]) == {"provision_adb", "manual_install"}


async def test_aborts_when_mqtt_not_configured(hass: HomeAssistant):
    with _patch_mqtt_client(available=False):
        result = await hass.config_entries.flow.async_init(
            DOMAIN, context={"source": "user"}
        )
    assert result["type"] == "abort"
    assert result["reason"] == "mqtt_not_configured"


async def test_manual_install_leads_to_grant_permissions_form(hass: HomeAssistant):
    with _patch_mqtt_client():
        await hass.config_entries.flow.async_init(DOMAIN, context={"source": "user"})
        flow_id = list(hass.config_entries.flow.async_progress())[0]["flow_id"]
        await hass.config_entries.flow.async_configure(
            flow_id, user_input={"next_step_id": "manual_install"}
        )
        result = await hass.config_entries.flow.async_configure(flow_id, user_input={})
    assert result["type"] == "form"
    assert result["step_id"] == "manual_grant_permissions"


async def test_grant_permissions_leads_to_configure_app_form(hass: HomeAssistant):
    with _patch_mqtt_client():
        await hass.config_entries.flow.async_init(DOMAIN, context={"source": "user"})
        flow_id = list(hass.config_entries.flow.async_progress())[0]["flow_id"]
        await hass.config_entries.flow.async_configure(
            flow_id, user_input={"next_step_id": "manual_install"}
        )
        await hass.config_entries.flow.async_configure(flow_id, user_input={})
        result = await hass.config_entries.flow.async_configure(flow_id, user_input={})
    assert result["type"] == "form"
    assert result["step_id"] == "manual_configure_app"


async def test_manual_install_leads_to_config_form(hass: HomeAssistant):
    flow_id = await _advance_to_config_form(hass)
    assert flow_id  # reaching the config form is the assertion (made in the helper)


async def test_invalid_device_id_shows_error(hass: HomeAssistant):
    flow_id = await _advance_to_config_form(hass)
    with _patch_apk_check():
        result = await hass.config_entries.flow.async_configure(
            flow_id, user_input={**VALID_INPUT, CONF_DEVICE_ID: "Has Spaces!"},
        )
    assert result["type"] == "form"
    assert result["errors"].get(CONF_DEVICE_ID) == "invalid_device_id"


async def test_manual_install_valid_config_creates_entry(hass: HomeAssistant):
    flow_id = await _advance_to_config_form(hass)
    with _patch_apk_check(online=True):
        result = await hass.config_entries.flow.async_configure(
            flow_id, user_input=VALID_INPUT,
        )
    assert result["type"] == "create_entry"
    assert result["data"][CONF_DEVICE_ID] == "living_room"
    assert result["data"][CONF_TOPIC_PREFIX] == DEFAULT_TOPIC_PREFIX
    assert result["title"] == "Living Room"


async def test_apk_not_reachable_shows_error(hass: HomeAssistant):
    flow_id = await _advance_to_config_form(hass)
    with _patch_apk_check(online=False):
        result = await hass.config_entries.flow.async_configure(
            flow_id, user_input=VALID_INPUT,
        )
    assert result["type"] == "form"
    assert result["errors"].get("base") == "apk_not_reachable"
    assert result["description_placeholders"]["status_topic"] == (
        f"{DEFAULT_TOPIC_PREFIX}/living_room/status"
    )


async def test_force_continue_bypasses_apk_error(hass: HomeAssistant):
    flow_id = await _advance_to_config_form(hass)

    # Step 1: first submit → APK offline → form re-shown with _force_continue field
    with _patch_apk_check(online=False):
        result = await hass.config_entries.flow.async_configure(flow_id, user_input=VALID_INPUT)
    assert result["type"] == "form"
    assert result["errors"].get("base") == "apk_not_reachable"

    # Step 2: re-submit with _force_continue=True → entry created (offline APK bypassed)
    with _patch_apk_check(online=False):
        result = await hass.config_entries.flow.async_configure(
            flow_id, user_input={**VALID_INPUT, "_force_continue": True}
        )
    assert result["type"] == "create_entry"
    assert result["data"][CONF_DEVICE_ID] == "living_room"


async def test_duplicate_device_id_aborts(hass: HomeAssistant):
    existing = MockConfigEntry(
        domain=DOMAIN,
        unique_id=f"{DOMAIN}_living_room",
        data={CONF_DEVICE_ID: "living_room", CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX},
    )
    existing.add_to_hass(hass)

    flow_id = await _advance_to_config_form(hass)
    with _patch_apk_check(online=True):
        result = await hass.config_entries.flow.async_configure(
            flow_id, user_input=VALID_INPUT,
        )
    assert result["type"] == "abort"
    assert result["reason"] == "already_configured"


# ── ADB provisioning step ─────────────────────────────────────────────────────

async def _advance_to_provision_form(hass: HomeAssistant) -> dict:
    """Drive the flow through user menu → provision_adb form; return the form result."""
    with _patch_mqtt_client():
        await hass.config_entries.flow.async_init(DOMAIN, context={"source": "user"})
        flow_id = list(hass.config_entries.flow.async_progress())[0]["flow_id"]
        result = await hass.config_entries.flow.async_configure(
            flow_id, user_input={"next_step_id": "provision_adb"}
        )
    assert result["type"] == "form"
    assert result["step_id"] == "provision_adb"
    return result


async def test_provision_adb_success_creates_entry(hass: HomeAssistant):
    from custom_components.fire2mqtt.adb_provision import BrokerConfig, ProvisionResult

    flow_id = (await _advance_to_provision_form(hass))["flow_id"]
    mock = AsyncMock(return_value=ProvisionResult(installed=True, write_secure_settings=True))
    with patch("custom_components.fire2mqtt.adb_provision.async_provision", mock):
        result = await hass.config_entries.flow.async_configure(
            flow_id, user_input=PROVISION_INPUT
        )
    # The comprehensive form provisions and creates the entry in one shot.
    assert result["type"] == "create_entry"
    assert result["data"][CONF_DEVICE_ID] == "living_room"
    assert result["data"][CONF_TOPIC_PREFIX] == DEFAULT_TOPIC_PREFIX

    # The broker config was forwarded to provisioning (args: hass, ip, config, port).
    config = mock.call_args.args[2]
    assert isinstance(config, BrokerConfig)
    assert config.host == "192.168.1.10"
    assert config.device_id == "living_room"
    assert config.use_tls is False


async def test_provision_adb_invalid_device_id_shows_error(hass: HomeAssistant):
    flow_id = (await _advance_to_provision_form(hass))["flow_id"]
    result = await hass.config_entries.flow.async_configure(
        flow_id, user_input={**PROVISION_INPUT, CONF_DEVICE_ID: "Bad ID!"}
    )
    assert result["type"] == "form"
    assert result["step_id"] == "provision_adb"
    assert result["errors"].get(CONF_DEVICE_ID) == "invalid_device_id"


async def test_provision_adb_error_reshows_form(hass: HomeAssistant):
    from custom_components.fire2mqtt.adb_provision import ProvisionError

    flow_id = (await _advance_to_provision_form(hass))["flow_id"]
    with patch(
        "custom_components.fire2mqtt.adb_provision.async_provision",
        AsyncMock(side_effect=ProvisionError("adb_unreachable", "timeout")),
    ):
        result = await hass.config_entries.flow.async_configure(
            flow_id, user_input=PROVISION_INPUT
        )
    assert result["type"] == "form"
    assert result["step_id"] == "provision_adb"
    assert result["errors"].get("base") == "adb_unreachable"


async def test_provision_form_prefills_broker_from_mqtt_entry(hass: HomeAssistant):
    """The form defaults host/port/username/password from HA's existing MQTT entry."""
    _add_mqtt_entry(
        hass, broker="192.168.1.50", port=1884, username="mq", password="secret"
    )
    result = await _advance_to_provision_form(hass)
    defaults = _schema_defaults(result)
    assert defaults[CONF_BROKER_HOST] == "192.168.1.50"
    assert defaults[CONF_BROKER_PORT] == 1884
    assert defaults[CONF_BROKER_USERNAME] == "mq"
    assert defaults[CONF_BROKER_PASSWORD] == "secret"


async def test_provision_form_substitutes_lan_ip_for_local_broker(hass: HomeAssistant):
    """A broker only reachable on the HA host (core-mosquitto) becomes HA's LAN IP."""
    _add_mqtt_entry(hass, broker="core-mosquitto", port=1883)
    with patch(
        "homeassistant.components.network.async_get_source_ip",
        AsyncMock(return_value="10.0.0.7"),
    ):
        result = await _advance_to_provision_form(hass)
    assert _schema_defaults(result)[CONF_BROKER_HOST] == "10.0.0.7"


async def test_provision_form_host_stays_required_without_mqtt_entry(hass: HomeAssistant):
    """With no MQTT entry to learn from, the host field keeps no default (stays required)."""
    result = await _advance_to_provision_form(hass)
    assert CONF_BROKER_HOST not in _schema_defaults(result)


# ── options flow ──────────────────────────────────────────────────────────────

@pytest.fixture
def config_entry_with_options(hass: HomeAssistant) -> MockConfigEntry:
    entry = MockConfigEntry(
        domain=DOMAIN,
        data={CONF_DEVICE_ID: "living_room", CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX},
        options={
            CONF_ENABLED_APPS: list(CURATED_APPS.keys()),
            CONF_IDLE_TIMEOUT: DEFAULT_IDLE_TIMEOUT,
        },
    )
    entry.add_to_hass(hass)
    return entry


async def test_options_flow_shows_form(hass: HomeAssistant, config_entry_with_options):
    result = await hass.config_entries.options.async_init(
        config_entry_with_options.entry_id
    )
    assert result["type"] == "form"
    assert result["step_id"] == "init"


async def test_options_flow_saves_selection(hass: HomeAssistant, config_entry_with_options):
    result = await hass.config_entries.options.async_init(
        config_entry_with_options.entry_id
    )
    result = await hass.config_entries.options.async_configure(
        result["flow_id"],
        user_input={
            CONF_ENABLED_APPS: ["netflix", "jellyfin"],
            CONF_IDLE_TIMEOUT: 5,
        },
    )
    assert result["type"] == "create_entry"
    assert result["data"][CONF_ENABLED_APPS] == ["netflix", "jellyfin"]
    assert result["data"][CONF_IDLE_TIMEOUT] == 5


async def test_invalid_topic_prefix_shows_error(hass: HomeAssistant):
    flow_id = await _advance_to_config_form(hass)
    with _patch_apk_check():
        result = await hass.config_entries.flow.async_configure(
            flow_id, user_input={**VALID_INPUT, CONF_TOPIC_PREFIX: "bad/#/prefix"},
        )
    assert result["type"] == "form"
    assert result["errors"].get(CONF_TOPIC_PREFIX) == "invalid_topic_prefix"


async def test_nested_topic_prefix_accepted(hass: HomeAssistant):
    flow_id = await _advance_to_config_form(hass)
    with _patch_apk_check(online=True):
        result = await hass.config_entries.flow.async_configure(
            flow_id, user_input={**VALID_INPUT, CONF_TOPIC_PREFIX: "home/media/fire2mqtt"},
        )
    assert result["type"] == "create_entry"


# ── reconfigure flow ──────────────────────────────────────────────────────────

def _reconfigure_entry(hass: HomeAssistant, ip: str | None = "10.0.0.50", **data) -> MockConfigEntry:
    """A Fire2MQTT entry for the reconfigure flow. With ``ip``, it looks loaded: the device
    has reported its address (what the flow re-provisions to)."""
    entry = MockConfigEntry(
        domain=DOMAIN,
        unique_id=f"{DOMAIN}_living_room",
        data={CONF_DEVICE_ID: "living_room", CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX, **data},
    )
    entry.add_to_hass(hass)
    if ip is not None:
        entry.runtime_data = SimpleNamespace(
            coordinator=SimpleNamespace(data=SimpleNamespace(device_info={"ip": ip}))
        )
    return entry


class _Device:
    """Stands in for MQTT + ADB during reconfigure: records the pushed broker config and
    answers on the status topic like the app would (a retained copy on subscribe, then a
    live ``online`` once provisioned, unless ``comes_online`` is False)."""

    def __init__(self, comes_online: bool = True, provision_error=None, status=None) -> None:
        # Retained status the broker holds, per topic prefix.
        self.status = status if status is not None else {DEFAULT_TOPIC_PREFIX: "online"}
        self.comes_online = comes_online
        self.provision_error = provision_error
        self.callbacks: dict[str, list] = {}
        self.configs: list = []
        self.unsubscribed = 0
        self.entry = None  # set to record the entry data seen while provisioning
        self.data_at_provision = None

    @staticmethod
    def _msg(topic: str, payload: str, retain: bool):
        return SimpleNamespace(topic=topic, payload=payload, retain=retain)

    async def subscribe(self, hass, topic, callback):
        self.callbacks.setdefault(topic, []).append(callback)
        for prefix, payload in self.status.items():  # stale retained copy
            if topic.startswith(f"{prefix}/"):
                callback(self._msg(topic, payload, retain=True))

        def _unsub():
            self.unsubscribed += 1

        return _unsub

    async def provision(self, hass, host, config, port):
        from custom_components.fire2mqtt.adb_provision import ProvisionResult

        if self.provision_error is not None:
            raise self.provision_error
        self.configs.append((host, config))
        if self.entry is not None:
            self.data_at_provision = dict(self.entry.data)
        if self.comes_online:
            topic = f"{config.topic_prefix}/{config.device_id}/status"
            for cb in self.callbacks.get(topic, []):
                cb(self._msg(topic, "online", retain=False))
        return ProvisionResult(launched=True)

    @contextmanager
    def patched(self):
        with (
            patch("homeassistant.components.mqtt.async_subscribe", side_effect=self.subscribe),
            patch(
                "custom_components.fire2mqtt.adb_provision.async_provision",
                side_effect=self.provision,
            ),
            patch("custom_components.fire2mqtt.config_flow._RECONFIGURE_ONLINE_TIMEOUT", 0.05),
            patch(
                "custom_components.fire2mqtt.config_flow._STATUS_TIMEOUT", 0.05
            ),
            # The entry isn't really set up here; reloading it is HA's job, not under test.
            patch("homeassistant.config_entries.ConfigEntries.async_schedule_reload") as reload,
        ):
            self.reload = reload
            yield


async def _reconfigure(hass: HomeAssistant, entry: MockConfigEntry, user_input: dict, device: _Device):
    result = await entry.start_reconfigure_flow(hass)
    assert result["type"] == "form"
    with device.patched():
        return await hass.config_entries.flow.async_configure(result["flow_id"], user_input=user_input)


def _custom_user_section(result):
    """Return (section marker, {field: suggested value}) for the form's custom-user section."""
    for marker, value in result["data_schema"].schema.items():
        if marker.schema == CONF_CUSTOM_MQTT_USER:
            suggested = {
                inner.schema: (inner.description or {}).get("suggested_value")
                for inner in value.schema.schema
            }
            return value, suggested
    raise AssertionError("no custom MQTT user section")


async def test_reconfigure_shows_collapsed_empty_custom_user_section(hass: HomeAssistant):
    entry = _reconfigure_entry(hass)
    result = await entry.start_reconfigure_flow(hass)
    section, suggested = _custom_user_section(result)
    assert section.options["collapsed"] is True
    assert suggested == {CONF_BROKER_USERNAME: None, CONF_BROKER_PASSWORD: None}


async def test_reconfigure_prefills_saved_username_but_never_the_password(hass: HomeAssistant):
    entry = _reconfigure_entry(hass, broker_username="tvuser", broker_password="tvpass")
    result = await entry.start_reconfigure_flow(hass)
    section, suggested = _custom_user_section(result)
    assert section.options["collapsed"] is False
    assert suggested == {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: None}


async def test_reconfigure_updates_topic_prefix(hass: HomeAssistant):
    """The new prefix is saved and pushed to the app, which used to keep the old one."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    device = _Device()
    result = await _reconfigure(hass, entry, {CONF_TOPIC_PREFIX: "newprefix"}, device)
    assert result["type"] == "abort"
    assert result["reason"] == "reconfigure_successful"
    assert entry.data[CONF_TOPIC_PREFIX] == "newprefix"
    assert entry.data[CONF_DEVICE_ID] == "living_room"
    host, config = device.configs[0]
    assert host == "10.0.0.50"
    assert config.topic_prefix == "newprefix"
    assert device.unsubscribed == 1
    device.reload.assert_called_once_with(entry.entry_id)


async def test_reconfigure_leaves_reloading_a_loaded_entry_to_its_update_listener(
    hass: HomeAssistant,
):
    """Saving a loaded entry already reloads it (update listener); don't reload it twice."""
    from homeassistant.config_entries import ConfigEntryState

    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    entry.mock_state(hass, ConfigEntryState.LOADED)
    device = _Device()
    result = await _reconfigure(hass, entry, {CONF_TOPIC_PREFIX: "newprefix"}, device)
    assert result["reason"] == "reconfigure_successful"
    device.reload.assert_not_called()


async def test_reconfigure_rejects_invalid_prefix(hass: HomeAssistant):
    entry = _reconfigure_entry(hass)
    device = _Device()
    result = await _reconfigure(hass, entry, {CONF_TOPIC_PREFIX: "nope+wild"}, device)
    assert result["type"] == "form"
    assert result["errors"].get(CONF_TOPIC_PREFIX) == "invalid_topic_prefix"
    assert device.configs == []


async def test_reconfigure_without_custom_user_pushes_ha_login(hass: HomeAssistant):
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883, username="ha", password="ha-pass")
    entry = _reconfigure_entry(hass)
    device = _Device()
    await _reconfigure(hass, entry, {CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX}, device)
    _, config = device.configs[0]
    assert (config.username, config.password) == ("ha", "ha-pass")
    assert CONF_BROKER_USERNAME not in entry.data
    assert CONF_BROKER_PASSWORD not in entry.data


async def test_reconfigure_saves_custom_user_and_pushes_it(hass: HomeAssistant):
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883, username="ha", password="ha-pass")
    entry = _reconfigure_entry(hass)
    device = _Device()
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
    }, device)
    assert result["reason"] == "reconfigure_successful"
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"
    assert entry.data[CONF_BROKER_PASSWORD] == "tvpass"
    _, config = device.configs[0]
    assert (config.username, config.password) == ("tvuser", "tvpass")
    assert config.host == "192.168.1.50"  # broker address still comes from HA's MQTT entry


async def test_reconfigure_empty_password_keeps_the_saved_one(hass: HomeAssistant):
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883, username="ha", password="ha-pass")
    entry = _reconfigure_entry(hass, broker_username="tvuser", broker_password="tvpass")
    device = _Device()
    await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser"},
    }, device)
    assert entry.data[CONF_BROKER_PASSWORD] == "tvpass"
    _, config = device.configs[0]
    assert (config.username, config.password) == ("tvuser", "tvpass")


async def test_reconfigure_prefix_only_keeps_saved_custom_user(hass: HomeAssistant):
    """Submitting with the section untouched (username still prefilled) keeps the login."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883, username="ha", password="ha-pass")
    entry = _reconfigure_entry(hass, broker_username="tvuser", broker_password="tvpass")
    device = _Device()
    await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: "newprefix",
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser"},
    }, device)
    assert entry.data[CONF_TOPIC_PREFIX] == "newprefix"
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"
    assert entry.data[CONF_BROKER_PASSWORD] == "tvpass"


async def test_reconfigure_new_username_needs_a_password(hass: HomeAssistant):
    entry = _reconfigure_entry(hass, broker_username="tvuser", broker_password="tvpass")
    device = _Device()
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "other"},
    }, device)
    assert result["type"] == "form"
    assert result["errors"] == {"base": "password_required"}
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"
    assert device.configs == []
    # The re-shown form keeps what was typed.
    _, suggested = _custom_user_section(result)
    assert suggested[CONF_BROKER_USERNAME] == "other"


async def test_reconfigure_password_without_username_is_rejected(hass: HomeAssistant):
    entry = _reconfigure_entry(hass)
    device = _Device()
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_PASSWORD: "tvpass"},
    }, device)
    assert result["type"] == "form"
    assert result["errors"] == {"base": "username_required"}
    assert device.configs == []


async def test_reconfigure_clearing_username_returns_to_ha_login(hass: HomeAssistant):
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883, username="ha", password="ha-pass")
    entry = _reconfigure_entry(hass, broker_username="tvuser", broker_password="tvpass")
    device = _Device()
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {},
    }, device)
    assert result["reason"] == "reconfigure_successful"
    assert CONF_BROKER_USERNAME not in entry.data
    assert CONF_BROKER_PASSWORD not in entry.data
    _, config = device.configs[0]
    assert (config.username, config.password) == ("ha", "ha-pass")


async def test_reconfigure_adb_failure_still_saves_and_warns(hass: HomeAssistant):
    from custom_components.fire2mqtt.adb_provision import ProvisionError

    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    device = _Device(provision_error=ProvisionError("adb_unreachable", "timed out"))
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
    }, device)
    assert result["type"] == "abort"
    assert result["reason"] == "reconfigure_not_provisioned"
    assert "timed out" in result["description_placeholders"]["detail"]
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"
    assert device.unsubscribed == 1
    device.reload.assert_called_once_with(entry.entry_id)


async def test_reconfigure_unexpected_adb_error_still_saves_and_warns(hass: HomeAssistant):
    """ADB can drop mid-way (after connecting) with errors that aren't ProvisionError."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    device = _Device(provision_error=TimeoutError("connection dropped"))
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
    }, device)
    assert result["type"] == "abort"
    assert result["reason"] == "reconfigure_not_provisioned"
    assert "connection dropped" in result["description_placeholders"]["detail"]
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"
    assert device.unsubscribed == 1


async def test_reconfigure_saves_the_login_before_pushing_it(hass: HomeAssistant):
    """If HA stops mid-way, the app must not hold a login HA doesn't remember."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    device = _Device()
    device.entry = entry
    await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
    }, device)
    assert device.data_at_provision[CONF_BROKER_USERNAME] == "tvuser"
    assert device.data_at_provision[CONF_BROKER_PASSWORD] == "tvpass"


async def test_reconfigure_prefix_saved_only_after_the_app_confirms_it(hass: HomeAssistant):
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    device = _Device()
    device.entry = entry
    await _reconfigure(hass, entry, {CONF_TOPIC_PREFIX: "newprefix"}, device)
    assert device.data_at_provision[CONF_TOPIC_PREFIX] == DEFAULT_TOPIC_PREFIX
    assert entry.data[CONF_TOPIC_PREFIX] == "newprefix"


@pytest.mark.parametrize(
    ("ip", "device_kwargs"),
    [
        pytest.param(None, {}, id="ip_unknown"),
        pytest.param("10.0.0.50", {"provision_error": "adb"}, id="adb_failed"),
        pytest.param("10.0.0.50", {"comes_online": False}, id="not_online"),
        pytest.param(None, {"status": {"newprefix": ""}}, id="status_cleared"),
    ],
)
async def test_reconfigure_keeps_the_old_prefix_unless_the_app_confirms_it(
    hass: HomeAssistant, ip, device_kwargs
):
    """HA learns the device's IP from what the app publishes under the prefix. Listening on a
    prefix the app never used would lose the IP, and with it Re-provision and Reconfigure."""
    from custom_components.fire2mqtt.adb_provision import ProvisionError

    if device_kwargs.get("provision_error") == "adb":
        device_kwargs = {"provision_error": ProvisionError("adb_unreachable", "timed out")}
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass, ip=ip)
    device = _Device(**device_kwargs)
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: "newprefix",
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
    }, device)
    assert result["type"] == "abort"
    assert result["reason"] == "reconfigure_prefix_not_changed"
    assert result["description_placeholders"]["detail"]
    assert entry.data[CONF_TOPIC_PREFIX] == DEFAULT_TOPIC_PREFIX
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"  # the login is saved regardless


@pytest.mark.parametrize("status", ["online", "offline"])
@pytest.mark.parametrize(
    ("ip", "error"),
    [
        pytest.param(None, None, id="wrong_prefix_at_setup"),
        pytest.param("10.0.0.50", "timed out", id="adb_off"),
    ],
)
async def test_reconfigure_saves_a_prefix_the_app_already_uses_without_adb(
    hass: HomeAssistant, ip, error, status
):
    """Someone who set the prefix in the app by hand must be able to match it here without ADB,
    including to correct a prefix that was typed wrong at setup (so no IP was ever learned)."""
    from custom_components.fire2mqtt.adb_provision import ProvisionError

    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass, ip=ip)
    device = _Device(
        provision_error=ProvisionError("adb_unreachable", error) if error else None,
        status={"home/tv": status},
    )
    result = await _reconfigure(hass, entry, {CONF_TOPIC_PREFIX: "home/tv"}, device)
    assert result["reason"] == "reconfigure_prefix_only"
    assert result["description_placeholders"]["detail"]
    assert entry.data[CONF_TOPIC_PREFIX] == "home/tv"


async def test_reconfigure_unknown_device_ip_still_saves_and_warns(hass: HomeAssistant):
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass, ip=None)  # not loaded / never reported state/device
    device = _Device()
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
    }, device)
    assert result["reason"] == "reconfigure_not_provisioned"
    assert result["description_placeholders"]["detail"]
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"
    assert device.configs == []


async def test_reconfigure_without_ha_mqtt_broker_still_saves_and_warns(hass: HomeAssistant):
    entry = _reconfigure_entry(hass)  # no HA MQTT entry to take the broker address from
    device = _Device()
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
    }, device)
    assert result["reason"] == "reconfigure_not_provisioned"
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"
    assert device.configs == []


async def test_reconfigure_with_mqtt_disabled_still_saves_and_warns(hass: HomeAssistant):
    """A disabled MQTT entry still yields broker defaults, but subscribing raises."""
    from homeassistant.exceptions import HomeAssistantError

    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    device = _Device()
    device.subscribe = AsyncMock(side_effect=HomeAssistantError("MQTT is not enabled"))
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: "newprefix",
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
    }, device)
    assert result["type"] == "abort"
    assert result["reason"] == "reconfigure_prefix_not_changed"
    assert "MQTT is not enabled" in result["description_placeholders"]["detail"]
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"
    assert device.configs == []


async def test_reconfigure_warns_when_app_does_not_come_back_online(hass: HomeAssistant):
    """Only a live ``online`` counts: the retained copy from before re-provisioning must not."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    device = _Device(comes_online=False)
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "wrong"},
    }, device)
    assert result["type"] == "abort"
    assert result["reason"] == "reconfigure_not_online"
    assert entry.data[CONF_BROKER_PASSWORD] == "wrong"  # saved; fixable by reconfiguring again
    assert len(device.configs) == 1
    assert device.unsubscribed == 1


# ── options: state detection rules override ──────────────────────────────────

async def test_options_flow_accepts_rules_override(hass: HomeAssistant, config_entry_with_options):
    from custom_components.fire2mqtt.const import CONF_STATE_DETECTION_RULES_OVERRIDE

    result = await hass.config_entries.options.async_init(
        config_entry_with_options.entry_id
    )
    result = await hass.config_entries.options.async_configure(
        result["flow_id"],
        user_input={
            CONF_ENABLED_APPS: ["netflix"],
            CONF_IDLE_TIMEOUT: 10,
            CONF_STATE_DETECTION_RULES_OVERRIDE: '{"com.netflix.ninja": [{"playing": {"media_session_state": 3}}, "idle"]}',
        },
    )
    assert result["type"] == "create_entry"
    assert result["data"][CONF_STATE_DETECTION_RULES_OVERRIDE] == {
        "com.netflix.ninja": [{"playing": {"media_session_state": 3}}, "idle"]
    }


async def test_options_flow_rejects_bad_rules_override(hass: HomeAssistant, config_entry_with_options):
    from custom_components.fire2mqtt.const import CONF_STATE_DETECTION_RULES_OVERRIDE

    result = await hass.config_entries.options.async_init(
        config_entry_with_options.entry_id
    )
    result = await hass.config_entries.options.async_configure(
        result["flow_id"],
        user_input={
            CONF_ENABLED_APPS: ["netflix"],
            CONF_IDLE_TIMEOUT: 10,
            CONF_STATE_DETECTION_RULES_OVERRIDE: '["not", "a", "mapping"]',
        },
    )
    assert result["type"] == "form"
    assert result["errors"].get(CONF_STATE_DETECTION_RULES_OVERRIDE) == "invalid_rules_override"


async def test_options_flow_empty_rules_override_omitted(hass: HomeAssistant, config_entry_with_options):
    from custom_components.fire2mqtt.const import CONF_STATE_DETECTION_RULES_OVERRIDE

    result = await hass.config_entries.options.async_init(
        config_entry_with_options.entry_id
    )
    result = await hass.config_entries.options.async_configure(
        result["flow_id"],
        user_input={CONF_ENABLED_APPS: ["netflix"], CONF_IDLE_TIMEOUT: 10},
    )
    assert result["type"] == "create_entry"
    assert CONF_STATE_DETECTION_RULES_OVERRIDE not in result["data"]
