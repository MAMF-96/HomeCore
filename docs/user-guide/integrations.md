# Integrations

Add and edit integrations in **Settings, Integrations**. Integrations run inside the app (Local Hub) or on a HomeCore server (admin only there). The "New devices found" card lists Hue bridges, Cast devices and Sonos speakers found on your network; dismissed ones stay hidden.

| Integration | Host and port | Credentials | Notes |
|---|---|---|---|
| MQTT | broker, 1883 | optional user and password | Zigbee2MQTT, Tasmota, ESPHome and HA-discovery devices |
| Shelly | device IP, 80 | none | Gen1 and Gen2+ relays, plugs, dimmers |
| Tasmota (HTTP) | device IP, 80 | none | Plugs, bulbs, sensors |
| ESPHome | device IP, 80 | none | Needs `web_server` enabled on the node |
| IP camera, V720, PV camera | see `cameras.md` | | |
| Philips Hue | bridge IP, 443 | app key (from pairing) | Lights, rooms, scenes, motion, temperature, light level, battery, buttons |
| Google Cast | device IP, 8009 | none | Chromecast, Nest speakers, Android TV |
| Sonos | speaker IP, 1400 | none | Playback, volume, grouping |
| Weather (Open-Meteo) | label only | none | No API key |
| Calendar | URL | CalDAV user and password | iCal URL (read only) or CalDAV |
| Z-Wave (zwave-js) | server IP, 3000 | none | Needs a `zwave-js-server` sidecar |
| Matter | server IP, 5580 | none | Needs a `python-matter-server` sidecar |
| HomeKit Bridge | server only | setup code | Exposes HomeCore devices to Apple Home |

## MQTT, Shelly, Tasmota, ESPHome

Add the integration with the device or broker address. For MQTT, use the broker's user and password if it requires them. Devices that publish HA discovery messages appear automatically.

On a server, the same integrations can be declared in `data/integrations.json` (`../admin-guide/server-install.md`). Valid `kind` values: `MQTT`, `SHELLY`, `TASMOTA`, `ESPHOME`, `CAMERA`, `V720`, `PV_NOVATEK`.

## Philips Hue

1. Add Hue (or tap the discovered bridge) and enter the bridge IP.
2. Press **Pair**, then press the round link button on the bridge within 30 seconds.
3. The app stores the app key and pins the bridge's certificate on first use (trust on first use). If the certificate later changes, the connection fails with "certificate changed"; remove and add the integration again only if you replaced the bridge.

## Google Cast and Sonos

Add by IP or from discovery. Cast and Sonos appear as media players: play, pause, volume, mute, next, `play_media` with an http(s) URL. Sonos also supports grouping (join and unjoin). Cast uses unverified TLS because devices use self-signed certificates.

## Weather

Defaults to your home location. Options: latitude, longitude, `units=imperial`, `interval_min` (default 15, minimum 5). The `weather.get_forecasts` action returns daily or hourly forecasts for automations.

## Calendar

Choose mode `ical` (paste the feed URL; treated as a secret) or `caldav` (URL, user, password; optional calendar name). The calendar entity is on while an event runs. Automations can trigger at event start or end (`automations.md`). Recurrence support is limited (daily, weekly, monthly, yearly rules; no BYSETPOS).

## Z-Wave JS

Run `zwave-js-server` next to your USB stick, then add Z-Wave with its host and port. Admins can start and stop inclusion and exclusion from the integration's actions (S2 inclusion accepts a DSK PIN). The sidecar has no authentication: bind it to localhost or a private network only.

## Matter

Run `python-matter-server`, add Matter with its host and port (default 5580). Admins commission a device with its setup code. Locks accept an optional PIN.

## HomeKit Bridge

Server only, admin only, off by default. An admin enables it with the `homekit/configure` command (name, port default 51826, up to 150 exposed entities), then reads the setup code with `homekit/show_setup` and enters it in the Apple Home app. Supported: switch, light (brightness, color temperature), lock, cover, climate, motion and contact sensors, temperature and humidity sensors. Reset all controllers with `homekit/reset_pairings`. Run the server with host networking so mDNS works.

## Verification status

Hue (over real TLS), Cast, Sonos, CalDAV providers, Z-Wave, Matter and HomeKit pairing were not tested on real hardware. See `../RELEASE_NOTES.md`.
