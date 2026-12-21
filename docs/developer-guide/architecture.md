# Architecture

Detailed server design: `../ARCHITECTURE-SERVER.md`. This page is the map.

## Modules

| Module | Targets | Contents |
|---|---|---|
| `:core` | Android, desktop JVM, iOS, wasmJs | Package root `com.homecore.smarthome`: `model`, `integration`, `automation`, `template`, `yaml`, `dashboard`, `hub`, `assist`, `system`, `plugins`, `repository`, `history`, `discovery`. No Compose |
| `:composeApp` | Android, iOS (x64, arm64, simulator), desktop JVM, wasmJs | `ui/**` (Compose screens), `platform/**`, `presentation/` (`SmartHomeViewModel`, `AppTab`), `di/AppContainer`. Source sets: `commonMain`, `nonWebMain` (raw TCP via ktor-network), `androidMain`, `iosMain`, `desktopMain`, `wasmJsMain` |
| `:server` | JVM 21 | Ktor (Netty) server, recorder (SQLite), auth, backup, notify, media, plugins, HomeKit, mDNS |

Versions: Kotlin 2.1.21, Compose Multiplatform 1.8.2, Ktor 3.1.3, AGP 8.7.3 (`gradle/libs.versions.toml`). Android minSdk 26, targetSdk 35; iOS 17.

## Layers

```
UI (composeApp)          Dashboards, Home, Cameras, Automations, System ...
   |  SmartHomeRepository (legacy devices)      HubApi (entities, automations, dashboards)
   v
Backends (DynamicSmartHomeRepository)
   LOCAL_HUB | HOME_ASSISTANT | HOMECORE_HUB | HOMECORE_SERVER
   |                                       |
   v                                       v
LocalHubRepository  --- entity layer ---  ServerSmartHomeRepository -- WebSocket --> :server
 (app is the hub)                                                         |
   |                                                                      v
Integrations (EntityIntegration)                           same core engine in the server
```

## Entity layer

`EntityRuntime` holds an `EventBus`, `StateMachine`, `ServiceRegistry` and registries (areas, floors, devices, entities, labels). An `EntityState` has `entityId`, `state`, attributes, timestamps and a `Context`. Legacy `Integration`s are adapted into entities (`LegacyIntegrationBridge`) and entities are projected back to `SmartDevice` so older UI keeps working.

## Integrations

`IntegrationConfig` (`kind: IntegrationKind`, `host`, `port`, `username`, `password`, `options`) creates an integration that publishes entities and services. Kinds: `MQTT, SHELLY, TASMOTA, ESPHOME, CAMERA, V720, PV_NOVATEK, HUE, CAST, SONOS, WEATHER, CALENDAR, ZWAVE, MATTER`. Secret option keys (`url`, `token`, `app_key`) are redacted on listing. See `../INTEGRATIONS.md`.

## Automation engine

`AutomationSystem` bundles automations, scripts, scenes, blueprints, helpers, traces, webhooks, home location and `sun.sun`, persisted through a `KeyValueStore`. Config is HA YAML parsed by an in-repo `Yaml` subset parser; templates run in a sandboxed Jinja subset. See `../AUTOMATIONS.md`.

## Hub API

`HubApi` (`:core/hub`) is what the UI uses: `ServerHubApi` over the server WebSocket, `LocalHubApi` over the Local Hub's entity layer, or the app's own `AppWorkspace` fallback. The wire protocol is in `api.md`.

## Server

`Main.kt` loads `ServerConfig.fromEnv()`, applies a staged restore, opens stores, issues the setup code, starts the recorder, mDNS, HomeKit and Netty. Routes: `api/Rest.kt` (REST), `api/WebSocketApi.kt` (`/api/websocket`) with command handlers in `WsCommands.kt`, `AutomationApi.kt`, `LovelaceApi.kt`, `SystemCommands.kt`, `Phase5Commands.kt`. Commands that need an admin are listed in `ADMIN_COMMANDS`, `PHASE4_ADMIN_COMMANDS`, `PHASE5_ADMIN_COMMANDS` and `FeatureApi.ADMIN`. A restore exits with status 3 (`RESTART_EXIT_CODE`).

## Platform notes

Raw TCP integrations (V720, PV, MQTT) compile in `nonWebMain` (Android, desktop, iOS) and are unavailable on wasm. The Android, iOS and wasm actuals compile but were not exercised at runtime in CI.
