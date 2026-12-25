"""Integration tests for Fire2MQTT remote entity."""
from __future__ import annotations

import json
import logging
from unittest.mock import AsyncMock, patch

import pytest
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError

from custom_components.fire2mqtt.const import CONF_REMOTE_TOKEN
from custom_components.fire2mqtt.network_remote import (
    NetworkRemoteAuthError,
    NetworkRemoteError,
    NetworkRemoteUnreachable,
)
from tests.conftest import TOPIC_CMD_KEY, TOPIC_DEVICE, TOPIC_STATUS

REMOTE = "remote.fire_tv_test_device_remote"
TOKEN = "tok-example"
HOST = "10.0.0.50"

# Every key the network remote knows, in the order the tests send them.
KEYS_AND_ACTIONS = [
    ("DPAD_UP", "dpad_up"),
    ("DPAD_DOWN", "dpad_down"),
    ("DPAD_LEFT", "dpad_left"),
    ("DPAD_RIGHT", "dpad_right"),
    ("DPAD_CENTER", "select"),
    ("HOME", "home"),
    ("BACK", "back"),
    ("MENU", "menu"),
]

_FAILURES = {
    "unreachable": NetworkRemoteUnreachable("The Fire TV did not answer after a wake-up call."),
    "auth": NetworkRemoteAuthError("The TV refused the request (403)."),
    # The key may have been pressed, so this one is never retried over MQTT.
    "unknown": NetworkRemoteError("No answer from the Fire TV; the request may have arrived."),
}


@pytest.fixture
def send_action():
    """Patch the network remote call the coordinator makes."""
    with patch(
        "custom_components.fire2mqtt.coordinator.FireTvNetworkRemote.async_send_action",
        new_callable=AsyncMock,
    ) as mock:
        yield mock


async def _pair(
    hass: HomeAssistant,
    setup_integration,
    mock_mqtt_subscribe,
    ip: str | None = HOST,
) -> None:
    """Save a pairing token on the entry and let the TV report its address."""
    hass.config_entries.async_update_entry(
        setup_integration,
        data={**setup_integration.data, CONF_REMOTE_TOKEN: TOKEN},
    )
    # Updating the entry reloads it, so wait for the new coordinator and its subscriptions.
    await hass.async_block_till_done()

    await mock_mqtt_subscribe.deliver(TOPIC_STATUS, "online")
    if ip is not None:
        await mock_mqtt_subscribe.deliver(
            TOPIC_DEVICE,
            json.dumps(
                {"model": "Fire TV Stick 4K", "fire_os": "7.6.9.0", "ip": ip, "schema_version": 2}
            ),
        )
    await hass.async_block_till_done()


async def _send_key(hass: HomeAssistant, command: list[str]) -> None:
    """Send one or more keys through the remote entity."""
    await hass.services.async_call(
        "remote",
        "send_command",
        {"entity_id": REMOTE, "command": command, "num_repeats": 1, "delay_secs": 0},
        blocking=True,
    )


@pytest.fixture
async def online(hass: HomeAssistant, setup_integration, mock_mqtt_subscribe):
    """A TV that reports itself online."""
    await mock_mqtt_subscribe.deliver(TOPIC_STATUS, "online")
    await hass.async_block_till_done()


async def test_remote_entity_created(hass: HomeAssistant, setup_integration):
    assert hass.states.get(REMOTE) is not None


async def test_send_home_key(hass: HomeAssistant, online, mock_mqtt_publish):
    await hass.services.async_call(
        "remote", "send_command",
        {"entity_id": REMOTE, "command": ["HOME"]},
        blocking=True,
    )
    assert (TOPIC_CMD_KEY, "HOME") in mock_mqtt_publish.published


async def test_send_multiple_keys(hass: HomeAssistant, online, mock_mqtt_publish):
    await hass.services.async_call(
        "remote", "send_command",
        {"entity_id": REMOTE, "command": ["DPAD_UP", "DPAD_CENTER"]},
        blocking=True,
    )
    assert (TOPIC_CMD_KEY, "DPAD_UP") in mock_mqtt_publish.published
    assert (TOPIC_CMD_KEY, "DPAD_CENTER") in mock_mqtt_publish.published


async def test_command_is_uppercased(hass: HomeAssistant, online, mock_mqtt_publish):
    await hass.services.async_call(
        "remote", "send_command",
        {"entity_id": REMOTE, "command": ["home"]},
        blocking=True,
    )
    assert (TOPIC_CMD_KEY, "HOME") in mock_mqtt_publish.published


async def test_remote_unavailable_when_offline(hass: HomeAssistant, setup_integration):
    assert hass.states.get(REMOTE).state == "unavailable"


async def test_remote_reflects_screen_state(hass: HomeAssistant, online, mock_mqtt_subscribe):
    import json

    from tests.conftest import TOPIC_SCREEN

    await mock_mqtt_subscribe.deliver(TOPIC_SCREEN, json.dumps({"on": True, "ts": 1}))
    await hass.async_block_till_done()
    assert hass.states.get(REMOTE).state == "on"

    await mock_mqtt_subscribe.deliver(TOPIC_SCREEN, json.dumps({"on": False, "ts": 2}))
    await hass.async_block_till_done()
    assert hass.states.get(REMOTE).state == "off"


async def test_remote_power_is_not_supported(hass: HomeAssistant, online, mock_mqtt_publish):
    from tests.conftest import TOPIC_CMD_POWER

    # Power can't be controlled from the stick — turn_on/off must raise, not silently no-op.
    for service in ("turn_on", "turn_off"):
        with pytest.raises(HomeAssistantError):
            await hass.services.async_call("remote", service, {"entity_id": REMOTE}, blocking=True)
    assert all(topic != TOPIC_CMD_POWER for topic, _ in mock_mqtt_publish.published)


async def test_send_command_num_repeats(hass: HomeAssistant, online, mock_mqtt_publish):
    await hass.services.async_call(
        "remote", "send_command",
        {"entity_id": REMOTE, "command": ["DPAD_DOWN"], "num_repeats": 3, "delay_secs": 0},
        blocking=True,
    )
    sent = [p for t, p in mock_mqtt_publish.published if t == TOPIC_CMD_KEY]
    assert sent == ["DPAD_DOWN", "DPAD_DOWN", "DPAD_DOWN"]


# ── the paired network remote ─────────────────────────────────────────────


async def test_without_token_every_key_goes_over_mqtt(
    hass: HomeAssistant, online, setup_integration, mock_mqtt_publish, send_action
):
    """Unpaired: nothing changes, and the network remote is never used."""
    for key, _action in KEYS_AND_ACTIONS:
        await _send_key(hass, [key])

    assert [(t, p) for t, p in mock_mqtt_publish.published if t == TOPIC_CMD_KEY] == [
        (TOPIC_CMD_KEY, key) for key, _action in KEYS_AND_ACTIONS
    ]
    send_action.assert_not_called()


async def test_with_token_every_key_sends_its_action(
    hass: HomeAssistant,
    setup_integration,
    mock_mqtt_subscribe,
    mock_mqtt_publish,
    send_action,
):
    """Paired with an IP: each key reaches the TV, and nothing goes over MQTT."""
    await _pair(hass, setup_integration, mock_mqtt_subscribe)

    await _send_key(hass, [key for key, _action in KEYS_AND_ACTIONS])

    assert [call.args for call in send_action.await_args_list] == [
        (action,) for _key, action in KEYS_AND_ACTIONS
    ]
    assert [topic for topic, _payload in mock_mqtt_publish.published] == []


async def test_unmapped_key_still_goes_over_mqtt(
    hass: HomeAssistant, setup_integration, mock_mqtt_subscribe, mock_mqtt_publish, send_action
):
    """A key the network remote has no action for keeps using the APK."""
    await _pair(hass, setup_integration, mock_mqtt_subscribe)

    await _send_key(hass, ["VOLUME_UP"])

    assert (TOPIC_CMD_KEY, "VOLUME_UP") in mock_mqtt_publish.published
    send_action.assert_not_called()


@pytest.mark.parametrize("key", ["HOME", "BACK"])
@pytest.mark.parametrize("failure", ["unreachable", "auth", "no_ip"])
async def test_fallback_keys_go_back_to_mqtt(
    hass: HomeAssistant,
    setup_integration,
    mock_mqtt_subscribe,
    mock_mqtt_publish,
    send_action,
    caplog,
    key: str,
    failure: str,
):
    """HOME and BACK are the keys the app can press itself, so the APK gets another try."""
    await _pair(
        hass,
        setup_integration,
        mock_mqtt_subscribe,
        ip=None if failure == "no_ip" else HOST,
    )
    if failure != "no_ip":
        send_action.side_effect = _FAILURES[failure]

    with caplog.at_level(logging.WARNING, logger="custom_components.fire2mqtt.coordinator"):
        await _send_key(hass, [key])

    assert (TOPIC_CMD_KEY, key) in mock_mqtt_publish.published
    if failure != "no_ip":
        send_action.assert_called_once()


@pytest.mark.parametrize("key", ["DPAD_UP", "DPAD_CENTER", "MENU"])
@pytest.mark.parametrize("failure", ["unreachable", "auth", "no_ip"])
async def test_other_keys_raise_instead_of_falling_back(
    hass: HomeAssistant,
    setup_integration,
    mock_mqtt_subscribe,
    mock_mqtt_publish,
    send_action,
    key: str,
    failure: str,
):
    """The other keys would silently do nothing over MQTT on older Fire OS, so they raise."""
    await _pair(
        hass,
        setup_integration,
        mock_mqtt_subscribe,
        ip=None if failure == "no_ip" else HOST,
    )
    if failure != "no_ip":
        send_action.side_effect = _FAILURES[failure]

    with pytest.raises(HomeAssistantError):
        await _send_key(hass, [key])

    assert [topic for topic, _payload in mock_mqtt_publish.published] == []


@pytest.mark.parametrize("key", ["HOME", "DPAD_UP"])
async def test_unknown_error_is_not_retried_over_mqtt(
    hass: HomeAssistant,
    setup_integration,
    mock_mqtt_subscribe,
    mock_mqtt_publish,
    send_action,
    key: str,
):
    """A request that may have arrived is never sent a second time, over any path."""
    await _pair(hass, setup_integration, mock_mqtt_subscribe)
    send_action.side_effect = _FAILURES["unknown"]

    with pytest.raises(HomeAssistantError):
        await _send_key(hass, [key])

    send_action.assert_called_once()
    assert [topic for topic, _payload in mock_mqtt_publish.published] == []


@pytest.mark.parametrize("failure", ["unreachable", "auth", "unknown"])
async def test_token_never_reaches_the_log_or_the_message(
    hass: HomeAssistant,
    setup_integration,
    mock_mqtt_subscribe,
    send_action,
    caplog,
    failure: str,
):
    """The pairing key must not leak into a warning or an error message."""
    await _pair(hass, setup_integration, mock_mqtt_subscribe)
    send_action.side_effect = _FAILURES[failure]

    with caplog.at_level(logging.DEBUG):
        with pytest.raises(HomeAssistantError) as err:
            await _send_key(hass, ["DPAD_UP"])
        if failure == "unknown":
            with pytest.raises(HomeAssistantError):
                await _send_key(hass, ["HOME"])
        else:
            # HOME falls back to the APK, which only has to log a warning.
            await _send_key(hass, ["HOME"])

    assert TOKEN not in caplog.text
    assert TOKEN not in str(err.value)


async def test_unknown_ip_goes_back_to_the_app(
    hass: HomeAssistant,
    setup_integration,
    mock_mqtt_subscribe,
    mock_mqtt_publish,
    send_action,
):
    """The app reports "unknown" when it has no address; that name must never get the key."""
    await _pair(hass, setup_integration, mock_mqtt_subscribe, ip="unknown")

    with pytest.raises(HomeAssistantError):
        await _send_key(hass, ["DPAD_UP"])
    await _send_key(hass, ["HOME"])

    send_action.assert_not_called()
    assert (TOPIC_CMD_KEY, "HOME") in mock_mqtt_publish.published
