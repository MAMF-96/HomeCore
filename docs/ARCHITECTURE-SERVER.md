# HomeCore: Server Architecture and Roadmap

Status: M0.1 and M0.2 are implemented, M0.3 mostly, M0.4 in part, Phase 1 (M1.1-M1.4) mostly (see section 5, `docs/SERVER.md` and `docs/AUTOMATIONS.md`). Produced by the ECC architect review of the current code.

## 0. Current state

- One Gradle module, `:composeApp` (android, iOS x64/arm64/sim, `jvm("desktop")`, wasmJs). `nonWeb` source set (Android + JVM + Native) holds `ktor-network` for raw TCP.
- Package root `com.homecore.smarthome`: `model/`, `integration/` (mqtt, http, camera/{v720,pv,onvif}), `automation/`, `repository/` (SmartHomeRepository, LocalHubRepository, LiveSmartHomeRepository, HomeAssistantRepository, DynamicSmartHomeRepository, Mock), `discovery/`, `history/`, `voice/`, `storage/`, `di/AppContainer`.
- Backends behind `DynamicSmartHomeRepository`: `LOCAL_HUB`, `HOME_ASSISTANT`, `HOMECORE_HUB`. `HOMECORE_HUB` is already a client for a REST contract the server will implement (`/api/v1/health`, `/devices`, `/scenes`, `/automations`, `POST /devices/{id}/command`, `POST /scenes/{id}/run`, `/automations/{id}/trigger`, `/discovery/scan`, `/devices/pair`).
- `SmartDevice` is a flat model with a closed `DeviceType`; `AutomationTrigger` has only time/state/numeric_state; `IntegrationKind` is a closed enum. These are the main limits.
- `Integration` (`devices` StateFlow, `health`, `start/stop/send/ping`) is a good seam. Camera/V720/PV/ONVIF/MQTT code in commonMain is reusable by a JVM server as is.

Key decision: do not rewrite. Extract `:core`, run existing integrations behind a new entity layer through an adapter; the app keeps working at every step.

## 1. Module split

```
:core        KMP library (android, desktop-jvm, iOS, wasmJs) - no Compose
:server      Kotlin/JVM application (Ktor server, SQLite, scheduler, Docker)
:composeApp  UI + platform shells (unchanged ids)
```

- `settings.gradle.kts`: `include(":core", ":server", ":composeApp")`.
- `core`: plugins kotlinMultiplatform, androidLibrary, kotlinSerialization; same targets and `nonWeb` hierarchy as composeApp; deps: coroutines, serialization, datetime, ktor-client core/websockets/content-negotiation/json; nonWeb: ktor-network; platform client engines move with `httpEngineFactory` actuals; new: okio, a multiplatform YAML lib. `multiplatform-settings` stays in composeApp; core gets a `KeyValueStore` interface.
- `server`: kotlin("jvm"), application; ktor-server (netty, websockets, content-negotiation, auth, auth-jwt, status-pages, call-logging, compression, cors, rate-limit, partial-content), ktor-client-cio, SQLDelight/sqlite-jdbc, argon2-jvm, JmDNS, logback; test: ktor-server-test-host. Fat jar via shadow or `installDist`; jlink runtime for Raspberry Pi.
- Docker: multi-stage (gradle jdk17 → temurin 17 jre alpine, arm64+amd64), `VOLUME /config`, `EXPOSE 8123`, healthcheck `/api/v1/health`, non-root; `docker-compose.yml` with `network_mode: host` for discovery.

Moves to `core` (packages unchanged): `model/**`, `automation/**`, `integration/**` (incl. TcpConnector expect/actual), `discovery/` detector/models, `repository/{SmartHomeRepository, LocalHubRepository}`, `history/*`, `debug/DebugLogger`, `voice/VoiceCommandHandler`, storage interfaces. Stays in composeApp: `ui/**`, `platform/**`, settings-backed storage, `DynamicSmartHomeRepository`, `AppContainer`, Mock repo. Move one package per PR.

ADR-1: SQLDelight in `:server` for recorder/statistics; flat files for config. Storage interfaces (`RecorderStore`, `ConfigStore`) live in core.

## 2. Core entity model

```kotlin
@Serializable data class EntityState(
  val entityId: String, val state: String,
  val attributes: JsonObject, val lastChanged: Instant, val lastUpdated: Instant, val context: Context)
@Serializable data class Context(val id: String, val userId: String? = null, val parentId: String? = null)
// Area, Floor, DeviceEntry, EntityEntry, Label registries
```

Runtime (pure Kotlin): `EventBus` (`state_changed`, `call_service`, `homecore_started`, `automation_triggered`, `webhook`), `StateMachine`, `ServiceRegistry` (targets: entity/device/area/floor/label), `Registries`, and the new integration contract:

```kotlin
interface HcIntegration { suspend fun setup(ctx: IntegrationContext, entry: ConfigEntry): Result<Unit>; suspend fun unload() }
interface ConfigFlow { fun step(id: String, input: JsonObject?): FlowResult }
```

Domains (incremental): light, switch, sensor, binary_sensor, climate, camera, cover, valve, fan, lock, alarm_control_panel, siren, media_player, vacuum, lawn_mower, button, number, select, text, scene, script, automation, input_*, timer, counter, person, zone, device_tracker, weather, calendar, update, event, notify, tts, stt, conversation.

Migration adapters:
- `LegacyIntegrationBridge`: wraps existing `Integration`s, diffs `devices` into `StateMachine` + registries; maps SWITCH→`switch`, LIGHT→`light` (brightness 0-255, color_temp_kelvin, rgb_color), AC→`climate`, SENSOR→`sensor.*_temperature/_humidity/_battery/_power`, CAMERA→`camera`; standard services convert to `DeviceCommand`.
- `EntityToSmartDevice`: projects entities back to `SmartDevice` so the current UI keeps working; retire `SmartDevice` after Phase 3.
- `IntegrationKind` becomes an open string id + `IntegrationCatalog`; old enum names stay as constants.
- `AutomationRule` migrates to `AutomationConfig` (versioned) on load.

## 3. Server API, auth, remote access, discovery

- Ktor on port 8123 (configurable). Legacy `/api/v1/*` kept as a facade over the entity layer.
- `/ws` HA-style JSON protocol: `auth_required/auth/auth_ok`, `get_states`, `subscribe_events`, `subscribe_entities` (diffs), `call_service`, `config/{area|device|entity|label|floor}_registry/*`, `config/{automation|script|scene|helper|dashboard|blueprint|integration}/*`, `history/during_period`, `logbook/get_events`, `recorder/statistics_during_period`, `render_template`, `trace/*`, `system_health/info`, `repairs/list`, `backup/*`, `update/list`, `conversation/process`, `camera/stream`, `ping`. Every command answers `{id,type:"result",success,...}`; per-role permission checks; 1 MB frames; rate limits; 30 s heartbeat.
- REST: `/api/states`, `/api/services/{d}/{s}`, `/api/history/period`, `/api/logbook`, `/api/template`, `/api/camera_proxy/{e}`, `/api/webhook/{id}`, `/api/backup`, `/api/config`, `/api/error_log`.
- Auth: users (argon2id, roles owner/admin/user/guest/read_only, area/entity ACL); 30-min JWT access, rotating hashed refresh tokens, long-lived tokens; LAN-only onboarding; pairing QR `homecore://pair?host&port&code&fp` (single-use, 5 min, TLS cert pin); brute-force lockout; audit log; tokens in Keystore/Keychain/OS keyring.
- Remote access: Tailscale (docs), WireGuard helper, Cloudflare Tunnel sidecar, built-in self-hosted relay (Phase 4, untrusted relay with end-to-end TLS/Noise). TLS required off-LAN; optional TOTP; trusted networks.
- Discovery: server advertises `_homecore._tcp` (JmDNS); app browses with NSD / NWBrowser / JmDNS, fallback subnet probe; server browses `_hue`, `_googlecast`, `_matter`, `_hap`, Sonos, ESPHome, Shelly, SSDP.
- New client backend `BackendType.HOMECORE_SERVER` → `ServerSmartHomeRepository` (in core); embedded Local Hub remains the offline fallback.

## 4. Storage

```
/config
  homecore.yaml  secrets.yaml  automations.yaml  scripts.yaml  scenes.yaml
  helpers/*.json  blueprints/{automation,script}/  dashboards/<id>.json  packages/
  .storage/ (registries, auth, config entries, person, zones, labels; atomic write + .bak)
  homecore.db (SQLite WAL: recorder + statistics)  backups/*.hcbackup  custom_integrations/  logs/
```

- YAML is the editable source of truth (HA-compatible keys); file watcher + reload; versioned schemas with migrations; integration secrets AES-GCM at rest.
- Recorder tables: states_meta, state_attributes (dedup), states, event_types, events, event_data, statistics_meta, statistics, statistics_short_term, automation_traces, audit_log, users, refresh_tokens, long_lived_tokens. Purge states after 10 days; statistics kept (5-min + hourly); batched commits for SD cards.
- Backups: `.hcbackup` tar.gz (+optional AES-256) with config, `VACUUM INTO` DB snapshot, manifest; manual/scheduled/pre-update; restore with rollback copy; WebDAV/S3/SMB targets.

## 5. Phased plan

Tests per phase: unit tests + simulator live tests (`tools/localhub-sim`: add fake MQTT/Hue/Sonos/Z-Wave JS/Cast/weather/HA) + `tools/server-e2e`.

### Phase 0: server foundation
- **M0.1** ✅ Done. Extract `:core` (behaviour identical, all targets build).
- **M0.2** ✅ Done. Entity layer + `LegacyIntegrationBridge` + `EntityToSmartDevice` (embedded hub on new layer behind a flag).
- **M0.3** Headless `:server`. Mostly done: ✅ headless Local Hub on the entity layer with a file-backed `KeyValueStore`; ✅ `/api/websocket` (HA protocol: auth, get_states, get_services, call_service, subscribe/unsubscribe_events, subscribe_entities, ping, get_config, registries list, history/history_during_period, auth/current_user, auth/long_lived_access_token); ✅ REST `/api/` (states, services, config, history/period) and `/healthz`; ✅ owner token printed once, SHA-256 hashes at rest, constant-time verify; ✅ users (owner/admin/user, PBKDF2-SHA256 310k), onboarding, `/auth/token` (password, authorization_code, refresh_token; 30-min access tokens), long-lived tokens, admin-only commands; ✅ QR pairing (`/api/pairing/start|claim`, single use, 5 min, rate limited); ✅ JmDNS `_homecore._tcp`; ✅ SQLite recorder (batched single writer, dedup attributes, 10-day purge); ✅ admin `homecore/integrations/*` and `homecore/users/*`; ✅ `integrations.json`; ✅ credential redaction; ✅ Dockerfile and compose file; ✅ tests in CI. Still open: config loader for `homecore.yaml`, legacy `/api/v1` facade, logbook/statistics, systemd. Deviations from the plan: PBKDF2 (JDK only) instead of argon2id, opaque in-memory access tokens instead of JWT, refresh tokens not rotated (HA behaviour), plain JDBC instead of SQLDelight. Note: AP-mode cameras (V720/PV) need the server on the camera's Wi-Fi.
- **M0.4** App connects. Partly done: ✅ `ServerSmartHomeRepository` in `:core` (`BackendType.HOMECORE_SERVER`; WebSocket auth, registries, `subscribe_entities`, `call_service`, reconnect with back-off) behind `DynamicSmartHomeRepository`; ✅ Settings → HomeCore Server (host/port, token or pairing code / `homecore://pair` text, persisted); ✅ mDNS discovery on desktop (JmDNS). Still open: QR scanning, mDNS on Android (NSD) and iOS (NWBrowser), secure token store (Keystore/Keychain; the token is in app settings today), offline cache, scenes/automations over the server, camera streams through the server.

### Phase 1: automation
Status: ✅ engine in `:core` (`automation/`, `template/`, `yaml/`), running in the Local Hub (entity layer on) and in `:server`; see `docs/AUTOMATIONS.md`. ✅ Jinja subset with sandbox limits and `render_template` (WS, one-shot); ✅ triggers state, numeric_state, time, time_pattern, sun (NOAA, local), event, start/shutdown, template, webhook, device-as-state; ✅ conditions and all listed actions except `notify` as an action type (`notify.notify` is a service); ✅ run modes, traces (5 per item, `trace/*` WS); ✅ scripts, scenes (capture/apply/create), helpers (input_*, counter, timer, schedule, template sensor/binary_sensor, utility_meter, derivative, min_max, threshold); ✅ blueprints (`!input`, YAML import, 3 built-ins); ✅ persistence through `KeyValueStore`; ✅ WS/REST config CRUD (admin writes); ✅ the app's rules migrated into the engine (`LegacyAutomationMigration`). Open: zone, mqtt, tag/device triggers, `response_variable`, `group` helper, blueprint import by URL and input forms, 10 built-in blueprints, Developer Tools tab, M1.5 editor (the app's editor is unchanged; HA-config automations show as read-only rules).
- **M1.1** Template engine (documented Jinja subset) + `render_template` + Developer Tools tab.
- **M1.2** Engine: triggers time, time_pattern, sun (local NOAA calc), zone, state (from/to/for/attribute), numeric_state, event, webhook, mqtt, template, start, device/tag; conditions incl. and/or/not; actions service, delay, wait_template, wait_for_trigger, choose, if/then/else, repeat, parallel, sequence, variables, stop, event, scene, notify; run modes; traces.
- **M1.3** Scripts, scenes (capture/apply), helpers (input_*, timer, counter, schedule, template, group).
- **M1.4** Blueprints (`!input`, import by URL, input forms, 10 built-ins).
- **M1.5** Visual + YAML editor with validation and trace viewer; AI assist.

### Phase 2: integrations
- **M2.1** ✅ Weather (Open-Meteo) and calendar (iCal URL, CalDAV, `calendar` trigger); met.no is open. See `docs/INTEGRATIONS.md`.
- **M2.2** ✅ Philips Hue (CLIP v2, SSE, link-button pairing, cert pin on first use). Not verified on a real bridge.
- **M2.3** ✅ Sonos (UPnP/SOAP, polling; GENA open) and Chromecast (CASTV2 protobuf over TLS). Not verified on real devices.
- **M2.4** ✅ Z-Wave via `zwave-js-server` WebSocket (lock domain, services, admin inclusion and exclusion). Not verified on a stick.
- **M2.5** ✅ Matter via `python-matter-server` WebSocket (cover domain, commissioning and removal as admin actions). Not verified on a device. Phone commissioning (Google Play Services / iOS MatterSupport) is not done.
- **M2.6** ◐ HomeKit Bridge in `:server` (HAP over IP with SRP-6a, X25519, Ed25519 and ChaCha20 from JDK primitives, admin-controlled). Not paired with Apple Home. HomeKit Controller is not done.
- **M2.7** HA import/bridge, REST/command-line sensors, Spotify, DLNA, Tuya local, etc. Quality tier per integration.

### Phase 3: dashboards
- **M3.1** Dashboard model (views/cards JSON) + Compose `CardRegistry` (entity, entities, button, light, thermostat, gauge, glance, history/statistics graph, map, picture-elements, camera, media, alarm, weather, calendar, markdown, conditional, stacks, grid, tile, energy, logbook, webview on native).
- **M3.2** Card editor (drag & drop, schema forms, live preview, YAML, undo).
- **M3.3** Themes, kiosk/wall-panel mode, per-device dashboards.
- **Status**: M3.1 and M3.2 done for 20 card types (see `docs/DASHBOARDS.md`): model, HA YAML/JSON import/export,
  schemas and validation, default dashboard by area/domain, `lovelace/*` WebSocket commands with admin and per-user
  rules, the app's dashboards with edit mode, and visual editors for automations / scripts / scenes / blueprints,
  helpers, traces and developer tools. Open: the remaining card types, M3.3.

### Phase 4: system
- **M4.1** Users/roles/ACL UI, audit log, TOTP.
- **M4.2** Backup/restore + scheduler.
- **M4.3** Presence: zone, person, device_tracker, companion location webhook, map card.
- **M4.4** Notifications (FCM/APNs or ntfy/UnifiedPush) + companion sensors, actionable notifications.
- **M4.5** Statistics + energy dashboard, utility_meter, Riemann integration helper.
- **M4.6** Developer tools, registries UI, repairs, system health.
- **M4.7** Update entities + self-update.
- **M4.8** Remote access relay + docs.
- **Status (Phase 4 implemented, see `docs/SERVER.md`)**: backup/restore (zip, optional AES-256-GCM, schedule, staged
  restore), presence (person, device_tracker, zones, zone trigger/condition, map card), notifications (persistent,
  mobile push over the app WebSocket, SMTP STARTTLS, webhook/ntfy/telegram, actionable), logbook, statistics + energy,
  registries UI, system health/repairs/update info, multi-URL endpoints, Caddy example and WireGuard generator.
  Deviations: archives are zip (not tar.gz); no FCM/APNs (push only while the app is connected); restart relies on the
  supervisor (Docker/systemd restart policy); update entity informs only (no self-update); no built-in relay, no QR
  encoder for WireGuard; no per-platform location source or SSID source yet; map tiles cached in memory only.

### Phase 5: voice, media, security, entities, store
- **M5.1** Domains cover, valve, fan, vacuum, lawn_mower, button, number, select, text, lock, siren, alarm_control_panel, event (+ MQTT discovery mappings).
- **M5.2** Security: alarm state machine with codes and delays, locks, sirens, camera motion events.
- **M5.3** Media players, media browser, local media, TTS (Piper/system).
- **M5.4** Local voice: Wyoming (Whisper/Piper/openWakeWord), intent engine EN/AR, optional LLM agent, phone as satellite.
- **M5.5** Plugin store: signed `.hcplugin`, isolated class loader, subprocess mode for untrusted plugins, static index.
- **Status (Phase 5 implemented, see `docs/SERVER.md` "Phase 5")**: Assist (HA-compatible conversation agent with EN/AR
  sentence templates, fuzzy names and aliases, Arabic normalisation, confirmations, timers, shopping list/todo, custom
  sentences and `intent_script`, `conversation/process`, `assist_pipeline/run` with Wyoming STT/TTS over TCP); exposure
  per entity (locks, garage doors and gates need a spoken yes; alarm panels never disarmed by voice); the app's Assist
  dialog (text, plus platform speech input on Android/iOS). Virtual entities for cover, fan, vacuum, valve, humidifier,
  water_heater, select, number, text, date/time/datetime, button, event, image, siren, lawn_mower, update, lock (code)
  and the manual alarm panel (PBKDF2-hashed per-user codes, lockout, arming/pending/trigger times), tile features and
  an `alarm-panel` card, a camera-motion → alarm blueprint. Media source: a local folder with traversal-safe browse,
  magic-byte MIME sniffing and 5-minute HMAC-signed URLs; `tts.speak` via Piper to speakers. Declarative plugins
  (manifest with permissions, Ed25519 signature against trusted keys, opt-in catalog, enable/disable/uninstall with
  cleanup, update entities) and the app's plugin store. Beyond HA: automation suggestions and energy insights from the
  recorder, presence-based scene suggestions, NL automation drafting into the editor (no LLM).
  Deviations: plugins are declarative only (no class loader, no subprocess plugins, by design); MQTT discovery for the
  new domains, openWakeWord, the phone as a satellite, platform TTS in the app and binary-frame audio for
  `assist_pipeline/run` (audio is base64 in `input.audio`) are open; Sonos/Cast browse shows the HomeCore media source,
  not the speakers' own favourites; repair flows cover failing integrations (retry) only.

## 6. Native / third-party dependencies

| Item | Approach | Needs |
|---|---|---|
| Z-Wave | zwave-js-server WS client | Sidecar + USB stick |
| Matter | python-matter-server WS client | Sidecar (SDK later) |
| HomeKit | HAP-Java + BouncyCastle | JVM, server only |
| Hue, Sonos, weather, calendar | Ktor HTTP/XML/SSE | None |
| Chromecast | CASTV2 + protobuf | JVM sockets |
| Voice | Wyoming client | Sidecars |
| Push | FCM/APNs or ntfy | External credentials |
| mDNS | JmDNS / NSD / NWBrowser | Platform APIs |
| SQLite | sqlite-jdbc | Bundled JNI |

Sidecars ship in `docker-compose.yml` profiles (`zwave`, `matter`, `voice`).

## 7. Beyond Home Assistant

1. One native app on Android, iOS, desktop and web.
2. Server-optional: the app is a hub itself and upgrades to a server without losing config.
3. Built-in camera stack incl. V720 and LawMate PV; server-side clip recording, motion events, timeline playback.
4. AI-assisted automation builder (reviewed YAML diffs, trace explainer, suggestions from history).
5. First-class Arabic/RTL with bilingual entity names.
6. Guided setup: onboarding wizard, one-QR pairing, plain-language health checks.
7. HA migration tool (import `.storage`, bridge HA entities).
8. Safety rails: dry-run/simulation, loop detection, rate limits, global pause.
9. Local-first mobile power features: offline cache, widgets, quick-settings tiles.
10. Honest quality labels per integration.

## 8. Cross-cutting rules

- `main` stays green on all targets: `:core:allTests :server:test :composeApp:assembleDebug :composeApp:wasmJsBrowserDistribution`.
- Core has no Compose or JVM-only code.
- Secrets never leave the server in WS payloads; redacted in logs.
- Security baseline: TLS option, rate limits, WS frame limits, CORS off by default, random webhook ids, argon2id, constant-time token compare.
- Performance target on a Pi 4: 500 entities, 20 changes/s, < 400 MB, 2 s recorder batches.
