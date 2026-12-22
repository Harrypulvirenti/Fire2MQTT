# CLAUDE.md

Guidance for working in this repo. Read this before answering codebase questions or making changes.

The rulebook for **every agent** working here — the session that plans and coordinates and the agents that build. [`AGENTS.md`](AGENTS.md) is the brief for an agent building one issue; it points back here. A machine may add its own `CLAUDE.local.md` (git-ignored); it adds to these rules, never relaxes them.

## What this is

Fire2MQTT gives Home Assistant real-time Fire TV state via MQTT. Two halves talk over a fixed MQTT contract:

- **APK** (`apk/`) — a sideloaded Android app (Kotlin, kotlinx.serialization, HiveMQ MQTT 5). Watches media/app/screen/volume and **publishes** state; **subscribes** to command topics. Push-only — no polling.
- **HA integration** (`custom_components/fire2mqtt/`) — a HACS custom component (Python). Subscribes to state topics, exposes entities; publishes commands. Also push-only.

The two never call each other — they only agree on the **MQTT wire contract** (see below). Changing a payload field means changing it in three places at once.

## Repo layout

```
apk/                              Android app (Kotlin)
  app/src/main/kotlin/.../mqtt/   Payloads.kt, TopicSchema.kt, MqttClient.kt  ← wire contract source
  app/src/main/kotlin/.../media/  MediaSessionWatcher, PlaybackStateMapper
  app/src/main/kotlin/.../system/ Foreground/Screen/Volume watchers
  app/src/main/kotlin/.../commands/ CommandRouter + executors
custom_components/fire2mqtt/      HA integration (Python)
  coordinator.py                  push-only DataUpdateCoordinator; subscribes, parses, sends commands
  mqtt_bus.py                     MqttBus — MQTT transport (topic building, subscribe, publish, teardown)
  schema.py                       payload validation models (from_raw coerces + normalizes)
  state_detection.py              pure evaluate() — maps playback payload → HA state string
  data/apps.py, data/rules.py     CURATED_APPS (19 apps) + CURATED_RULES
  entity.py, media_player.py, sensor.py, binary_sensor.py, button.py, remote.py
  const.py                        DOMAIN, SCHEMA_VERSION, all topic templates, config keys
tests/                            pytest suite (HA test harness) + fixtures/mqtt_payloads.json
tools/                            mqtt_simulator.py (fake Fire Stick), dump_rules_from_adb.py
docs/                             mqtt-schema.md (the contract), upstream/ (python-androidtv PR prep)
examples/automations/            sample HA automations
```

## Commands

```bash
# Python tests (run from repo root; venv has homeassistant + pytest installed)
.venv/bin/python -m pytest              # full suite
.venv/bin/python -m pytest -q tests/test_schema.py

# APK build
cd apk && ./gradlew assembleDebug       # debug APK
cd apk && ./gradlew test                # unit tests

# Fake a Fire Stick against a local broker (no hardware needed)
.venv/bin/python tools/mqtt_simulator.py
```

Tests import `custom_components.fire2mqtt.*` directly and inject fake MQTT messages via the `mock_mqtt_subscribe` fixture in `tests/conftest.py` (`.deliver(topic, payload)`), so the coordinator can be exercised without a broker.

## The MQTT wire contract (the load-bearing invariant)

The contract is defined in **three places that must stay in sync**:
1. `apk/.../mqtt/Payloads.kt` — the `@Serializable` data classes + `@SerialName` wire names (what the APK actually sends).
2. `custom_components/fire2mqtt/schema.py` — the `*Payload.from_raw()` validators on the HA side.
3. `docs/mqtt-schema.md` — the human spec. `tests/fixtures/mqtt_payloads.json` mirrors it.

`const.SCHEMA_VERSION` (currently 2) rides on the `state/device` payload; `DevicePayload.from_raw` warns on mismatch. Topics: `{prefix}/{device_id}/state/{playback,app,screen,volume,device}` (retained), `{prefix}/{device_id}/status` (LWT online/offline), `{prefix}/{device_id}/cmd/{launch,key,media,volume,power}`. All `ts` fields are **epoch milliseconds**.

## Conventions & gotchas

- **Push-only.** The coordinator has `update_interval=None`. State changes arrive via MQTT callbacks and call `async_set_updated_data`. Never add polling.
- **`coordinator.data.*` are plain dicts**, not typed objects. Entities read them with `.get(...)`. `schema.py` validates/coerces incoming JSON but **returns a normalized dict** so entities stay dict-based — do not change this without touching every entity accessor.
- **Bad-payload policy: coerce + warn + keep last good.** `_parse_json` returns `None` on malformed JSON and the callback returns early (keeps the previous value); `from_raw` coerces wrong-typed fields (e.g. `"3"` → `3`) and logs rather than raising. Don't make payload handling blank out entities on one bad message.
- **`state_detection.evaluate()` is pure** (no HA imports) on purpose — it's a format-compatible port of python-androidtv's rule logic, slated for upstreaming (`docs/upstream/`). Keep `data/rules.py` format-compatible.
- **Transport vs. logic.** `MqttBus` owns all MQTT I/O; `coordinator.py` owns parsing/state/commands. Entities call intent-named coordinator methods (`async_launch_app`, `async_power`, `async_volume_step`, …) — never the bus or topic templates directly.
- **Runtime deps are minimal.** `manifest.json` `requirements` is `["adb-shell[async]>=0.4.4"]` — only for the optional ADB provisioning step (`adb_provision.py`), which imports `adb_shell` **lazily** so a normal MQTT-only install never loads it. HA bundles mqtt + voluptuous; don't add anything else (no pydantic etc.) without the same lazy-import discipline.
- **Fire OS permission model (APK).** A sideloaded app on Fire OS cannot enable Usage Access / Notification Listener / Accessibility from any in-app UI — the settings intents throw `ActivityNotFoundException` and the app isn't listed. So:
  - **Foreground-app detection runs on the AccessibilityService** (`Fire2MqttAccessibilityService.foregroundPackages`, fed by `TYPE_WINDOW_STATE_CHANGED`).
  - **Fire OS 6.7 never binds a third-party accessibility service** (Amazon's `A11yAuthorizer` logs `trust=false`; writing the setting or toggling it changes nothing). There `UsageStatsForegroundSource` takes over Current App: `PACKAGE_USAGE_STATS` is an appop the app can't self-grant, but ADB can (`appops set <pkg> GET_USAGE_STATS allow`, run by provisioning). It polls ~1 s, only while accessibility is unbound and the screen is on — the one sanctioned exception to push-only. HOME falls back to a `CATEGORY_HOME` intent; BACK/MENU/D-pad have no fallback.
  - The app self-enables its accessibility + notification-listener access via `SecureSettingsManager` (writes `Settings.Secure`), which requires **`WRITE_SECURE_SETTINGS`** — granted once with `adb shell pm grant dev.harrypulvirenti.fire2mqtt android.permission.WRITE_SECURE_SETTINGS`. Writing `enabled_notification_listeners` does **not** bind the listener, though — Fire OS only binds it via `cmd notification allow_listener <component>` over ADB (see `adb_provision._async_bind_notification_listener`), so a manual install needs that too or `state/playback` never publishes. The integration's provisioning / Re-provision does both for you. Don't reintroduce the crashing `Settings.ACTION_*` intents.

## Git workflow

**Never push directly to `main`.** Always commit to a branch and open a PR, even for small changes — no exceptions unless the user explicitly says to push to main for that specific change. This includes release version-bump commits: cut a `release/vX.Y.Z` branch, PR it, and only merge with explicit go-ahead.

When merging a release PR, hand-write the GitHub release notes to reflect what actually changed (features, fixes) instead of relying on `--generate-notes`/the default "What's Changed" list — that only picks up merged PR titles, so it silently drops anything that isn't its own PR title.

## Working an issue

One issue, one branch, one **git worktree** (`wt switch --create <branch>` with [worktrunk](https://worktrunk.dev); `.config/wt.toml` copies what `.worktreeinclude` lists and builds `.venv` when `uv` is installed). Never work two tasks in one folder, and never build on the main checkout.

- **The issue is the spec** once it says what to build. A report with no repro, or a feature whose shape is undecided, is clarified first — not guessed.
- **Plan first**, opening with _Open questions_, then build to the plan. Unclear mid-build: stop and ask, never guess a Fire OS behaviour or a contract change.
- **Reviewed twice before a PR**: the builder's own _Self-review_ (AGENTS.md), then a **fresh reviewer** that had no part in the plan or the build reads the whole diff, reruns the suites and reports. Fixes go back to the builder in one batch.
- **Push once**, when the change is done and tested; push again only for a red check, a rebase or a review comment, bundled.
- **PR body** opens with _Before merging_ — three lists, each stated even when empty: **To test by hand** (only what needs a person or real Fire TV hardware, each with why), **To decide** (the maintainer's calls), **Deferred** (each one already an issue, linked). All empty: `Nothing to check — tests green locally.` Then what changed and why, and `Closes #<n>`.
- **Agents never merge**, comment on issues or cut releases; those are the maintainer's.
- **Public repo**: no secrets, local paths, device identifiers or personal data in commits, PRs, issues or tracked files.

## Shared machine: clean up what you start

Other projects build and run on the same machine. Memory and CPU are shared, so **whoever starts a process stops it**, and nothing of ours keeps running while unused: Gradle and Kotlin daemons, emulators and simulators, `tools/mqtt_simulator.py`, local brokers, log tails, watchers, background shells.

- **While working**: at each natural pause (a suite finished, a switch of task, a wait for review), check what you have running and stop what the next step does not need.
- **When a task ends**, finished or abandoned: stop everything it started, then check that it is gone. The task is not done before that. A coordinating session also checks after each agent it closes.
- **Only ours.** Stop a process if you or an agent you coordinate started it, or if its command line or working directory points to this repo or one of its worktrees and no live task uses it. Anything else belongs to another project: leave it, and mention it to the maintainer if it looks forgotten. Stop by PID or device, never by name (`pkill java`, `killall`).
- **Gradle**: use `./gradlew --no-daemon …` for a one-off or final build; keep the daemon only while iterating. `./gradlew --stop` stops the daemons of **every** project on the same Gradle version, so run it only when no other project is building with that version; otherwise stop your daemon by PID.
- **Emulators**: reuse one that is already ours rather than booting another, and shut it down after the check (`adb -s <serial> emu kill`). Leave the adb server running: other projects use it.

```bash
# What is running, with memory (KB) and age
ps -axo pid,ppid,rss,etime,command | grep -Ei 'gradle|kotlin|qemu|emulator|simulator|mosquitto' | grep -v grep
```

## Using the knowledge graph (graphify)

**Check the prebuilt graph first.** A knowledge graph of this repo is committed in `graphify-out/` — start with `graphify-out/GRAPH_REPORT.md` (hub nodes, cross-module connections, surprising links) and open `graphify-out/graph.html` in a browser for the interactive view. For "how does X work / what connects to Y / trace the flow through Z" questions, query the graph instead of grepping cold:

```bash
graphify query "how does a playback MQTT message become an HA media_player state"
graphify explain "Fire2MqttCoordinator"
graphify path "PlaybackPayload" "Fire2MqttMediaPlayer"
```

`graphify-out/GRAPH_REPORT.md` lists the hub nodes (`Fire2MqttCoordinator`, the five `*Payload` models, `MqttBus`) and cross-module connections. After code changes, refresh with `/graphify . --update`.
