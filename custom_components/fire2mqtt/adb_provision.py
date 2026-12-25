"""Optional ADB-based provisioning of the Fire2MQTT APK.

One-time setup that a user would otherwise do by hand: install the APK, grant the single
``WRITE_SECURE_SETTINGS`` permission, and launch the app so it self-enables its accessibility
and notification-listener access. Only this one ADB grant is needed — on modern Fire OS the app
writes the remaining secure settings itself (see the APK's ``SecureSettingsManager``).

Two things cannot be automated (Fire OS / ADB security):
  * the user must enable **ADB Debugging** once in Developer Options, and
  * accept the on-TV authorization dialog the first time the integration connects.

This module is intentionally self-contained and only imported when the user runs the provisioning
step, so a normal MQTT-only install never loads ``adb_shell``.
"""
from __future__ import annotations

import hashlib
import logging
import os
import shlex
import tempfile
from collections.abc import Callable, Mapping
from contextvars import ContextVar
from dataclasses import dataclass, field
from typing import Any

from homeassistant.core import HomeAssistant
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from homeassistant.loader import async_get_integration

from .const import (
    ADB_KEY_FILENAME,
    ADB_PORT,
    CONF_BROKER_PASSWORD,
    CONF_BROKER_USERNAME,
    DOMAIN,
    EXTRA_BROKER_HOST,
    EXTRA_BROKER_PASSWORD,
    EXTRA_BROKER_PORT,
    EXTRA_BROKER_USERNAME,
    EXTRA_DEVICE_ID,
    EXTRA_TOPIC_PREFIX,
    EXTRA_USE_TLS,
    FIRE2MQTT_LAUNCH_COMPONENT,
    FIRE2MQTT_PACKAGE,
    FIRE2MQTT_PROVISION_COMPONENT,
    GITHUB_LATEST_RELEASE_URL,
    GITHUB_RELEASE_BY_TAG_URL,
)

_LOGGER = logging.getLogger(__name__)

_REMOTE_APK_PATH = "/data/local/tmp/fire2mqtt.apk"
_WRITE_SECURE_SETTINGS = "android.permission.WRITE_SECURE_SETTINGS"

# The device is opened with a short 9s default per-read timeout (see _async_connect_device) so an
# unreachable device / ADB-off / unaccepted dialog fails fast. But `pm install` on Fire OS verifies
# + installs a multi-MB package and emits no output until it finishes (10-40s typical) — well past
# 9s — and the APK push can be slow on a busy network. Give just those slow calls their own generous
# read/transport timeout so the install doesn't spuriously time out mid-flight.
_INSTALL_TIMEOUT_S = 180.0

# The app's NotificationListenerService (see the APK manifest / SecureSettingsManager). Media
# session access hinges on this being *bound*, which needs the NotificationManagerService grant
# API — see _async_bind_notification_listener.
_NOTIFICATION_LISTENER_COMPONENT = (
    f"{FIRE2MQTT_PACKAGE}/{FIRE2MQTT_PACKAGE}.media.MediaNotificationListener"
)

# What the shell prints instead of failing when `cmd notification` doesn't exist (Fire OS 6 /
# Android 7.1) — see _async_bind_notification_listener.
_NO_CMD_NOTIFICATION_MARKERS = ("No shell command implementation", "Unknown command")

# `pm install -r` refuses to replace an app signed with a different key. This happens
# whenever the signing key changes (e.g. the old debug-signed builds → the release key).
# Recovery requires a clean uninstall + fresh install, which wipes the app's stored config.
_SIGNATURE_MISMATCH_MARKERS = ("signatures do not match", "INSTALL_FAILED_UPDATE_INCOMPATIBLE")


class ProvisionError(Exception):
    """Raised when provisioning cannot complete. ``reason`` maps to a config-flow error key."""

    def __init__(self, reason: str, detail: str = "") -> None:
        super().__init__(detail or reason)
        self.reason = reason


@dataclass
class BrokerConfig:
    """Broker settings pushed to the app at launch so the user never types them on the TV."""

    host: str
    port: int
    username: str
    password: str
    device_id: str
    topic_prefix: str
    use_tls: bool
    # Whether the login belongs to the broker at ``host``, like the one HA's MQTT integration
    # uses. Such a login is never sent without the address. False for the custom MQTT user,
    # which is meant for whatever broker the app uses.
    login_needs_address: bool = True


@dataclass
class ProvisionResult:
    installed: bool = False
    write_secure_settings: bool = False
    launched: bool = False
    notes: list[str] = field(default_factory=list)


def _build_launch_cmd(component: str, config: BrokerConfig, with_address: bool = True) -> str:
    """Build the ``am start`` command that launches the app with broker config as extras.

    Every value is ``shlex.quote``d because passwords may contain spaces or shell
    metacharacters. All extras are passed as strings (``--es``); the app parses them
    (see the APK's ProvisioningExtras). Pure + side-effect free so it's unit-testable.
    ``with_address=False`` leaves out where the broker is, and with it a login that belongs to
    that broker: the app may use another one, which must not receive it. The app keeps what it
    has for any missing extra.
    """
    extras = {
        EXTRA_TOPIC_PREFIX: config.topic_prefix,
        EXTRA_DEVICE_ID: config.device_id,
    }
    if with_address or not config.login_needs_address:
        extras = {
            EXTRA_BROKER_USERNAME: config.username,
            EXTRA_BROKER_PASSWORD: config.password,
            **extras,
        }
    if with_address:
        extras = {
            EXTRA_BROKER_HOST: config.host,
            EXTRA_BROKER_PORT: str(config.port),
            EXTRA_USE_TLS: "true" if config.use_tls else "false",
            **extras,
        }
    parts = ["am", "start", "-n", component]
    for key, value in extras.items():
        parts += ["--es", key, shlex.quote(value)]
    return " ".join(parts)


_LAUNCH_CONTEXT: ContextVar[object | None] = ContextVar("fire2mqtt_launch", default=None)


async def _async_send_launch(device, command: str) -> str:
    """Keep adb-shell's packet dumps from exposing the broker login."""
    logger = logging.getLogger("adb_shell.adb_device_async")
    launch = object()

    def outside_launch(_record: logging.LogRecord) -> bool:
        # Packet log formats may change between adb-shell versions, and an echo
        # can span reads. Suppress every record from this launch.
        return _LAUNCH_CONTEXT.get() is not launch

    # Each overlapping launch owns its filter and removes only its own instance.
    token = _LAUNCH_CONTEXT.set(launch)
    logger.addFilter(outside_launch)
    try:
        return await device.shell(command)
    finally:
        logger.removeFilter(outside_launch)
        _LAUNCH_CONTEXT.reset(token)


async def _async_launch_with_config(
    device, config: BrokerConfig, with_address: bool = True
) -> None:
    """Launch the app through its adb-only entry, handing it the broker config.

    ``am start`` reports failure only in its output, so a refused launch would otherwise pass
    as success with nothing pushed. Raises :class:`ProvisionError`.
    """
    out = await _async_send_launch(
        device, _build_launch_cmd(FIRE2MQTT_PROVISION_COMPONENT, config, with_address)
    )
    if "does not exist" in out:  # APK up to 0.9.0
        out = await _async_send_launch(
            device, _build_launch_cmd(FIRE2MQTT_LAUNCH_COMPONENT, config, with_address)
        )
    if "Permission Denial" in out or "does not exist" in out:
        # Not the raw output: it may echo the command, which carries the password.
        raise ProvisionError("launch_failed", "The device refused to start the Fire2MQTT app")


async def _async_bind_notification_listener(device) -> None:
    """Force Fire OS to (re)bind the app's NotificationListenerService.

    ``MediaSessionManager.getActiveSessions()`` — the whole basis for playback state — requires the
    listener to be actually *bound*, not merely listed in ``enabled_notification_listeners``. After
    an in-place reinstall/update Fire OS leaves the entry in place but never rebinds the freshly
    installed service, so it sits enabled-but-unbound and every ``getActiveSessions()`` throws
    "Missing permission to control media" (playback shows as stopped even while media plays).

    Nothing the app itself can reach fixes this on Fire OS: a raw ``Settings.Secure`` write (all
    WRITE_SECURE_SETTINGS allows) does not trigger a rebind, ``requestRebind()`` is a no-op for a
    never-bound listener, and ``pm`` component toggling is blocked. Only the
    NotificationManagerService grant API rebinds — which we drive here over ADB. The off→on toggle
    guarantees a real state change so the framework unbinds then rebinds even when already listed.

    Fire OS 6 (Android 7.1) has no ``cmd notification`` — the shell just prints "No shell command
    implementation." instead of failing. There the settings observer *does* rebind on a change, so
    we fall back to toggling our component out of and back into ``enabled_notification_listeners``
    (see _async_toggle_listener_setting).

    Best-effort: logged but not fatal, so a transient failure never blocks the rest of provisioning.
    """
    try:
        await device.shell(
            f"cmd notification disallow_listener {_NOTIFICATION_LISTENER_COMPONENT}"
        )
        out = await device.shell(
            f"cmd notification allow_listener {_NOTIFICATION_LISTENER_COMPONENT}"
        )
        if any(marker in (out or "") for marker in _NO_CMD_NOTIFICATION_MARKERS):
            _LOGGER.debug("Fire2MQTT: no `cmd notification` on this device; toggling the setting")
            await _async_toggle_listener_setting(device)
    except Exception as err:  # noqa: BLE001 - never let a bind nudge fail provisioning
        _LOGGER.warning("Fire2MQTT: could not bind notification listener over ADB: %s", err)


async def _async_grant_usage_access(device) -> None:
    """Grant the usage-stats appop: the app's Current App fallback where Fire OS refuses its
    accessibility service (Fire OS 6.7 allowlists them; ours never binds). It's an appop, so the
    app can't grant it itself, but the ADB shell can. Harmless where accessibility works, since
    the app only reads usage stats while the service is unbound.

    Best-effort like the listener bind: ``appops`` prints errors instead of failing, so log them.
    """
    try:
        out = await device.shell(f"appops set {FIRE2MQTT_PACKAGE} GET_USAGE_STATS allow")
        if out and out.strip():
            _LOGGER.warning("Fire2MQTT: granting usage access over ADB said: %s", out.strip())
    except Exception as err:  # noqa: BLE001 - never let this fail provisioning
        _LOGGER.warning("Fire2MQTT: could not grant usage access over ADB: %s", err)


async def _async_toggle_listener_setting(device) -> None:
    """Rebind the listener by removing then re-adding it in ``enabled_notification_listeners``.

    Only our own entry is touched — other apps' listeners are written back unchanged (never a blanket
    ``settings delete``, which would revoke every listener on the device).
    """
    key = "enabled_notification_listeners"
    current = (await device.shell(f"settings get secure {key}") or "").strip()
    others = [
        c for c in current.split(":")
        if c and c != "null" and c != _NOTIFICATION_LISTENER_COMPONENT
    ]
    if others:
        await device.shell(f"settings put secure {key} {shlex.quote(':'.join(others))}")
    else:
        # Our entry was the only one (or none was set): deleting the key removes just ours.
        await device.shell(f"settings delete secure {key}")
    enabled = ":".join([*others, _NOTIFICATION_LISTENER_COMPONENT])
    await device.shell(f"settings put secure {key} {shlex.quote(enabled)}")


async def _async_connect_device(hass: HomeAssistant, host: str, port: int):
    """Open an authenticated ADB connection, mapping failures to :class:`ProvisionError`.

    Shared by the first-time provisioning flow and the later update push. The caller owns
    closing the returned device.
    """
    # Imported lazily so the dependency is only required when ADB is actually used.
    try:
        from adb_shell.adb_device_async import AdbDeviceTcpAsync
        from adb_shell.auth.keygen import keygen
        from adb_shell.auth.sign_pythonrsa import PythonRSASigner
        from adb_shell.exceptions import DeviceAuthError, TcpTimeoutException
    except ImportError as err:  # pragma: no cover - dependency always present at runtime
        raise ProvisionError("adb_unavailable", str(err)) from err

    signer = await _async_load_signer(hass, keygen, PythonRSASigner)

    device = AdbDeviceTcpAsync(host, port, default_transport_timeout_s=9.0)
    try:
        await device.connect(rsa_keys=[signer], auth_timeout_s=12.0)
    except DeviceAuthError as err:
        raise ProvisionError("adb_auth", str(err)) from err
    except (TcpTimeoutException, OSError) as err:
        # Either ADB debugging is off, the host is wrong, or the user hasn't accepted the dialog.
        raise ProvisionError("adb_unreachable", str(err)) from err
    return device


async def _async_install_latest_apk(
    hass: HomeAssistant, device, *, fresh: bool = False
) -> None:
    """Download the latest signed APK and install it onto an open device.

    ``fresh=False`` does an in-place ``pm install -r`` (keeps app data). ``fresh=True``
    uninstalls first then installs clean — needed when the signing key changed, but it
    wipes the app's stored config, so the caller must re-grant + re-push broker config.
    A signature-mismatch failure raises ``ProvisionError("signature_mismatch")`` so callers
    can decide whether to fall back to a fresh reinstall.
    """
    # adb-shell raises TcpTimeoutException (imported lazily elsewhere) when a read outlives its
    # timeout. Even with the generous _INSTALL_TIMEOUT_S below, a genuinely stuck install should
    # surface as a clean ProvisionError rather than a raw adb-shell error the update entity can't map.
    from adb_shell.exceptions import TcpTimeoutException

    # Slow ops (push + pm install/uninstall) get the long per-read timeout; connect/probe reads
    # elsewhere keep the short 9s default so an unreachable device still fails fast.
    slow = {"transport_timeout_s": _INSTALL_TIMEOUT_S, "read_timeout_s": _INSTALL_TIMEOUT_S}
    apk = await _async_download_apk(hass)
    try:
        await device.push(apk, _REMOTE_APK_PATH, **slow)
        if fresh:
            await device.shell(f"pm uninstall {FIRE2MQTT_PACKAGE}", **slow)
            install_out = await device.shell(f"pm install -g {_REMOTE_APK_PATH}", **slow)
        else:
            install_out = await device.shell(f"pm install -r -g {_REMOTE_APK_PATH}", **slow)
        if "Success" not in install_out:
            reason = (
                "signature_mismatch"
                if any(m in install_out for m in _SIGNATURE_MISMATCH_MARKERS)
                else "install_failed"
            )
            raise ProvisionError(reason, install_out.strip())
        await device.shell(f"rm -f {_REMOTE_APK_PATH}")
    except TcpTimeoutException as err:
        raise ProvisionError("install_timeout", str(err)) from err
    finally:
        await hass.async_add_executor_job(_remove_quietly, apk)


async def async_update_apk(
    hass: HomeAssistant,
    host: str,
    port: int = ADB_PORT,
    recovery_config: "BrokerConfig | None" = None,
) -> None:
    """Reinstall the latest APK over ADB and relaunch it.

    Used by the HA update entity. Normally an in-place ``install -r`` keeps the app's
    settings, and we relaunch so the new build re-publishes ``state/device`` (with the new
    version). If the install fails because the signing key changed (``signature_mismatch``)
    and a ``recovery_config`` is supplied, fall back to a clean uninstall + fresh install,
    then re-grant WRITE_SECURE_SETTINGS and relaunch with the broker config — since the
    fresh install wipes the app's stored settings. Raises :class:`ProvisionError`.
    """
    device = await _async_connect_device(hass, host, port)
    try:
        try:
            await _async_install_latest_apk(hass, device)
            # The in-place reinstall leaves the notification listener enabled-but-unbound; rebind
            # it before relaunching so the app's MediaSessionWatcher re-registers on start.
            await _async_bind_notification_listener(device)
            await _async_grant_usage_access(device)
            await device.shell(f"am start -n {FIRE2MQTT_LAUNCH_COMPONENT}")
        except ProvisionError as err:
            if err.reason != "signature_mismatch" or recovery_config is None:
                raise
            # Signing key changed: an in-place update is impossible. Reinstall clean and
            # re-provision so the device comes back fully configured without user input.
            _LOGGER.warning(
                "Fire2MQTT: APK signing key changed; reinstalling fresh and re-provisioning"
            )
            await _async_install_latest_apk(hass, device, fresh=True)
            await device.shell(f"pm grant {FIRE2MQTT_PACKAGE} {_WRITE_SECURE_SETTINGS}")
            await _async_bind_notification_listener(device)
            await _async_grant_usage_access(device)
            await _async_launch_with_config(device, recovery_config)
    finally:
        await device.close()


async def async_provision(
    hass: HomeAssistant,
    host: str,
    config: BrokerConfig,
    port: int = ADB_PORT,
    on_launch: Callable[[], None] | None = None,
    keep_address: bool = False,
) -> ProvisionResult:
    """Install + grant + launch (with broker config) over ADB. Raises :class:`ProvisionError`.

    ``on_launch`` is called right before the config is sent: until then, the app can only be
    connected with its old settings. ``keep_address`` leaves an app that was already installed
    on the broker address, port and TLS setting it has, and on its login unless ``config`` has
    a custom one (see ``BrokerConfig.login_needs_address``).
    """
    device = await _async_connect_device(hass, host, port)

    result = ProvisionResult()
    try:
        if await _async_is_installed(device):
            result.notes.append("APK already installed")
        else:
            await _async_install_latest_apk(hass, device)
            result.installed = True

        # The one unavoidable grant. The app does the rest on launch.
        await device.shell(
            f"pm grant {FIRE2MQTT_PACKAGE} {_WRITE_SECURE_SETTINGS}"
        )
        result.write_secure_settings = await _async_has_write_secure_settings(device)
        if not result.write_secure_settings:
            # Some Fire OS builds removed WRITE_SECURE_SETTINGS entirely.
            raise ProvisionError("grant_failed", "WRITE_SECURE_SETTINGS not held after grant")

        # Bind the notification listener BEFORE launching: media-session access needs the service
        # actually bound (not just enabled in the secure setting) on Fire OS, and binding first
        # means the app's MediaSessionWatcher registers successfully on its very first start.
        await _async_bind_notification_listener(device)
        await _async_grant_usage_access(device)
        # Launch with the broker config as intent extras so the app stores it without the
        # user typing anything on the TV; this also runs SecureSettingsManager.ensureAllEnabled().
        if on_launch is not None:
            on_launch()
        await _async_launch_with_config(
            device, config, with_address=result.installed or not keep_address
        )
        result.launched = True
        return result
    finally:
        await device.close()


def saved_broker_credentials(data: Mapping[str, Any]) -> tuple[str, str] | None:
    """The dedicated broker user saved in Reconfigure, as ``(username, password)``, or None."""
    username = data.get(CONF_BROKER_USERNAME)
    if not username:
        return None
    return username, data.get(CONF_BROKER_PASSWORD, "")


async def async_recovery_broker_config(
    hass: HomeAssistant,
    device_id: str,
    topic_prefix: str,
    credentials: tuple[str, str] | None = None,
) -> "BrokerConfig | None":
    """Rebuild a :class:`BrokerConfig` from HA's MQTT integration plus the given ids.

    Lets the integration re-push broker settings over ADB (update self-heal, manual
    re-provision, reconfigure) without retyping. The broker address always comes from HA's
    MQTT integration; the login does too, unless ``credentials`` (the dedicated broker user
    saved in Reconfigure, see :func:`saved_broker_credentials`) is given. Returns ``None``
    when no MQTT broker is configured in HA.
    """
    from .config_flow import _mqtt_broker_defaults
    from .const import (
        CONF_BROKER_HOST,
        CONF_BROKER_PASSWORD,
        CONF_BROKER_PORT,
        CONF_BROKER_USERNAME,
        DEFAULT_BROKER_PORT,
    )

    defaults = await _mqtt_broker_defaults(hass)
    host = defaults.get(CONF_BROKER_HOST)
    if not host:
        return None
    port = int(defaults.get(CONF_BROKER_PORT, DEFAULT_BROKER_PORT))
    return BrokerConfig(
        host=host,
        port=port,
        username=credentials[0] if credentials else defaults.get(CONF_BROKER_USERNAME, ""),
        password=credentials[1] if credentials else defaults.get(CONF_BROKER_PASSWORD, ""),
        device_id=device_id,
        topic_prefix=topic_prefix,
        use_tls=port == 8883,
        login_needs_address=credentials is None,
    )


async def _async_load_signer(hass: HomeAssistant, keygen, signer_cls):
    """Load (or generate, once) a persistent ADB RSA key so the on-TV dialog appears only once."""
    key_path = hass.config.path(ADB_KEY_FILENAME)

    def _ensure_key() -> object:
        if not os.path.isfile(key_path):
            keygen(key_path)
        return signer_cls.FromRSAKeyPath(key_path)

    return await hass.async_add_executor_job(_ensure_key)


async def _async_is_installed(device) -> bool:
    out = await device.shell(f"pm list packages {FIRE2MQTT_PACKAGE}")
    return f"package:{FIRE2MQTT_PACKAGE}" in out


async def _async_has_write_secure_settings(device) -> bool:
    out = await device.shell(
        f"dumpsys package {FIRE2MQTT_PACKAGE} | grep {_WRITE_SECURE_SETTINGS}"
    )
    return "granted=true" in out


async def _async_fetch_release(session, url: str) -> dict | None:
    """GET a GitHub release; None when it doesn't exist (HTTP 404)."""
    try:
        async with session.get(url, headers={"Accept": "application/vnd.github+json"}) as resp:
            if resp.status == 404:
                return None
            if resp.status != 200:
                raise ProvisionError("download_failed", f"release lookup HTTP {resp.status}")
            return await resp.json()
    except ProvisionError:
        raise
    except Exception as err:  # noqa: BLE001 - network errors surface as one reason
        raise ProvisionError("download_failed", str(err)) from err


async def _async_download_apk(hass: HomeAssistant) -> str:
    """Download the .apk of the release matching this integration's version, return its path.

    Not ``/releases/latest``: that skips pre-releases, so a beta integration would push the last
    stable APK, which Android refuses as a downgrade over a beta APK.
    """
    version = (await async_get_integration(hass, DOMAIN)).version
    session = async_get_clientsession(hass)
    release = await _async_fetch_release(
        session, GITHUB_RELEASE_BY_TAG_URL.format(version=version)
    )
    if release is None:
        # An unreleased version (e.g. a dev checkout): the latest stable APK is the best match.
        _LOGGER.warning(
            "Fire2MQTT: no release tagged v%s; installing the latest release instead", version
        )
        release = await _async_fetch_release(session, GITHUB_LATEST_RELEASE_URL)
        if release is None:
            raise ProvisionError("download_failed", "release lookup HTTP 404")

    apk_asset = next(
        (
            asset
            for asset in release.get("assets", [])
            if asset.get("name", "").endswith(".apk")
        ),
        None,
    )
    if not apk_asset:
        raise ProvisionError("no_apk_asset", "latest release has no .apk asset")

    try:
        async with session.get(apk_asset["browser_download_url"]) as resp:
            if resp.status != 200:
                raise ProvisionError("download_failed", f"APK download HTTP {resp.status}")
            data = await resp.read()
    except ProvisionError:
        raise
    except Exception as err:  # noqa: BLE001
        raise ProvisionError("download_failed", str(err)) from err

    # GitHub publishes a sha256 digest per asset; verify it when present so a
    # corrupted or tampered download is never pushed to the device.
    expected_digest = apk_asset.get("digest", "")
    if expected_digest.startswith("sha256:"):
        actual = hashlib.sha256(data).hexdigest()
        if actual != expected_digest.removeprefix("sha256:"):
            raise ProvisionError(
                "download_failed",
                f"APK sha256 mismatch: expected {expected_digest}, got sha256:{actual}",
            )
    else:
        _LOGGER.warning(
            "Fire2MQTT: release asset has no sha256 digest; skipping integrity check"
        )

    def _write() -> str:
        fd, dest = tempfile.mkstemp(prefix="fire2mqtt_", suffix=".apk")
        with os.fdopen(fd, "wb") as fh:
            fh.write(data)
        return dest

    return await hass.async_add_executor_job(_write)


def _remove_quietly(path: str) -> None:
    try:
        os.remove(path)
    except OSError:
        pass
