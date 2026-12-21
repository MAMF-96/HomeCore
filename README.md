# HomeCore

HomeCore is a Kotlin Multiplatform smart-home app and a headless server. It is an alternative to Home Assistant that
speaks Home Assistant's WebSocket protocol, uses its YAML formats for automations and dashboards, and runs the same
engine inside the app ("Local Hub") or on a server (`:server`).

| Module | What it is |
|---|---|
| `:core` | Entity layer, integrations, automation engine, templates, dashboards model, Assist, plugins (no UI) |
| `:composeApp` | Compose Multiplatform app: Android, iOS, desktop (Windows, macOS, Linux), web (wasm) |
| `:server` | Headless Ktor server: HA-compatible WebSocket and REST API, recorder, backups, HomeKit bridge |

The folder `src/` (a React app) is unrelated to HomeCore and is not documented here.

## Features compared with Home Assistant

| Area | HomeCore | Home Assistant |
|---|---|---|
| App and server | One codebase; app can be its own hub (Local Hub) or a client of a HomeCore server | Server plus separate companion apps |
| Protocol | HA WebSocket and REST subset (`docs/developer-guide/api.md`) | Full |
| Automations | HA-format YAML, block editor, traces, blueprints, scripts, scenes, helpers | Same formats, larger trigger and condition set |
| Templates | Sandboxed Jinja subset | Full Jinja |
| Dashboards | 20 card types plus map, logbook, statistics, energy, alarm panel; visual editor | Many more card types and custom cards |
| Integrations | MQTT, Shelly, Tasmota, ESPHome, IP/ONVIF/MJPEG cameras, V720, PV (Novatek), Hue, Cast, Sonos, Open-Meteo, calendar, Z-Wave JS, Matter, HomeKit bridge | Thousands |
| Voice | Assist in English and Arabic, Wyoming STT/TTS | Assist in many languages |
| Arabic and RTL | Full UI in Arabic with right-to-left layout | Partial |
| Platforms | Android, iOS, Windows, macOS, Linux, web, Docker server | Server plus Android and iOS apps |
| Maturity | New; most integrations tested only against simulators | Production grade |

Not hardware-verified: see `docs/RELEASE_NOTES.md`.

## Screenshots

Screenshots are produced by the desktop screenshot tests (`docs/developer-guide/testing.md`). Put images in
`docs/images/` and link them here. No images are committed yet.

## Quick start

| Platform | Steps |
|---|---|
| Android | Install `HomeCore-<version>-debug.apk` (`docs/user-guide/installation-android.md`) |
| iOS | Unsigned `.ipa`, sideload with xtool, AltStore or Sideloadly; or the simulator `.app.zip` (`docs/user-guide/installation-ios.md`) |
| Windows | Run the `.msi` or `.exe` (`docs/user-guide/installation-windows.md`) |
| macOS | Open the `.dmg`, right-click Open (`docs/user-guide/installation-macos.md`) |
| Linux | `.deb`, `.rpm`, portable `.tar.gz` or uber jar with JDK 21 (`docs/user-guide/installation-linux.md`) |
| Web | Unzip `HomeCore-<version>-web.zip` and serve it (`docs/user-guide/installation-web.md`) |
| Server | `./gradlew :server:installDist` or Docker (`docs/admin-guide/server-install.md`) |

Downloads are on the GitHub Releases page. Builds are debug or unsigned; read `docs/RELEASE_NOTES.md` first.

## Documentation

Start at `docs/README.md`. Arabic quick start: `docs/ar/README.md`.

## License and contributing

See `docs/developer-guide/contributing.md`.
