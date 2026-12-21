# HomeCore 1.0.0

First release of the HomeCore app (Android, iOS, Windows, macOS, Linux, web) and the HomeCore server.

## Downloads

| Platform | File |
|---|---|
| Android | `HomeCore-1.0.0-debug.apk` (debug-signed) |
| iOS | `HomeCore-1.0.0-ios-unsigned.ipa`, `HomeCore-1.0.0-ios-simulator.app.zip` |
| Windows | `HomeCore-1.0.0-windows-x64.msi`, `.exe`, `-uber.jar` |
| macOS | `HomeCore-1.0.0-macos-<arch>.dmg`, `-uber.jar` |
| Linux | `.deb`, `.rpm`, `-portable.tar.gz`, `-uber.jar` |
| Web | `HomeCore-1.0.0-web.zip` |
| Server | `HomeCore-server-1.0.0.zip`, `.tar` |
| Checksums | `SHA256SUMS.txt` |

Install guides: `docs/user-guide/installation-*.md`. Server: `docs/admin-guide/server-install.md`.

## Features by phase

| Phase | Features |
|---|---|
| Base app | Local Hub (MQTT, Shelly, Tasmota, ESPHome), IP/ONVIF/MJPEG cameras, V720 (AP mode, PTZ, SD card, talk-back, capture), LawMate PV Novatek and HiSilicon cameras, Home Assistant and HomeCore server backends, English and Arabic with RTL, voice input |
| Server (M0) | Headless `:server`: HA-compatible WebSocket and REST API, users and tokens, onboarding setup code, QR pairing, mDNS, recorder and history, Docker image |
| 1 | Automation engine: HA-format automations, scripts, scenes, blueprints, 14 helper types, sandboxed templates, traces |
| 2a | Integrations: Philips Hue (pinned TLS, push), Google Cast, Sonos, Open-Meteo weather, iCal and CalDAV calendar, network discovery |
| 2b | Z-Wave JS and Matter server clients, HomeKit bridge (HAP) |
| 3 | Dashboards with visual card editor (20 card types), automation block editor, helpers UI, developer tools |
| 4 | Backup and restore (AES-256-GCM, scheduled), presence and zones, notifications (persistent, mobile via WebSocket, SMTP, webhook, ntfy, Telegram), logbook, statistics and energy, registry UI, system health and repairs, remote access with identity-verified address switching |
| 5 | Assist in English and Arabic with exposure and confirmations, Wyoming STT and TTS, todo and shopping list, media browsing, manual alarm panel and locks with codes and lockouts, more entity domains, plugins (signed manifests, consent), suggestions |

## Known limitations

- Builds are debug or unsigned: Android debug key, iOS unsigned, Windows and macOS installers not signed or notarized.
- No FCM or APNs: mobile notifications arrive only while the app is connected.
- No per-platform location provider; no QR scanner in the app (type or paste the pairing payload); mDNS server browsing is desktop only.
- Cameras whose URLs carry credentials do not play through a server hub (the server redacts them).
- Dashboards: no picture-elements, webpage cards, themes or kiosk mode.
- Calendar recurrence: no BYSETPOS, BYWEEKNO, BYYEARDAY or sub-daily rules. No blueprint import by URL.
- No `homecore.yaml` loader, no legacy `/api/v1` facade, no per-area ACLs, refresh tokens do not rotate.
- The Docker image was not built in CI.
- Android, iOS and wasm code compiles but was not run in CI.
- Free Apple ID sideloads expire after 7 days.

## Not hardware-verified

Only **V720 live view** was verified on a real device. Everything else was tested against simulators, in-process fakes or recorded fixtures:

| Area | Tested with |
|---|---|
| V720 talk-back, SD card, PTZ, settings | Protocol analysis and simulator. Talk-back may not work on IDs starting with 22 |
| PV (Novatek, HiSilicon) cameras | Simulator, protocol notes |
| Hue over real pinned TLS | HTTP simulator and fixtures |
| Cast, Sonos | Simulator and fixtures; real devices untested |
| CalDAV (Nextcloud, iCloud, Google), online Open-Meteo | Simulator |
| Z-Wave, Matter | In-process fakes and recorded frames; no stick or device |
| HomeKit bridge | Self-consistency tests against an in-process controller; never paired with Apple Home |
| Notifications (SMTP, ntfy, Telegram, webhook) | In-process fakes |
| Wyoming STT and TTS | Fake server |
| iOS, web, Android UI at runtime | Compiled, not run in CI |

## Upgrade notes

First release; no migration. See `docs/admin-guide/upgrade.md` for later versions.

Checksums: verify with `sha256sum -c SHA256SUMS.txt --ignore-missing`.
