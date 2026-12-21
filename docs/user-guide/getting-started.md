# Getting started

HomeCore can run in three ways. Pick one in **Settings, Hub**.

| Hub | Backend | When to use |
|---|---|---|
| Local Hub | The app itself talks to MQTT, Shelly, Tasmota, ESPHome, cameras, Hue, Cast, Sonos and others | One device, no server. The default when no hub is configured |
| HomeCore Server | A `:server` instance over its HA-compatible WebSocket | Several phones and tablets, always-on automations, history, backups |
| Home Assistant | An existing Home Assistant (host, port, API token) | You already run Home Assistant |

A "HomeCore Hub" (legacy REST) backend also exists for the older `/api/v1` contract; the server does not implement it yet.

## First run (Local Hub)

1. Install the app for your platform (see the `installation-*.md` files).
2. Open **Settings, Integrations** and add a device: MQTT broker, Shelly, Tasmota, ESPHome, a camera, Hue, Cast, Sonos, Weather or Calendar. See `integrations.md`.
3. Devices appear on **Home**. Cameras appear on **Cameras**.
4. Create automations in **Automations** and dashboards in **Dashboards**.

## Connect to a HomeCore server

1. Start the server (`../admin-guide/server-install.md`) and create the owner with the setup code.
2. In the app: **Settings, Hub, HomeCore Server**. Enter host and port (desktop can search the LAN with mDNS).
3. Either type the pairing code (or paste the `homecore://pair?...` text) and press **Pair**, or paste a long-lived token and press **Save**.
4. The app confirms the target address before it claims a pairing code. Check that it is your server.

An admin creates pairing codes (QR payload) from the server API (`POST /api/pairing/start`); a code is valid 5 minutes and works once.

## Connect to Home Assistant

Settings, Hub, Home Assistant: host, port (default 8123), long-lived access token, optional TLS.

## Language

Settings, Language and Layout: English or Arabic. Arabic switches the layout to right-to-left.

## Next

| Topic | File |
|---|---|
| Tabs and settings | `app-tour.md` |
| Cameras | `cameras.md` |
| Problems | `troubleshooting.md` |
