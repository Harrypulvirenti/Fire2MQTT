"""Fire2MQTT coordinator — MQTT-driven, push-only (no polling)."""
from __future__ import annotations

import json
import logging
from dataclasses import dataclass, field
from typing import Any

from homeassistant.components import mqtt
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import device_registry as dr
from homeassistant.helpers.update_coordinator import DataUpdateCoordinator

from .const import (
    CONF_REMOTE_TOKEN,
    DOMAIN,
    TOPIC_STATE_APP,
    TOPIC_STATE_APPS,
    TOPIC_STATE_DEVICE,
    TOPIC_STATE_PLAYBACK,
    TOPIC_STATE_SCREEN,
    TOPIC_STATE_VOLUME,
    TOPIC_STATUS,
    TOPIC_CMD_LAUNCH,
    TOPIC_CMD_KEY,
    TOPIC_CMD_MEDIA,
    TOPIC_CMD_POWER,
    TOPIC_CMD_VOLUME,
)
from .mqtt_bus import MqttBus
from .network_remote import (
    FireTvNetworkRemote,
    NetworkRemoteAuthError,
    NetworkRemoteUnreachable,
    usable_host,
)
from .schema import (
    AppPayload,
    DevicePayload,
    InstalledAppsPayload,
    PlaybackPayload,
    ScreenPayload,
    VolumePayload,
)

_LOGGER = logging.getLogger(__name__)

# Android key names → Fire TV network remote actions. Only these keys can be sent over the
# network remote; anything else still goes through the APK over MQTT.
_NETWORK_REMOTE_ACTIONS = {
    "DPAD_UP": "dpad_up",
    "DPAD_DOWN": "dpad_down",
    "DPAD_LEFT": "dpad_left",
    "DPAD_RIGHT": "dpad_right",
    "DPAD_CENTER": "select",
    "HOME": "home",
    "BACK": "back",
    "MENU": "menu",
}

# Keys the app can press itself on every Fire OS version we support except 6.7 BACK; for the
# others falling back would silently do nothing on older Fire OS.
_MQTT_FALLBACK_KEYS = frozenset({"HOME", "BACK"})


@dataclass
class Fire2MqttData:
    online: bool = False
    playback: dict[str, Any] = field(default_factory=dict)
    app: dict[str, Any] = field(default_factory=dict)
    screen: dict[str, Any] = field(default_factory=dict)
    volume: dict[str, Any] = field(default_factory=dict)
    device_info: dict[str, Any] = field(default_factory=dict)
    # Packages the device reports as installed/launchable (from state/apps).
    installed_packages: set[str] = field(default_factory=set)


class Fire2MqttCoordinator(DataUpdateCoordinator[Fire2MqttData]):
    """Push-driven coordinator. Entities update immediately on MQTT message."""

    config_entry: ConfigEntry

    def __init__(
        self,
        hass: HomeAssistant,
        entry: ConfigEntry,
        topic_prefix: str,
        device_id: str,
    ) -> None:
        super().__init__(
            hass,
            _LOGGER,
            config_entry=entry,
            name=f"{DOMAIN}_{device_id}",
            update_interval=None,  # no polling — MQTT callbacks drive updates
        )
        self._prefix = topic_prefix
        self._device_id = device_id
        self._bus = MqttBus(hass, topic_prefix, device_id)
        self.data = Fire2MqttData()
        # Curated app key chosen in the launcher select, launched by the Launch button.
        self.selected_app_key: str | None = None

    @property
    def device_id(self) -> str:
        """The user-chosen device slug shared with the APK."""
        return self._device_id

    @property
    def topic_prefix(self) -> str:
        """The MQTT topic prefix shared with the APK."""
        return self._prefix

    async def async_setup(self) -> None:
        """Subscribe to all state topics. Called from async_setup_entry."""
        subscriptions = [
            (TOPIC_STATUS, self._on_status),
            (TOPIC_STATE_PLAYBACK, self._on_playback),
            (TOPIC_STATE_APP, self._on_app),
            (TOPIC_STATE_APPS, self._on_apps),
            (TOPIC_STATE_SCREEN, self._on_screen),
            (TOPIC_STATE_VOLUME, self._on_volume),
            (TOPIC_STATE_DEVICE, self._on_device_info),
        ]
        for template, handler in subscriptions:
            await self._bus.subscribe(template, handler)
        _LOGGER.debug(
            "Subscribed to %d MQTT topics for device %s",
            len(subscriptions),
            self._device_id,
        )

    async def async_teardown(self) -> None:
        """Unsubscribe from all topics. Called from async_unload_entry."""
        await self._bus.teardown()

    async def async_launch_app(self, package_or_key: str) -> None:
        await self._bus.publish(TOPIC_CMD_LAUNCH, package_or_key)

    async def async_send_key(self, key_name: str) -> None:
        """Press a key: over the network remote once paired, over MQTT otherwise."""
        action = _NETWORK_REMOTE_ACTIONS.get(key_name)
        token = self.config_entry.data.get(CONF_REMOTE_TOKEN)
        if action is None or not token:
            await self._bus.publish(TOPIC_CMD_KEY, key_name)
            return

        host = usable_host(self.data.device_info.get("ip"))
        if not host:
            await self._async_send_key_fallback(
                key_name,
                "The Fire TV has not reported its IP address yet, "
                "so the paired remote cannot be used.",
            )
            return

        remote = FireTvNetworkRemote(self.hass, host, token)
        try:
            await remote.async_send_action(action)
        except NetworkRemoteUnreachable:
            # The key was certainly not pressed, so the APK can still try.
            await self._async_send_key_fallback(
                key_name,
                "The Fire TV did not answer. Check that it is powered on and on the network.",
            )
        except NetworkRemoteAuthError:
            await self._async_send_key_fallback(
                key_name,
                "The Fire TV no longer accepts this pairing. Pair the remote again from Configure.",
            )
        # Any other NetworkRemoteError may have reached the TV: pressing it again could send the
        # key twice, so it propagates without an MQTT fallback.

    async def _async_send_key_fallback(self, key_name: str, reason: str) -> None:
        """Fall back to MQTT for the keys the app can press on its own, or raise why not."""
        if key_name in _MQTT_FALLBACK_KEYS:
            _LOGGER.warning("Falling back to MQTT for %s: %s", key_name, reason)
            await self._bus.publish(TOPIC_CMD_KEY, key_name)
            return
        raise HomeAssistantError(reason)

    async def async_media_command(self, action: str) -> None:
        await self._bus.publish(TOPIC_CMD_MEDIA, action)

    async def async_power(self, action: str) -> None:
        """Send a power command ("sleep" or "wake")."""
        await self._bus.publish(TOPIC_CMD_POWER, action)

    async def async_set_volume(self, level: int) -> None:
        await self._bus.publish(TOPIC_CMD_VOLUME, {"action": "set", "level": level})

    async def async_volume_step(self, up: bool) -> None:
        await self._bus.publish(TOPIC_CMD_VOLUME, {"action": "up" if up else "down"})

    async def async_mute_volume(self, mute: bool) -> None:
        action = "mute" if mute else "unmute"
        await self._bus.publish(TOPIC_CMD_VOLUME, {"action": action})

    # ── MQTT callbacks ────────────────────────────────────────────────────

    @callback
    def _on_status(self, msg: mqtt.ReceiveMessage) -> None:
        online = msg.payload.strip().lower() == "online"
        if self.data.online != online:
            self.data.online = online
            self.async_set_updated_data(self.data)

    @callback
    def _note_live_message(self, msg: mqtt.ReceiveMessage) -> None:
        """A live (non-retained) state message proves the device is up, even if the
        broker last delivered an LWT "offline". After a fast reboot the old session's
        LWT can fire *after* the new session's "online" (the APK reconnects under a
        new client ID), which would otherwise leave every entity unavailable while
        the device keeps publishing. Retained replays say nothing about liveness, so
        they're ignored — on HA startup they'd mask a real "offline"."""
        if not msg.retain and not self.data.online:
            _LOGGER.debug("Fire2MQTT: live state on %s, marking device online", msg.topic)
            self.data.online = True

    @callback
    def _on_playback(self, msg: mqtt.ReceiveMessage) -> None:
        parsed = self._parse_json(msg.payload)
        if parsed is None:
            return
        self._note_live_message(msg)
        self.data.playback = PlaybackPayload.from_raw(parsed, logger=_LOGGER)
        self.async_set_updated_data(self.data)

    @callback
    def _on_app(self, msg: mqtt.ReceiveMessage) -> None:
        parsed = self._parse_json(msg.payload)
        if parsed is None:
            return
        self._note_live_message(msg)
        self.data.app = AppPayload.from_raw(parsed, logger=_LOGGER)
        self.async_set_updated_data(self.data)

    @callback
    def _on_apps(self, msg: mqtt.ReceiveMessage) -> None:
        parsed = self._parse_json(msg.payload)
        if parsed is None:
            return
        self._note_live_message(msg)
        normalised = InstalledAppsPayload.from_raw(parsed, logger=_LOGGER)
        self.data.installed_packages = set(normalised["packages"])
        self.async_set_updated_data(self.data)

    @callback
    def _on_screen(self, msg: mqtt.ReceiveMessage) -> None:
        parsed = self._parse_json(msg.payload)
        if parsed is None:
            return
        self._note_live_message(msg)
        self.data.screen = ScreenPayload.from_raw(parsed, logger=_LOGGER)
        self.async_set_updated_data(self.data)

    @callback
    def _on_volume(self, msg: mqtt.ReceiveMessage) -> None:
        parsed = self._parse_json(msg.payload)
        if parsed is None:
            return
        self._note_live_message(msg)
        self.data.volume = VolumePayload.from_raw(parsed, logger=_LOGGER)
        self.async_set_updated_data(self.data)

    @callback
    def _on_device_info(self, msg: mqtt.ReceiveMessage) -> None:
        parsed = self._parse_json(msg.payload)
        if parsed is None:
            return
        self._note_live_message(msg)
        self.data.device_info = DevicePayload.from_raw(parsed, logger=_LOGGER)
        self._sync_device_registry()
        self.async_set_updated_data(self.data)

    @callback
    def _sync_device_registry(self) -> None:
        """Push model/firmware/MAC into the device registry.

        HA only reads an entity's device_info when the entity is added, but the
        state/device payload usually arrives after setup — sync it explicitly.
        """
        registry = dr.async_get(self.hass)
        device = registry.async_get_device(identifiers={(DOMAIN, self._device_id)})
        if device is None:
            return
        info = self.data.device_info
        updates: dict[str, Any] = {}
        if model := info.get("model"):
            updates["model"] = model
        if fire_os := info.get("fire_os"):
            updates["sw_version"] = fire_os
        if mac := info.get("mac"):
            updates["merge_connections"] = {(dr.CONNECTION_NETWORK_MAC, mac)}
        if updates:
            registry.async_update_device(device.id, **updates)

    @staticmethod
    def _parse_json(raw: str) -> dict | None:
        try:
            parsed = json.loads(raw)
        except (json.JSONDecodeError, TypeError):
            _LOGGER.warning("Fire2MQTT: invalid JSON payload: %.200r", raw)
            return None
        if not isinstance(parsed, dict):
            _LOGGER.warning("Fire2MQTT: payload is not a JSON object: %.200r", raw)
            return None
        return parsed
