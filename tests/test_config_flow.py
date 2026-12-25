"""Tests for the Fire2MQTT config flow and options flow."""
from __future__ import annotations

import asyncio
import json
from contextlib import contextmanager
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, patch

import pytest
import voluptuous as vol
from homeassistant.core import HomeAssistant
from multidict import CIMultiDict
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
    CONF_REMOTE_TOKEN,
    CONF_TOPIC_PREFIX,
    CONF_USE_TLS,
    DEFAULT_IDLE_TIMEOUT,
    DEFAULT_TOPIC_PREFIX,
    DOMAIN,
)
from custom_components.fire2mqtt.data.apps import CURATED_APPS
from custom_components.fire2mqtt.network_remote import (
    NetworkRemoteAuthError,
    NetworkRemoteError,
    NetworkRemoteUnreachable,
)
from tests.conftest import TOPIC_DEVICE, TOPIC_STATUS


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
    result = await hass.config_entries.options.async_configure(
        result["flow_id"], user_input={"next_step_id": "settings"}
    )
    assert result["type"] == "form"
    assert result["step_id"] == "settings"


async def test_options_flow_saves_selection(hass: HomeAssistant, config_entry_with_options):
    result = await hass.config_entries.options.async_init(
        config_entry_with_options.entry_id
    )
    result = await hass.config_entries.options.async_configure(
        result["flow_id"], user_input={"next_step_id": "settings"}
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


# ── pairing the network remote (options flow) ───────────────────────────────

PAIR_TOKEN = "tok-example"
PIN = "1234-5678"
TV_HOST = "10.0.0.50"

_PAIR_ERRORS = [
    pytest.param(
        NetworkRemoteUnreachable("The Fire TV did not answer after a wake-up call."),
        "cannot_connect",
        id="unreachable",
    ),
    pytest.param(
        NetworkRemoteError("No answer from the Fire TV; the request may have arrived."),
        "remote_error",
        id="remote_error",
    ),
]

_PIN_ERRORS = _PAIR_ERRORS + [
    pytest.param(
        NetworkRemoteAuthError("The TV refused the request (403)."), "invalid_pin", id="auth"
    ),
]


def _pairing_entry(hass: HomeAssistant, **data) -> MockConfigEntry:
    """An entry that looks loaded: the device has reported its address, as pairing needs."""
    entry = MockConfigEntry(
        domain=DOMAIN,
        data={CONF_DEVICE_ID: "living_room", CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX, **data},
        options={CONF_ENABLED_APPS: ["netflix"], CONF_IDLE_TIMEOUT: 5},
    )
    entry.add_to_hass(hass)
    entry.runtime_data = SimpleNamespace(
        coordinator=SimpleNamespace(data=SimpleNamespace(device_info={"ip": TV_HOST}))
    )
    return entry


@contextmanager
def _remote(request_pin=None, verify_pin=None):
    """Stand in for the TV during pairing; yields the two mocks.

    ``request_pin``/``verify_pin`` are what the calls return, raise or work through, so a
    failure can be followed by a success in the same test.
    """
    request = AsyncMock(side_effect=request_pin)
    verify = AsyncMock(side_effect=verify_pin if verify_pin is not None else [PAIR_TOKEN])
    with patch(
        "custom_components.fire2mqtt.config_flow.FireTvNetworkRemote.async_request_pin", request
    ), patch(
        "custom_components.fire2mqtt.config_flow.FireTvNetworkRemote.async_verify_pin", verify
    ):
        yield request, verify


async def _options_step(hass: HomeAssistant, entry: MockConfigEntry, step: str):
    """Open the options flow and pick one of its menu entries."""
    result = await hass.config_entries.options.async_init(entry.entry_id)
    assert result["type"] == "menu"
    return await hass.config_entries.options.async_configure(
        result["flow_id"], user_input={"next_step_id": step}
    )


async def test_options_menu_without_a_token(hass: HomeAssistant):
    """Nothing is paired yet, so there is nothing to unpair."""
    entry = _pairing_entry(hass)
    result = await hass.config_entries.options.async_init(entry.entry_id)
    assert result["type"] == "menu"
    assert result["step_id"] == "init"
    assert set(result["menu_options"]) == {"settings", "pair_remote"}


async def test_options_menu_with_a_token(hass: HomeAssistant):
    """A paired entry can also forget the pairing key."""
    entry = _pairing_entry(hass, **{CONF_REMOTE_TOKEN: PAIR_TOKEN})
    result = await hass.config_entries.options.async_init(entry.entry_id)
    assert set(result["menu_options"]) == {"settings", "pair_remote", "unpair_remote"}


async def test_pairing_saves_the_token(hass: HomeAssistant):
    """The PIN becomes the pairing key in the entry data; options are untouched."""
    entry = _pairing_entry(hass)
    options = dict(entry.options)
    with _remote() as (request, verify):
        result = await _options_step(hass, entry, "pair_remote")
        assert result["step_id"] == "pair_remote"
        request.assert_not_called()

        result = await hass.config_entries.options.async_configure(result["flow_id"], user_input={})
        assert result["step_id"] == "pair_pin"
        request.assert_called_once_with()

        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={"pin": PIN}
        )

    assert result["type"] == "abort"
    assert result["reason"] == "remote_paired"
    assert entry.data[CONF_REMOTE_TOKEN] == PAIR_TOKEN
    assert entry.data[CONF_DEVICE_ID] == "living_room"
    assert entry.data[CONF_TOPIC_PREFIX] == DEFAULT_TOPIC_PREFIX
    assert entry.options == options
    verify.assert_called_once_with(PIN)


async def test_pairing_strips_the_pin(hass: HomeAssistant):
    """A PIN pasted with spaces still works."""
    entry = _pairing_entry(hass)
    with _remote() as (_request, verify):
        flow_id = (await hass.config_entries.options.async_init(entry.entry_id))["flow_id"]
        result = await hass.config_entries.options.async_configure(
            flow_id, user_input={"next_step_id": "pair_remote"}
        )
        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={}
        )
        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={"pin": f"  {PIN} \n"}
        )
    assert result["reason"] == "remote_paired"
    verify.assert_called_once_with(PIN)


@pytest.mark.parametrize("error,expected", _PAIR_ERRORS)
async def test_pair_remote_error_reshows_the_form(hass: HomeAssistant, error, expected):
    """A TV that didn't answer keeps the user on the same form, and a retry works."""
    entry = _pairing_entry(hass)
    with _remote(request_pin=[error, None]):
        flow_id = (await hass.config_entries.options.async_init(entry.entry_id))["flow_id"]
        result = await hass.config_entries.options.async_configure(
            flow_id, user_input={"next_step_id": "pair_remote"}
        )
        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={}
        )
        assert result["type"] == "form"
        assert result["step_id"] == "pair_remote"
        assert result["errors"] == {"base": expected}

        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={}
        )
    assert result["step_id"] == "pair_pin"


@pytest.mark.parametrize("error,expected", _PIN_ERRORS)
async def test_pair_pin_error_reshows_the_form(hass: HomeAssistant, error, expected):
    """A rejected PIN keeps the form open, and the next PIN can still pair."""
    entry = _pairing_entry(hass)
    with _remote(request_pin=[None], verify_pin=[error, PAIR_TOKEN]):
        flow_id = (await hass.config_entries.options.async_init(entry.entry_id))["flow_id"]
        result = await hass.config_entries.options.async_configure(
            flow_id, user_input={"next_step_id": "pair_remote"}
        )
        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={}
        )
        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={"pin": PIN}
        )
        assert result["type"] == "form"
        assert result["step_id"] == "pair_pin"
        assert result["errors"] == {"base": expected}

        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={"pin": PIN}
        )
    assert result["reason"] == "remote_paired"
    assert entry.data[CONF_REMOTE_TOKEN] == PAIR_TOKEN


async def test_pairing_without_an_ip_never_contacts_the_tv(hass: HomeAssistant):
    """No address means no request; the form only explains what to check."""
    entry = _pairing_entry(hass)
    entry.runtime_data.coordinator.data.device_info = {}
    with _remote() as (request, verify):
        flow_id = (await hass.config_entries.options.async_init(entry.entry_id))["flow_id"]
        result = await hass.config_entries.options.async_configure(
            flow_id, user_input={"next_step_id": "pair_remote"}
        )
        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={}
        )
    assert result["step_id"] == "pair_remote"
    assert result["errors"] == {"base": "no_ip"}
    request.assert_not_called()
    verify.assert_not_called()


async def test_pairing_with_an_unusable_ip_never_contacts_the_tv(hass: HomeAssistant):
    """The app reports "unknown" when it has no address, and that is not a machine to pair with."""
    entry = _pairing_entry(hass)
    entry.runtime_data.coordinator.data.device_info = {"ip": "unknown"}
    with _remote() as (request, verify):
        flow_id = (await hass.config_entries.options.async_init(entry.entry_id))["flow_id"]
        result = await hass.config_entries.options.async_configure(
            flow_id, user_input={"next_step_id": "pair_remote"}
        )
        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={}
        )
    assert result["step_id"] == "pair_remote"
    assert result["errors"] == {"base": "no_ip"}
    request.assert_not_called()
    verify.assert_not_called()


async def test_pairing_a_loaded_entry_then_sends_with_the_new_token(
    hass: HomeAssistant,
    setup_integration,
    mock_mqtt_subscribe,
    aioclient_mock: Any,
):
    """Pairing a real entry saves the token, reloads the entry, and the next key uses it."""
    device = json.dumps(
        {"model": "Fire TV Stick 4K", "fire_os": "7.6.9.0", "ip": TV_HOST, "schema_version": 2}
    )
    control_url = f"https://{TV_HOST}:8080/v1/FireTV"
    aioclient_mock.post(control_url, status=200, json={})

    await mock_mqtt_subscribe.deliver(TOPIC_STATUS, "online")
    await mock_mqtt_subscribe.deliver(TOPIC_DEVICE, device)
    await hass.async_block_till_done()

    with _remote():
        flow_id = (await hass.config_entries.options.async_init(setup_integration.entry_id))["flow_id"]
        result = await hass.config_entries.options.async_configure(
            flow_id, user_input={"next_step_id": "pair_remote"}
        )
        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={}
        )
        result = await hass.config_entries.options.async_configure(
            result["flow_id"], user_input={"pin": PIN}
        )

    assert result["reason"] == "remote_paired"
    assert setup_integration.data[CONF_REMOTE_TOKEN] == PAIR_TOKEN
    await hass.async_block_till_done()

    # The reloaded coordinator hears the app's retained device message again.
    await mock_mqtt_subscribe.deliver(TOPIC_STATUS, "online")
    await mock_mqtt_subscribe.deliver(TOPIC_DEVICE, device)
    await hass.async_block_till_done()

    await hass.services.async_call(
        "remote",
        "send_command",
        {"entity_id": "remote.fire_tv_test_device_remote", "command": ["DPAD_UP"]},
        blocking=True,
    )

    method, url, _data, headers = aioclient_mock.mock_calls[0]
    assert method == "POST"
    assert str(url) == f"{control_url}?action=dpad_up"
    assert CIMultiDict(headers)["X-Client-Token"] == PAIR_TOKEN


async def test_unpairing_removes_only_the_token(hass: HomeAssistant):
    """Forgetting the key leaves the rest of the entry alone."""
    entry = _pairing_entry(hass, **{CONF_REMOTE_TOKEN: PAIR_TOKEN})
    flow_id = (await hass.config_entries.options.async_init(entry.entry_id))["flow_id"]
    result = await hass.config_entries.options.async_configure(
        flow_id, user_input={"next_step_id": "unpair_remote"}
    )
    assert result["step_id"] == "unpair_remote"
    result = await hass.config_entries.options.async_configure(result["flow_id"], user_input={})
    assert result["type"] == "abort"
    assert result["reason"] == "remote_unpaired"
    assert CONF_REMOTE_TOKEN not in entry.data
    assert entry.data == {
        CONF_DEVICE_ID: "living_room",
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
    }
    assert entry.options == {CONF_ENABLED_APPS: ["netflix"], CONF_IDLE_TIMEOUT: 5}


async def test_reconfigure_keeps_the_pairing_token(hass: HomeAssistant):
    """Reconfigure saves the entry data, so it must not drop the pairing key."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass, **{CONF_REMOTE_TOKEN: PAIR_TOKEN})
    device = _Device()
    result = await _reconfigure(hass, entry, {CONF_TOPIC_PREFIX: "newprefix"}, device)
    assert result["reason"] == "reconfigure_successful"
    assert entry.data[CONF_REMOTE_TOKEN] == PAIR_TOKEN
    assert entry.data[CONF_TOPIC_PREFIX] == "newprefix"


def test_strings_match_the_translation():
    """strings.json and translations/en.json carry the same strings."""
    import json
    from pathlib import Path

    component = Path(__file__).resolve().parent.parent / "custom_components" / "fire2mqtt"
    assert json.loads((component / "strings.json").read_text()) == json.loads(
        (component / "translations" / "en.json").read_text()
    )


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
    live ``online`` once provisioned, unless ``comes_online`` is False). ``online_early``
    sends a live ``online`` before the config is pushed (the app reconnecting with its old
    login); ``drops_after_launch`` loses ADB right after the push; ``after_online`` lists the
    statuses that follow the first ``online``."""

    def __init__(
        self,
        comes_online: bool = True,
        provision_error=None,
        status=None,
        online_early: bool = False,
        drops_after_launch: bool = False,
        after_online: tuple[str, ...] = (),
    ) -> None:
        self.after_online = after_online
        self.online_early = online_early
        self.drops_after_launch = drops_after_launch
        # Retained status the broker holds, per topic prefix.
        self.status = status if status is not None else {DEFAULT_TOPIC_PREFIX: "online"}
        self.comes_online = comes_online
        self.provision_error = provision_error
        self.callbacks: dict[str, list] = {}
        self.configs: list = []
        self.unsubscribed = 0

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

    def _publish(self, config, payload="online"):
        topic = f"{config.topic_prefix}/{config.device_id}/status"
        for cb in self.callbacks.get(topic, []):
            cb(self._msg(topic, payload, retain=False))

    async def provision(self, hass, host, config, port, on_launch=None, keep_address=False):
        from custom_components.fire2mqtt.adb_provision import ProvisionResult, _build_launch_cmd

        if self.provision_error is not None:
            raise self.provision_error
        if self.online_early:
            self._publish(config)
        if on_launch is not None:
            on_launch()
        self.configs.append((host, config))
        self.keep_address = keep_address
        # What an installed app would be sent.
        self.launch = _build_launch_cmd("app", config, with_address=not keep_address)
        if self.comes_online:
            self._publish(config)
            for n, payload in enumerate(self.after_online, start=1):
                hass.loop.call_later(0.01 * n, self._publish, config, payload)
        if self.drops_after_launch:
            raise ConnectionResetError("ADB connection lost")
        return ProvisionResult(launched=True)

    @contextmanager
    def patched(self):
        with (
            patch("homeassistant.components.mqtt.async_subscribe", side_effect=self.subscribe),
            patch(
                "custom_components.fire2mqtt.adb_provision.async_provision",
                side_effect=self.provision,
            ),
            patch("custom_components.fire2mqtt.config_flow._RECONFIGURE_ONLINE_TIMEOUT", 0.15),
            patch(
                "custom_components.fire2mqtt.config_flow._RECONFIGURE_SETTLE", 0.05, create=True
            ),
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
    assert device.keep_address  # the app may reach the broker on another address than HA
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


async def test_reconfigure_without_custom_user_saves_no_login(hass: HomeAssistant):
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883, username="ha", password="ha-pass")
    entry = _reconfigure_entry(hass)
    device = _Device()
    await _reconfigure(hass, entry, {CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX}, device)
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


@pytest.mark.parametrize(
    ("saved", "custom", "sent", "kept"),
    [
        # Only the prefix changes: the app may use another broker, so HA's login stays home.
        pytest.param({}, None, "", "ha-pass 192.168.1.50 broker_username", id="prefix_only"),
        pytest.param({}, {}, "", "ha-pass 192.168.1.50 broker_username", id="empty_section"),
        # The custom user is meant for the app's own broker, wherever that is.
        pytest.param(
            {}, {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
            "tvuser tvpass", "ha-pass 192.168.1.50", id="custom_user_set",
        ),
        pytest.param(
            {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"}, None,
            "tvuser tvpass", "ha-pass 192.168.1.50", id="custom_user_kept",
        ),
        # Back to HA's login: only together with HA's broker address.
        pytest.param(
            {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"}, {},
            "ha-pass 192.168.1.50", "tvuser tvpass", id="custom_user_cleared",
        ),
    ],
)
async def test_reconfigure_sends_ha_login_only_with_ha_broker_address(
    hass: HomeAssistant, saved, custom, sent, kept
):
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883, username="ha", password="ha-pass")
    entry = _reconfigure_entry(hass, **saved)
    device = _Device()
    user_input = {CONF_TOPIC_PREFIX: "newprefix"}
    if custom is not None:
        user_input[CONF_CUSTOM_MQTT_USER] = custom
    result = await _reconfigure(hass, entry, user_input, device)
    assert result["reason"] == "reconfigure_successful"
    assert "newprefix" in device.launch
    for value in sent.split():
        assert value in device.launch
    for value in kept.split():
        assert value not in device.launch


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


async def test_reconfigure_saves_login_and_prefix_together(hass: HomeAssistant):
    """Each save of a loaded entry reloads it, so both changes must go in one save."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    saves = []

    async def _listener(hass, entry):
        saves.append(dict(entry.data))

    entry.add_update_listener(_listener)
    await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: "newprefix",
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
    }, _Device())
    await hass.async_block_till_done()
    assert [(d[CONF_TOPIC_PREFIX], d[CONF_BROKER_USERNAME]) for d in saves] == [
        ("newprefix", "tvuser")
    ]


async def test_reconfigure_saves_the_login_when_interrupted(hass: HomeAssistant):
    """The app may already hold the new login when the flow is cancelled (HA shutting down)."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    with pytest.raises(asyncio.CancelledError):
        await _reconfigure(hass, entry, {
            CONF_TOPIC_PREFIX: "newprefix",
            CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
        }, _Device(provision_error=asyncio.CancelledError()))
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"
    assert entry.data[CONF_BROKER_PASSWORD] == "tvpass"
    assert entry.data[CONF_TOPIC_PREFIX] == DEFAULT_TOPIC_PREFIX


async def test_reconfigure_ignores_online_from_before_the_push(hass: HomeAssistant):
    """The app reconnecting with its old login while ADB still works proves nothing."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "wrong"},
    }, _Device(online_early=True, comes_online=False))
    assert result["reason"] == "reconfigure_not_online"


@pytest.mark.parametrize(
    ("after_online", "reason"),
    [
        (("offline",), "reconfigure_not_online"),  # the new login is refused
        (("offline", "online"), "reconfigure_successful"),
    ],
)
async def test_reconfigure_ignores_an_online_that_does_not_last(
    hass: HomeAssistant, after_online, reason
):
    """Launching a killed app can restart its service with the old login first. Applying the
    new settings then takes it offline again."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    result = await _reconfigure(hass, entry, {
        CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX,
        CONF_CUSTOM_MQTT_USER: {CONF_BROKER_USERNAME: "tvuser", CONF_BROKER_PASSWORD: "tvpass"},
    }, _Device(after_online=after_online))
    assert result["reason"] == reason


@pytest.mark.parametrize("comes_online", [True, False])
async def test_reconfigure_waits_for_the_app_when_adb_drops_after_the_push(
    hass: HomeAssistant, comes_online
):
    """The settings were sent, so whether the app comes online decides, not ADB."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    result = await _reconfigure(
        hass, entry, {CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX},
        _Device(drops_after_launch=True, comes_online=comes_online),
    )
    assert result["reason"] == (
        "reconfigure_successful" if comes_online else "reconfigure_not_online"
    )


async def test_reconfigure_prefix_sent_but_not_confirmed(hass: HomeAssistant):
    """The app stores the prefix at once, so HA must say they may differ. Saving it again
    then succeeds."""
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass)
    result = await _reconfigure(
        hass, entry, {CONF_TOPIC_PREFIX: "newprefix"}, _Device(comes_online=False)
    )
    assert result["reason"] == "reconfigure_prefix_not_confirmed"
    assert entry.data[CONF_TOPIC_PREFIX] == DEFAULT_TOPIC_PREFIX

    result = await _reconfigure(hass, entry, {CONF_TOPIC_PREFIX: "newprefix"}, _Device())
    assert result["reason"] == "reconfigure_successful"
    assert entry.data[CONF_TOPIC_PREFIX] == "newprefix"


async def test_reconfigure_without_the_section_keeps_the_saved_login(hass: HomeAssistant):
    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass, broker_username="tvuser", broker_password="tvpass")
    device = _Device()
    await _reconfigure(hass, entry, {CONF_TOPIC_PREFIX: DEFAULT_TOPIC_PREFIX}, device)
    assert entry.data[CONF_BROKER_USERNAME] == "tvuser"
    assert entry.data[CONF_BROKER_PASSWORD] == "tvpass"
    assert device.configs[0][1].username == "tvuser"


@pytest.mark.parametrize(
    ("ip", "device_kwargs"),
    [
        pytest.param(None, {}, id="ip_unknown"),
        pytest.param("10.0.0.50", {"provision_error": "adb"}, id="adb_failed"),
        pytest.param(None, {"status": {"newprefix": ""}}, id="status_cleared"),
        # Left behind by an app that has since moved on, so no proof that it uses the prefix.
        pytest.param(None, {"status": {"newprefix": "offline"}}, id="status_offline"),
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


@pytest.mark.parametrize(
    ("ip", "error"),
    [
        pytest.param(None, None, id="wrong_prefix_at_setup"),
        pytest.param("10.0.0.50", "timed out", id="adb_off"),
    ],
)
async def test_reconfigure_saves_a_prefix_the_app_already_uses_without_adb(
    hass: HomeAssistant, ip, error
):
    """Someone who set the prefix in the app by hand must be able to match it here without ADB,
    including to correct a prefix that was typed wrong at setup (so no IP was ever learned)."""
    from custom_components.fire2mqtt.adb_provision import ProvisionError

    _add_mqtt_entry(hass, broker="192.168.1.50", port=1883)
    entry = _reconfigure_entry(hass, ip=ip)
    device = _Device(
        provision_error=ProvisionError("adb_unreachable", error) if error else None,
        status={"home/tv": "online"},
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
        result["flow_id"], user_input={"next_step_id": "settings"}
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
        result["flow_id"], user_input={"next_step_id": "settings"}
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
        result["flow_id"], user_input={"next_step_id": "settings"}
    )
    result = await hass.config_entries.options.async_configure(
        result["flow_id"],
        user_input={CONF_ENABLED_APPS: ["netflix"], CONF_IDLE_TIMEOUT: 10},
    )
    assert result["type"] == "create_entry"
    assert CONF_STATE_DETECTION_RULES_OVERRIDE not in result["data"]
