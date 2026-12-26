<p align="center">
  <img src="custom_components/fire2mqtt/brand/icon.png" alt="Fire2MQTT" width="80">
</p>

<h1 align="center">Fire2MQTT</h1>

<p align="center"><strong>Real-time Fire TV and Google TV for Home Assistant, via MQTT.</strong></p>

<p align="center">
  No more polling ADB every 5 seconds. A sideloaded APK on your TV device publishes
  state changes via MQTT the moment they happen; a Home Assistant integration
  subscribes and exposes proper entities. The integration can also install and update
  the APK for you over ADB, so on Fire TV setup is a single config flow.
</p>

<p align="center">
  <a href="https://github.com/Harrypulvirenti/Fire2MQTT/actions/workflows/ci.yml">
    <img src="https://github.com/Harrypulvirenti/Fire2MQTT/actions/workflows/ci.yml/badge.svg" alt="CI">
  </a>
  <a href="https://github.com/Harrypulvirenti/Fire2MQTT/releases">
    <img src="https://img.shields.io/github/v/release/Harrypulvirenti/Fire2MQTT" alt="GitHub Release">
  </a>
  <a href="https://github.com/hacs/integration">
    <img src="https://img.shields.io/badge/HACS-Custom-41BDF5.svg" alt="HACS">
  </a>
  <a href="https://www.home-assistant.io/">
    <img src="https://img.shields.io/badge/Home%20Assistant-%E2%89%A52024.12-blue" alt="HA min version">
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-yellow.svg" alt="License: MIT">
  </a>
</p>

> **Early-stage project, help wanted.** Fire2MQTT works well on the devices it's been
> tested on, but it hasn't been exercised across the full range of Fire TV and Google TV models, OS
> versions, and app builds yet. Some curated app rules, ADB provisioning paths, and
> recovery flows are lightly tested. If you hit a bug, an app that doesn't detect state
> correctly, or a device that behaves differently, please [open an
> issue](https://github.com/Harrypulvirenti/Fire2MQTT/issues) or a PR. Testing on more
> devices and contributions are very welcome.

---

## Supported devices

| | Fire TV | Google TV |
|---|---|---|
| Status | Supported (Fire OS 6 and newer) | Supported, with limits |
| Tested on | Several Fire TV Sticks | Google TV Streamer, Chromecast with Google TV 4K |
| Current app, titles, playback state | Yes | Yes. On slower devices, see [App detection](#app-detection-on-the-tv-apk-setting) |
| Launching apps, play, pause, stop | Yes | Yes |
| Home and arrow keys | Home works. Arrows and OK need [remote pairing](#pairing-the-fire-tv-remote) on Fire OS 8 and older | Yes, through the app |
| Automatic install and updates over ADB | Yes | Only after `adb tcpip 5555`, again after every reboot |

Other Android TV devices may work, but nobody has reported testing one yet. Some apps behave differently from others: Jellyfin on Google TV, for example, ignores play and pause commands.

---

## Architecture

```
Fire TV Stick (APK)                MQTT broker               Home Assistant
─────────────────────              ──────────                ──────────────
MediaSessionManager  ┐
AudioPlaybackWatcher ┘─ state/playback ──────────────────▶  media_player
AccessibilityService ──  state/app ─────────────────────▶   sensor: current_app
AudioManager         ──  state/volume ──────────────────▶   sensor: volume
ScreenReceiver       ──  state/screen ──────────────────▶   binary_sensor: screen
InstalledAppsProvider──  state/apps ────────────────────▶   media_player: source_list
                         state/device ──────────────────▶   update entity
                     ◀── cmd/launch ──────────────────────  select + button: launch
                     ◀── cmd/key ─────────────────────────  remote
                     ◀── cmd/media ───────────────────────  media_player services
                     ◀── cmd/volume ──────────────────────  media_player volume
                     ◀── cmd/power ───────────────────────  media_player on/off
```

State is **push-only**: the HA integration never polls. Changes arrive in <100ms.

`AudioPlaybackWatcher` catches apps (e.g. F1 TV) that publish audio playback without
a MediaSession, so they still appear as "playing" in HA.

---

## Screenshots

### Fire TV Stick app

![Fire2MQTT app running on a Fire TV Stick](docs/images/tv-app.png)

*Screenshot of the Fire2MQTT service app running on your Fire TV Stick.*

---

## What you get

### Entities per device

| Entity | Type | Description |
|--------|------|-------------|
| `media_player.<device>` | Media Player | Playback state (playing/paused/idle/off), title, position, source select, volume, turn on/off |
| `select.<device>_app_launcher` | Select | Choose which curated app to launch (populated from installed apps on your stick) |
| `button.<device>_launch_app` | Button | Launch the app selected above |
| `remote.<device>` | Remote | Key events: HOME, BACK, MENU, DPAD_UP/DOWN/LEFT/RIGHT/CENTER, MEDIA_*, VOLUME_*, MUTE; state mirrors the screen. Arrows and OK need [remote pairing](#pairing-the-fire-tv-remote) on Fire OS 8 and older |
| `binary_sensor.<device>_playing` | Binary Sensor (running) | True while actively playing |
| `binary_sensor.<device>_screen` | Binary Sensor (power) | Screen on/off |
| `binary_sensor.<device>_connectivity` | Binary Sensor (connectivity) | APK online/offline; always available even when device is offline |
| `sensor.<device>_current_app` | Sensor | Foreground app friendly name |
| `sensor.<device>_current_app_package` | Sensor | Foreground app package name (diagnostic, disabled by default) |
| `sensor.<device>_media_title` | Sensor | Now-playing title |
| `sensor.<device>_media_artist` | Sensor | Now-playing artist |
| `sensor.<device>_volume_level` | Sensor | Volume 0–100% |
| `sensor.<device>_ip_address` | Sensor | Device IP address (diagnostic, disabled by default) |
| `update.<device>_app` | Update | APK version; installs updates over ADB; self-heals signing-key changes |
| `button.<device>_reprovision` | Button (config) | Re-push broker config over ADB; recovery path after factory reset or clean reinstall; always available |

One config entry per Fire Stick. Each gets its own device, all entities above,
and its own MQTT topic namespace (`<prefix>/<device_id>/…`), so multiple sticks
coexist cleanly on one broker.

### Curated app state detection (schema v2)

Out of the box, correct `playing` / `paused` / `idle` states for 19 apps, each with a friendly
name, icon, and an entry in the app-launcher source list:

**Streaming:** Crunchyroll · Netflix · Prime Video · F1 TV · YouTube · Disney+ · Twitch · Max (HBO) · Apple TV · Nuvio · Mediaset Infinity · RaiPlay

**Self-hosted:** Jellyfin · Plex · Emby · Kodi · Wholphin · Dream Player

**Music:** Spotify

The `source_list` on your `media_player` entity is populated dynamically from whichever
of the above apps are actually installed on your stick, so source select only shows
what's there.

**Any other app** — installed but not in the list above — still gets a best-effort
`playing`/`paused`/`idle` state for free (most Fire TV apps report a standard Android
MediaSession, which the fallback rules understand), but won't appear in the app-launcher
source list or get a friendly name/icon until it's added to the curated database. See
[docs/adding-apps.md](docs/adding-apps.md) for what curation buys you and how to request
or contribute an app.

---

## Prerequisites

- **A Fire TV** with Fire OS 6 or newer (Android 7.1+), **or a Google TV device**
- **ADB debugging enabled** on the stick: Settings → My Fire TV → Developer Options → ADB Debugging ON
- **MQTT broker**, e.g. the [Mosquitto broker add-on](https://github.com/home-assistant/addons/tree/master/mosquitto). Fire2MQTT does not run its own broker.
- **Home Assistant ≥ 2024.12** with the [MQTT integration](https://www.home-assistant.io/integrations/mqtt/) already configured
- **An existing broker username/password**: the Fire TV app connects directly to the broker; HA cannot create broker accounts for you

> **Google TV.** Android 11+ has no classic network ADB, so before you use **Install
> automatically over ADB** or **Re-provision**, pair a computer via *Wireless debugging*
> and run `adb tcpip 5555` once. This setting resets on every reboot. Or install the app
> [by hand](docs/installing-apk.md).

---

## Installation

### Part 1: Install the HA integration (HACS)

[![Open your Home Assistant instance and open a repository inside the Home Assistant Community Store.](https://my.home-assistant.io/badges/hacs_repository.svg)](https://my.home-assistant.io/redirect/hacs_repository/?owner=Harrypulvirenti&repository=Fire2MQTT&category=Integration)
[![Open your Home Assistant instance and start setting up a new integration.](https://my.home-assistant.io/badges/config_flow_start.svg)](https://my.home-assistant.io/redirect/config_flow_start/?domain=fire2mqtt)

The first button adds Fire2MQTT as a HACS custom repository; the second jumps straight
to adding the integration once it's installed. Or do both by hand:

1. In HACS → Integrations → ⋮ → Custom repositories → add `https://github.com/Harrypulvirenti/Fire2MQTT` (category: Integration)
2. Install **Fire2MQTT** and restart Home Assistant
3. Settings → Devices & Services → Add Integration → search **Fire2MQTT**
4. Choose how to install the APK:
   - **Install automatically over ADB** (recommended): enter the Fire TV's IP address and your broker credentials once; HA installs the APK, grants the necessary `WRITE_SECURE_SETTINGS` permission, pushes your broker config to the app, and starts the service. You never touch the Fire TV.
   - **Manual sideload**: install the APK yourself (see [docs/installing-apk.md](docs/installing-apk.md)) and configure the app on-device.
5. Enter a device name and device ID (slug, e.g. `living_room_fire_tv`)

> **Broker credentials tip:** The config flow auto-detects your HA MQTT integration's
> settings and pre-fills the broker host, port, and credentials. For ADB installs it also
> resolves `localhost` / add-on hostnames to the LAN IP so the Fire TV can actually reach
> the broker.

### Part 2: Install the APK on your Fire Stick

Prefer the **Install automatically over ADB** option above. To sideload by hand instead,
see [docs/installing-apk.md](docs/installing-apk.md). Short version:

```bash
adb connect 192.168.1.50
adb install -r apk/app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant dev.harrypulvirenti.fire2mqtt android.permission.WRITE_SECURE_SETTINGS
# Bind the notification listener (needed for state/playback):
adb shell cmd notification disallow_listener dev.harrypulvirenti.fire2mqtt/dev.harrypulvirenti.fire2mqtt.media.MediaNotificationListener
adb shell cmd notification allow_listener dev.harrypulvirenti.fire2mqtt/dev.harrypulvirenti.fire2mqtt.media.MediaNotificationListener
# Current App fallback for Fire OS 6.7, harmless elsewhere:
adb shell appops set dev.harrypulvirenti.fire2mqtt GET_USAGE_STATS allow
```

On Fire OS 6 (1st-gen Fire TV Stick 4K and older) `cmd notification` doesn't exist. See
[docs/installing-apk.md](docs/installing-apk.md#5-grant-permissions-adb) for the alternative.
Fire OS 6.7 also refuses third-party accessibility services, so on those sticks Current App comes
from usage stats, HOME goes through the launcher, and BACK, MENU and D-pad are unavailable.

Then open the app on the Fire TV and enter your broker address, username/password
(toggle **TLS** for `mqtts://` on port 8883), and a device ID matching the one in HA.

---

## Configuration options

After setup, open **Configure** on the integration. **Settings** has:

- **Enabled apps**: choose which of the 16 curated apps appear in the source list and get launch buttons. Useful if you want fewer entities or don't have certain apps installed.
- **Idle timeout** (1–120 min, default 10 min): how long the stick can sit on the home screen launcher before the media player state switches from `idle` to `off`.
- **State detection rules override**: advanced option to supply a custom JSON ruleset that overrides or extends the built-in playback state detection for a specific app.

**Pair remote** and **Unpair remote** are in the same menu, see [Pairing the Fire TV remote](#pairing-the-fire-tv-remote).

**Reconfigure**, in the integration's three-dot menu: update the MQTT topic prefix, or set a **custom MQTT user** for the app, without removing and re-adding the device. Saving re-provisions the device over ADB and waits for the app to reconnect, so you see right away whether the new settings work. The app keeps its own broker address, TLS setting and login, unless you set or clear a custom user. Without ADB, set the topic prefix in the app first, then enter the same one here while the device is on.

### Using a dedicated MQTT user

By default the app logs in with Home Assistant's own MQTT login, which usually has full access to the broker. To limit what the device can do, create a broker user for it (for example one allowed only its own topic prefix, `fire2mqtt/#` by default), then enter it under **Reconfigure → Custom MQTT user**. Home Assistant keeps it and re-sends it on every re-provision (the Re-provision button, and the signing-key self-heal) instead of its own login. Clear the username to go back to Home Assistant's login. That also sends Home Assistant's broker address, so its login never goes to a different broker.

### Pairing the Fire TV remote

Pairing is optional. A sideloaded app cannot press the arrows or OK on Fire OS 8 and older.
Once paired, Home Assistant sends arrows, OK, Back, Home and Menu straight to the Fire TV over the
local network. Media and volume keys keep going through the app. Without pairing, nothing changes.

To pair:

1. Turn the TV on.
2. Open **Configure** on the integration, choose **Pair remote**, and submit.
3. Type the PIN the TV shows.

```yaml
action: remote.send_command
target:
  entity_id: remote.living_room_fire_tv_remote
data:
  command:
    - DPAD_DOWN
    - DPAD_CENTER
```

If Home Assistant is on a different network or VLAN than the TV, allow TCP ports **8009** (wakes the
remote service) and **8080** (pairing and keys) from Home Assistant to the TV. Otherwise pairing fails
with "The Fire TV did not answer".

After the TV has been idle, the first key can take a few seconds: its remote service is woken first.
If the TV certainly did not get the key, Home and Back go through the app instead (Back needs the
accessibility service, so not on Fire OS 6.7); the other keys show an error. If it is unclear whether
the key arrived, you get an error and it is not sent again.

Limits: it uses the same interface Amazon's own phone remote apps use, which Amazon does not
document, so an update could break it. It works on Fire TV, not Google TV. The pairing key is
stored in Home Assistant and hidden in diagnostics. The TV serves a self-signed certificate that
Home Assistant does not verify, so pair only on a network you trust.

### App detection on the TV (APK setting)

The setup screen on the TV has an **App Detection** card with an optional aid for devices
where Current App sometimes sticks on the launcher ("Google TV"), System UI or Settings while
another app is on screen (seen on slower Google TV devices, see #41). It is **off by default**,
and with it off detection works exactly as before.

- **Confirm current app with focused window** (delay 100–3000 ms, default 500 ms): after a
  window event or a window-list change, wait the delay, then report the app whose window
  actually has focus instead of trusting the event. While the screensaver runs, it is reported
  as the current app. It needs the accessibility service, so on Fire OS 6.7 it has no effect.

Use LEFT / RIGHT on the remote to change the delay. While it is on, each correction is also
written to `/sdcard/Android/data/dev.harrypulvirenti.fire2mqtt/files/detection-corrections.log`
(capped at about 200 KB), readable over ADB.

| Default | Enabled |
|---|---|
| ![App Detection setting, off](docs/images/app-detection-settings-off.png) | ![App Detection setting, on](docs/images/app-detection-settings.png) |

---

## Keeping the APK up to date

The `update.<device>_app` entity tracks the installed APK version against the latest
GitHub release:

- **One-click update over ADB**: install button pushes the new APK directly to the stick
- **Signing-key self-heal**: if the APK is reinstalled under a new signing key (e.g. switching from a debug to release build), the update entity detects the mismatch and automatically re-provisions broker credentials (your custom MQTT user, if set) so the app reconnects without any manual steps
- **Re-provision button**: if the app loses its broker config (e.g. after a factory reset or accidental uninstall), the Re-provision button re-pushes credentials (your custom MQTT user, if set) over ADB without a full reinstall, and reports success or failure as a Home Assistant notification

Both the Update entity and the Re-provision button remain available in HA even when the
device is offline, so you can always recover without physical access to the stick.

---

## Example automations

Ready-to-paste automations are in [`examples/automations/`](examples/automations/):

| File | What it does |
|------|--------------|
| `dim_lights_on_playback.yaml` | Dim lights when playing, restore when paused/stopped |
| `pause_on_doorbell.yaml` | Pause when doorbell rings, auto-resume after 60 s |
| `pause_when_room_empty.yaml` | Pause when room empties, resume on return |
| `turn_off_when_idle.yaml` | Sleep after 15 min on home screen (Fire OS 7+) |
| `watching_tv_scene.yaml` | Trigger a scene when a streaming app starts playing |

---

## Contributing a new app

Want an app added to the curated list, or already have the package name and observed
`dumpsys` states handy? See [docs/adding-apps.md](docs/adding-apps.md) — it covers both
requesting an app (open an issue, no PR needed) and contributing one yourself. The curated
rule database is designed for future upstream contribution to
[python-androidtv](https://github.com/JeffLIrion/python-androidtv).

---

## Development

```bash
# Simulate the APK against a local broker (no physical device needed)
pip install paho-mqtt
python3 tools/mqtt_simulator.py --broker 192.168.1.10 --device-id living_room_fire_tv

# Run tests
pip install pytest pytest-homeassistant-custom-component
pytest tests/
```

---

## License

This project is licensed under the **MIT License**: see the [LICENSE](LICENSE) file for the full text.

```
MIT License, Copyright (c) 2025 Harry Pulvirenti (@harrypulvirenti)

Permission is hereby granted, free of charge, to any person obtaining a copy of
this software to use, copy, modify, merge, publish, distribute, sublicense,
and/or sell copies, subject to the conditions in the LICENSE file.
```

© 2025 [Harry Pulvirenti](https://github.com/harrypulvirenti)
