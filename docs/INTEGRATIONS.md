# Native integrations (Phases 2a and 2b)

Philips Hue, Google Cast, Sonos, Open-Meteo weather and calendars (CalDAV / iCal); Z-Wave (zwave-js-server), Matter
(python-matter-server) and the HomeKit Bridge (server only). They live in `:core`
(`integration/hue|cast|sonos|weather|calendar|discovery|net|entity`) and run in the app's Local Hub and in `:server`. Each is an
`EntityIntegration`: it publishes real entities and services on the entity layer, and the same devices still appear as
`SmartDevice`s where that maps (lights, media players as switches) so the current UI keeps working. Without the entity layer
they use a private in-memory runtime, so the legacy path behaves the same.

Config is the usual `IntegrationConfig` (`kind`, `name`, `host`, `port`, `username`, `password`) plus `options` (string map).
Options named in `SECRET_OPTION_KEYS` (`url`, `token`, `app_key`) are credentials: the server lists them as `REDACTED`, and
sending the marker back keeps the stored value.

| Kind | host / port | credentials | options |
|---|---|---|---|
| `HUE` | bridge IP, 443 | `password` = app key | `fingerprint` (pinned SHA-256 of the bridge cert), `bridge_id`, `scheme=http` together with `allow_insecure_test=true` (simulator only; ignored unless `HOMECORE_ALLOW_INSECURE_TEST=1` is set in the process environment: server, desktop tests; never on iOS / web) |
| `CAST` | device IP, 8009 | none | none |
| `SONOS` | speaker IP, 1400 | none | none |
| `WEATHER` | host is a label (`api.open-meteo.com`), 443 | none | `latitude`, `longitude` (default: home location), `units=imperial` (default metric), `interval_min` (default 15, minimum 5), `scheme=http` (self-hosted Open-Meteo / simulator) |
| `CALENDAR` | derived from the URL | CalDAV `username` / `password` | `url` (secret), `mode=ical\|caldav`, `calendar` (CalDAV: display name when the account has several), `interval_min` (default 15, clamped to 1..1440) |
| `ZWAVE` | 3000 | none (zwave-js-server has no auth) | `scheme` (`ws` or `wss`), `path` (default `/`) |
| `MATTER` | 5580 | none | `scheme` (`ws` or `wss`), `path` (default `/ws`) |

## Hue

CLIP v2 over HTTPS with the `hue-application-key` header.

- **Pairing.** Press the bridge's link button, then call `LocalHubRepository.pairHue` (app: "Pair" in the add dialog or the
  discovery card; server: `homecore/integrations/hue_pair`). It polls `POST /api` (error 101 means "not pressed yet") for up to 30 s
  and returns the app key and the certificate fingerprint. The user is notified to press the button.
- **TLS pinning.** The bridge certificate is self-signed. The leaf certificate's SHA-256 is pinned on first use (trust on first use) and stored in
  `options.fingerprint`; later connections must match it and fail with "certificate changed" otherwise. There is no fallback to unverified TLS.
  `TlsPinPolicy` locks the first fingerprint atomically (concurrent handshakes cannot pin two certificates) and every later handshake of the
  same client must present it; pairing uses one policy for the whole link-button wait, so a bridge that swaps certificates mid-pairing is
  rejected. The hub stores a fingerprint learnt on first use in the stored config; `refresh()` restarts failed integrations from the stored
  config (not the running instance's), so a pin is never lost. A server `upsert` without `options`, or without `fingerprint` / secret keys in
  `options`, keeps the stored values; only an explicit empty string clears one.
- **Push.** `GET /eventstream/clip/v2` (SSE) is merged into the resource model; the full model is re-read every 5 minutes and after
  every reconnect (back-off 2 s to 30 s).
- **Entities.** Lights: `light.*` with brightness, `color_temp` / `xy`, effects (`effects_v2` or legacy `effects`), `rgb_color`, `hs_color`,
  `transition`, `flash`. Rooms and zones: a grouped light plus one `scene.*` per scene. Sensors: motion `binary_sensor`,
  temperature, illuminance (lux from the light level), battery, and one `event` entity per button.
- **Services.** `light.turn_on|turn_off|toggle` (PUT to the light or grouped_light, commands spaced 100 ms apart), `scene.turn_on`
  (recall; `dynamic: true` for the dynamic palette).
- **Button events.** The bus event `hue_event` with `type` (`initial_press`, `short_release`, `long_press`, ...), `subtype` (control
  number), `entity_id`, `device_id`; usable as an automation `event` trigger.

## Google Cast

mDNS `_googlecast._tcp`, then CASTV2 on port 8009: TLS, a 4-byte big-endian length prefix, protobuf `CastMessage` (hand-rolled
encoder/decoder in `CastProtocol`). Handshake: virtual connection to `receiver-0`, `GET_STATUS`; media transport connections are
opened per app. Heartbeat: `PING` every 5 s, the link is dropped after 3 silent intervals and reconnects with back-off.

Cast devices present self-signed certificates that cannot be validated, so the TLS layer does not verify them (documented trade-off;
nothing sensitive is sent beyond media URLs). One `media_player` entity per device: state, volume, mute, title/artist/album,
position, app. Services: `turn_off` (quit app), `media_play|pause|stop|next_track|previous_track|media_seek`, `volume_set|up|down`,
`volume_mute`, `play_media` (http/https URLs only; launches the Default Media Receiver, `LOAD`s with a content type guessed from the URL).

## Sonos

UPnP / SOAP on port 1400 (`AVTransport`, `RenderingControl`, `ZoneGroupTopology`). State is polled every 3 s (GENA event
subscriptions are not implemented). One `media_player` per speaker with state, volume, mute, title/artist/album (from DIDL-Lite),
position and group members. Services as for Cast plus `media_player.join` / `unjoin` (via `x-rincon:` URIs and
`BecomeCoordinatorOfStandaloneGroup`) and `play_media` (`SetAVTransportURI` + `Play`).

## Weather (Open-Meteo)

`GET /v1/forecast` (current, 48 hourly, 7 daily; `timezone=auto`) every `interval_min` (default 15). Entities: `weather.<name>` with
HA attributes (temperature, humidity, pressure, wind, cloud coverage, apparent temperature) and the conditions mapped from WMO
codes, plus `sensor.*` entities for temperature, humidity, wind speed, pressure, ...

Service `weather.get_forecasts` (`type: daily|hourly`) returns `{<entity_id>: {forecast: [...]}}`; use it with `response_variable`
in automations or `return_response` over the WebSocket.

## Calendar

- **iCal URL** (`mode=ical`): read-only feed; `webcal://` is rewritten to `https://`. The URL is a secret (feeds often carry a token) and is never logged.
- **CalDAV** (`mode=caldav`): PROPFIND to find the calendar (the URL itself, or the account's calendar home), REPORT `calendar-query`
  with a time range, PUT to create events. Digest authentication is preferred when the server asks for it (shared `DigestAuth`), else Basic.
  Server-supplied hrefs on another host are refused so credentials never leave the configured host.
- **Recurrence.** `RRULE` FREQ DAILY / WEEKLY / MONTHLY / YEARLY with INTERVAL, COUNT, UNTIL, BYDAY (also `1MO`, `-1FR`), BYMONTHDAY,
  BYMONTH; `EXDATE`, `RDATE`, `RECURRENCE-ID` overrides, `TZID` time zones, all-day events, `DURATION`. Not supported: BYSETPOS,
  BYWEEKNO, BYYEARDAY, sub-daily frequencies.
- **Entity.** `calendar.<name>`: `on` while an event is running, with the current (or next) event in `message`, `start_time`,
  `end_time`, `location`, `description`, `all_day`. The fetch window is 7 days back to 60 days ahead.
- **Services.** `calendar.get_events` (`start_date_time` + `end_date_time`, or `start_date_time` + `duration`, or just `duration`) answers
  `{<entity_id>: {events: [{summary, start, end, ...}]}}`; `calendar.create_event` (`summary`, `start_date_time`/`end_date_time` or
  `start_date`/`end_date`, `description`, `location`; CalDAV only).
- **Trigger.** `trigger: calendar` with `event: start|end` and `offset` (see `docs/AUTOMATIONS.md`). It calls `calendar.get_events` on the
  entity, so any calendar integration works; it re-reads at least every 5 minutes and does not fire for events already past when it attached.
- **Limits.** `get_events` answers at most 1000 events and 1 MiB (`truncated: true` when cut), descriptions are cut at 1000 characters, and a
  CalDAV query outside the cached window is single-flight and allowed at most once per 30 s per calendar. RRULE expansion shares one
  iteration budget across all events (200 000 periods), enters rules without `COUNT` near the requested window, and keeps at most 1000
  `EXDATE` / `RDATE` values. `BYMONTH` outside 1..12, `BYMONTHDAY` outside ±1..31 and `BYDAY` ordinals outside ±1..53 skip the event.

## Z-Wave (zwave-js-server)

Connects to a running `zwave-js-server` (the sidecar that owns the USB stick), default `ws://host:3000`. Code:
`integration/zwave` (`ZwaveIntegration`, `ZwaveClient`, `ZwaveProtocol`, `ZwaveEntities`) and `integration/net/JsonSocket`.

- **Handshake.** The server's version message is read, the schema is negotiated (`minSchemaVersion` must be at most 40), then
  `initialize`, `start_listening` returns the node list. Node, value and status events keep the entities current; a node
  added or removed, or a value added or removed, triggers a full resync. Reconnects back off from 1 s to 30 s.
- **Entities.** Multilevel switch becomes a `light` (brightness, RGB when the node has Color Switch), binary switch a `switch`,
  door lock a `lock` (`currentMode`), thermostat mode a `climate` (setpoints 1 and 2), multilevel sensors and meters a `sensor`,
  binary sensors (motion, door, moisture, smoke) a `binary_sensor`, battery a `sensor`. A dead node is `unavailable`.
- **Services.** `switch`, `light`, `lock` and `climate` services (registered per integration, so a second Z-Wave integration
  never overwrites or removes the first one's). There is no global `zwave_js.*` service. A write updates the mirrored current
  value straight away, so the UI does not wait for the next report. Bursts of events are coalesced: structure events cause one
  resync (250 ms debounce), value updates one entity rebuild (100 ms). Command results never wait on the event queue; when the
  queue overflows, events are dropped and the network is re-read.
- **Admin actions** (through `homecore/integrations/action`, admin only): `start_inclusion {dsk_pin?}`, `enter_dsk_pin {dsk_pin}`,
  `stop_inclusion`, `start_exclusion`, `stop_exclusion`, `refresh_node {node_id}`, `set_value {node_id, command_class, endpoint?,
  property, property_key?, value}` (only values the node dump marks writeable, of the right type) and `refresh_value` (same
  value id, answered with `node.poll_value` for that one value). Non-admins get `unauthorized` for all of them.
- **S2 inclusion.** `start_inclusion` uses the default strategy. The controller's `grant security classes` callback is answered by
  granting the requested classes. For `validate dsk and enter pin`, give `dsk_pin` (the first 5 digits of the DSK printed on the
  device) at start, or call `enter_dsk_pin` while the node waits; without a PIN the inclusion is aborted after 120 s. The PIN is
  never logged.
- **Not verified.** Sensor property naming, the colour property numbering and the setpoint keys follow the zwave-js command
  classes as recalled; no real stick or node was used.

**Sidecar exposure.** `zwave-js-server` and `python-matter-server` have no authentication. Bind them to localhost or to the private
Docker network only (for example `127.0.0.1:3000:3000` and `127.0.0.1:5580:5580` in compose, or `network_mode: host` with the
firewall closed to the LAN), and never publish their ports. Anyone who reaches them can open the locks.

## Matter (python-matter-server)

Connects to a `python-matter-server`, default `ws://host:5580/ws`. Code: `integration/matter` (`MatterIntegration`,
`MatterClient`, `MatterProtocol`, `MatterEntities`). Schema 11 is the highest version accepted; a server that needs more is refused.

- **Entities.** OnOff endpoints become a `switch`, or a `light` when LevelControl or ColorControl is present; DoorLock a `lock`;
  WindowCovering a `cover` (position is 100 minus the lift percentage); Thermostat a `climate` (system mode and setpoints);
  TemperatureMeasurement and RelativeHumidity a `sensor`; OccupancySensing a motion `binary_sensor`; BooleanState a door or window
  `binary_sensor`; a battery PowerSource a `sensor`. Endpoint 1 keeps the plain name; other endpoints get an `-epN` suffix.
- **Services.** Light and switch (On, Off, Toggle, level and colour temperature), lock, cover (open, close, stop, go to
  percentage) and climate (system mode, heat and cool setpoints in centi-degrees).
- **Locks.** `LockDoor` and `UnlockDoor` are sent with `timed_request_timeout_ms` 10000. An optional `code` (4 to 10 digits) is sent as
  the `PINCode` octet string. Attribute bursts cause one entity rebuild per 100 ms.
- **Admin actions:** `commission {code}` (Matter setup code, 180 s timeout) and `remove_node {node_id}`.
- **Not verified.** The WindowCovering percent attribute and the commissioning payload are as recalled; no Matter device was used.

## HomeKit Bridge (server only)

Exposes chosen HomeCore entities to Apple Home over HAP (HomeKit Accessory Protocol over IP). Code:
`server/src/main/kotlin/com/homecore/server/homekit` (`HomeKitBridge`, `HapServer`, `HapCrypto`, `Srp`, `HapFramer`, `Tlv8`,
`HapAccessories`). The bridge is off until an admin enables it. Admin commands are in `docs/SERVER.md`.

- **Pairing.** Pair-setup is SRP-6a (3072-bit group, SHA-512) with the setup code, then Ed25519 identities. Pair-verify is
  X25519, Ed25519, HKDF-SHA512 and ChaCha20-Poly1305. Encrypted frames carry at most 1024 bytes each. Only the JDK's
  X25519, Ed25519 and ChaCha20 are used; no HAP-Java or BouncyCastle.
- **Accessories.** Bridge (aid 1) plus one accessory per exposed entity: `switch` (outlet/switch), `light` (On, Brightness,
  ColorTemperature), `lock`, `cover` (window covering), `climate` (thermostat), `binary_sensor` (motion, contact) and `sensor`
  (temperature, humidity). Hue and saturation are not exposed. Characteristic reads and writes go through the entity layer, and
  `EVENT/1.0` pushes state changes to subscribed controllers.
- **Session keys.** The accessory decrypts with `Control-Write-Encryption-Key` (controller to accessory) and encrypts with
  `Control-Read-Encryption-Key` (accessory to controller), HAP R2 section 6.5.2. Bytes that arrive in the same read as the
  pair-verify M3 are never run as requests: the connection is closed after M4.
- **Limits.** At most 8 connections, 64 KiB request bodies, 8 KiB headers, 64 writes per request, 256 event subscriptions per
  connection, 16 pairings and a 90 s idle timeout. A connection must finish pair-verify within 10 s; each address may hold 3
  unverified connections (the oldest is evicted) and a full table evicts its oldest unverified connection. Only one connection
  at a time may run pair-setup (the others get Busy). Pair-setup is refused after 100 failed proofs (including malformed SRP `A`)
  until `homekit/reset_pairings`. Pairing comparisons are constant-time.
- **Pairings.** Removing or resetting a pairing closes that controller's sessions, and every request re-checks the pairing. Removing
  the last admin removes every pairing. Adding an id that exists with a different key is refused; the same key only updates
  permissions.
- **Writes.** Values are checked against the characteristic's format, min and max (a lock target is the integer 0 or 1 only); a
  bad value answers HAP status -70410, an unknown characteristic -70409, a read-only one -70404. Subscribing needs an existing
  characteristic with notification support (-70406 otherwise). Changes are pushed in batches every 100 ms.
- **State.** `data/homekit.json` (mode 0600, written atomically: temp file, fsync, atomic move, directory fsync) holds the accessory's
  Ed25519 keys, the setup code and setup id, the pairings and the exposed entities. The setup code is shown only to an admin
  (`homekit/show_setup`) and is never logged. A corrupt file is copied to `homekit.json.corrupt`, the bridge stays disabled
  (`homekit/status` carries `error`) and the file is never overwritten; fix or delete it and restart. `homekit/configure` saves
  `enabled` only after the bridge started (a busy port leaves the old state in place). The config number wraps from 65535 to 1.
- **mDNS.** `_hap._tcp` via JmDNS with the TXT records `c#`, `ff`, `id`, `md`, `pv`, `s#`, `sf`, `ci` and `sh`.
- **Not done.** HomeKit Controller (the reverse direction), Hue and saturation, and camera or media accessories.
- **Not verified.** Not paired with Apple Home or any other controller. The SRP and pair-verify flows are tested against an
  in-process controller client built from the same spec, so they check self-consistency, not interoperability. The `X-HM://`
  setup URI bit layout is from the HAP spec as recalled and is untested.

## Discovery

`NativeDiscovery` (in `LocalHubRepository.discover()` and the `NetworkDeviceScanner`): mDNS `_hue._tcp` and `_googlecast._tcp`
(hand-rolled DNS over UDP 224.0.0.251:5353 with the unicast-reply bit), SSDP M-SEARCH for Sonos (`ZonePlayer:1`, the device
description is fetched for the room name, all speakers in parallel under one 6 s budget; the SSDP `LOCATION` host must be the host that
sent the reply) and for Hue (`IpBridge`). If no Hue bridge answered locally, `https://discovery.meethue.com`
is asked as a fallback, only for scans the user started (the discovery dialog, `homecore/integrations/discover`; never the background
scanner) and for private IPv4 answers only; it sends nothing but the public IP the request comes from. Names from the network are stripped
of control characters and capped before they reach lists and notifications. The server's discover command gives up after 20 s. Devices already added
(same kind and host) and dismissed ones are hidden. The app scans in the foreground (`NetworkDeviceScanner`, shares the camera
discovery settings and dismiss list), shows a "New devices found" card on the integrations screen, and posts a system notification
through `SystemNotifier`. Server: `homecore/integrations/discover`.

## Security

- Secrets are never logged: app keys, passwords and secret option values (`url`, `token`, `app_key`) are redacted from log lines and error
  messages (`redactSecrets`), and from `integrations/list`.
- Hue TLS is pinned (trust on first use); Cast TLS is unverified by necessity; Sonos is plain HTTP on the LAN (the protocol has no TLS).
- Every network call has a timeout. Response sizes are capped (HTTP 1 MiB by default, 2 to 8 MB for large reports, 4 MB for the Hue model).
  Parsers are bounded: XML (`MiniXml`) refuses DOCTYPE/entities, input over 1 MiB (200 KB for DIDL), more than 64 levels or 50 000 nodes;
  iCal 5 MB, 5 000 events and 5 000 occurrences per expansion; Cast frames 128 KiB; Hue 5 000 resources; mDNS 400 records per packet.
- Redirects are followed by hand (the HTTP client never follows them), at most 3, only within the same origin (scheme, host and port), never
  to a weaker scheme, and with `Authorization` and every custom credential header (`hue-application-key`, `x-api-key`, ...) dropped on each
  hop. Every call carries its own timeouts, so the shared client's defaults cannot cut an integration's budget.
- Cast and Sonos `play_media` accept http(s) URLs only; Hue resource ids are validated before they go into a request path.
- Sonos hosts (the configured one, ZoneGroupState `Location`s) must be an IPv4 address or a plain host name (no userinfo, path, query);
  `media_player.join` accepts only entities of a running Sonos integration and uses the host configured for it.
- Redaction (`redactSecrets`, server `Redaction`) covers the URL actually requested (also the `webcal://` to `https://` rewrite), query
  parameters such as `token`, `key`, `auth`, `authsig`, `sig`, `signature`, `x-amz-signature`, `x-amz-credential`, and Google's
  `/private-<token>/` iCal paths. `media_content_id` and `entity_picture` attributes carry no query string.

## Not verified on real hardware

Z-Wave, Matter and the HomeKit Bridge (Phase 2b) were tested only against in-process fakes and recorded frames; see each section
above for what is still open.

Only simulators and recorded fixtures were used (`tools/localhub-sim/fake_lan.py`: Hue bridge over HTTP, Sonos SOAP, Open-Meteo, iCal).
Not exercised against the real thing: Hue over real pinned TLS (CIO / OkHttp / Darwin pinning paths), real Cast devices (TLS 8009,
LOAD flows), real Sonos players (grouping, GENA), CalDAV servers (Nextcloud, iCloud, Google) and the online Open-Meteo API. The
Android, iOS and wasm actuals are compiled but never run.

## Notify platform (Phase 4)

Targets: persistent notification, mobile push (app WebSocket, no FCM/APNs), SMTP (STARTTLS, no downgrade, header
injection rejected), generic webhook, ntfy, telegram. Tested only against in-process fakes (SMTP server, webhook), not real
providers.

## Wyoming (Phase 5, server)

Speech to text (`wyoming-faster-whisper`, port 10300) and text to speech (`wyoming-piper`, port 10200) over TCP. The
endpoints are set by an admin in the Assist settings (System → Assist); nothing else can point the server at a speech
service (plugins only offer endpoints). Framing: JSON header line with `data_length` / `payload_length`, then data and
payload; limits and timeouts as in `docs/SERVER.md`. Tested against a fake Wyoming server, not against real sidecars.

## Plugins (Phase 5, server)

Declarative bundles of blueprints, dashboards, card presets, template sensors, virtual entities, Assist sentences, REST
polling and (operator opt-in) command-line sensors. Ed25519 signatures are checked with the JDK against admin-trusted
publisher keys; the catalog is off until an admin sets an https index URL. See `docs/SERVER.md` "Phase 5".
