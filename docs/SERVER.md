# HomeCore server

The `:server` module runs the HomeCore Local Hub headless: the same engine the app embeds, on the entity layer, with
no UI. It exposes an HA-compatible WebSocket API and a REST facade. Design and roadmap: `docs/ARCHITECTURE-SERVER.md`.

## Run from source

```sh
./gradlew :server:installDist
HOMECORE_DATA=./data server/build/install/server/bin/server
```

| Variable | Default | Meaning |
|---|---|---|
| `HOMECORE_DATA` | `./data` | Data dir: `server.auth.json`, `server.tokens.json`, `setup_code.txt` (only until onboarding), `integrations.json` (input), hub state and registries |
| `HOMECORE_HOST` | `0.0.0.0` | Bind address |
| `HOMECORE_PORT` | `8123` | HTTP and WebSocket port |
| `HOMECORE_LOCATION_NAME` | `Home` | Reported by `get_config` / `GET /api/config`, and the mDNS instance name |
| `HOMECORE_ALLOW_INSECURE_TEST` | unset | `1` lets a Hue integration with `options.scheme=http` + `allow_insecure_test=true` use plain http (simulator / tests only) |
| `HOMECORE_MDNS` | on | `0`/`false`/`off` stops advertising `_homecore._tcp` over mDNS |
| `HOMECORE_RECORDER_KEEP_DAYS` | `10` | Days of history kept in `data/homecore.db`; `0` disables the recorder |
| `HOMECORE_PUBLIC_HOST` | this machine's LAN address | Host written into pairing QR payloads (set it when the server sits behind NAT or a proxy). The `Host` header of a request is never used |
| `HOMECORE_LATITUDE` / `HOMECORE_LONGITUDE` / `HOMECORE_ELEVATION` | unset / unset / `0` | Default home location for sun triggers, conditions and `sun.sun` (until set with `config/core/update`) |
| `HOMECORE_TIME_ZONE` | system zone | IANA zone the automation engine uses for times (`Europe/Amsterdam`) |
| `HOMECORE_TRUSTED_PROXIES` | empty | Comma list of proxy IPs or CIDR ranges (`172.30.0.0/24`) whose `X-Forwarded-For` is believed for rate limits. Loopback is always believed; the rightmost address that is not a listed proxy counts as the client |

`GET /healthz` answers `{"status":"ok","version":"…"}` without authentication.

## Setup code and owner token

Onboarding is protected by a one-time **setup code**. While no user exists, the server writes a random code to
`data/setup_code.txt` (mode `0600`) and prints that path; the code itself is echoed only when the server runs on an
interactive console, never into `docker logs`. Onboarding must send it as `setup_code`. The file is deleted once the
owner exists, and a leftover file is removed at the next start after onboarding. Only the SHA-256 of the code is kept in
memory; a restart before onboarding issues a new code.

The legacy `owner` token still works: it is written to `data/owner_token.txt` (mode `0600`) on the first start, and it
is accepted as a Bearer credential for onboarding in place of the setup code. Only the path is printed, so the token
never reaches the logs. Read the file, store the token in a password manager and delete the file. Only the SHA-256 is
kept in `data/server.tokens.json`. If the token is lost, stop the server, delete `data/server.tokens.json` and start
again: a new owner token is written (this invalidates every earlier token). A corrupt token file stops the server with
an explicit error instead of silently resetting.

The data directory is created `0700` and its files `0600` (where the filesystem supports POSIX permissions); keep it
out of backups you share and out of version control (`/data/` and `/server/data/` are in `.gitignore`).

## Users, onboarding and tokens

On a fresh install create the owner (allowed only while no user exists, with the setup code; afterwards it answers `403`):

```sh
curl -s -X POST -H "Content-Type: application/json" \
     -d '{"name":"Alice","username":"alice","password":"a long passphrase","client_id":"http://cli/","setup_code":"<from data/setup_code.txt>"}' \
     $HC/api/onboarding/users                                     # {"auth_code":"…"} (single use, 10 min)
curl -s -d grant_type=password -d username=alice -d "password=a long passphrase" -d client_id=http://cli/ \
     $HC/auth/token        # {"access_token":"…","token_type":"Bearer","expires_in":1800,"refresh_token":"…"}
curl -s -d grant_type=refresh_token -d refresh_token=<REFRESH> -d client_id=http://cli/ $HC/auth/token
curl -s -d token=<REFRESH> $HC/auth/revoke                         # revokes it and its access tokens
```

`/auth/token` also takes `grant_type=authorization_code` (`code` from onboarding). Access tokens live 30 minutes and are
kept in memory only (after a restart, use the refresh token). A refresh token unused for 90 days expires. Five failed
sign-ins in a row block that username with exponential back-off (30 s, doubling, at most 15 minutes); a success resets
it. Long-lived tokens come from the WebSocket command `auth/long_lived_access_token` (`client_name`, optional `lifespan`
in days, default 3650); each user may hold 50 of them. Users and token hashes are in `data/server.auth.json`: passwords
as salted PBKDF2-HMAC-SHA256 (310 000 iterations), tokens as SHA-256 only. Login, onboarding and revoke are limited to
10 attempts per minute per client address (`429`).

Token management over the WebSocket: `auth/list_tokens` lists tokens without their secrets (an owner sees all, anyone
else their own); `auth/revoke_token` `{token_id}` revokes one (an owner may revoke any, others only their own). `POST
/auth/revoke` with `token` revokes an access, refresh or long-lived token. Every open WebSocket session that uses a
revoked token is closed with `auth_invalid`. An open session re-checks its token before each command and every 60 s, so
expiry and disabling take effect too.

Roles: `owner` (the onboarded user), `admin`, `user`. Only owner/admin may run `homecore/integrations/*`,
`homecore/users/*` and `POST /api/pairing/start`; a `user` gets `unauthorized` (WebSocket) or `403` (REST). Users are
added with `homecore/users/create` (`username`, `password`, `name`, `role` = `user`|`admin`; only the owner creates admins)
and listed with `homecore/users/list`. The owner token from `owner_token.txt` keeps working and acts as the owner; once
a user exists no new owner token is created at start.

## QR pairing

```sh
curl -s -X POST -H "Authorization: Bearer $TOKEN" $HC/api/pairing/start
# {"code":"7K2Q-M9XA","payload":"homecore://pair?host=192.168.1.5&port=8123&code=7K2Q-M9XA","expires_at":"…"}
curl -s -X POST -H "Content-Type: application/json" -d '{"code":"7K2Q-M9XA","device_name":"Pixel"}' $HC/api/pairing/claim
# {"access_token":"<long-lived token>","token_type":"Bearer",…}
```

Show `payload` as a QR code (or read the code out). A code is valid 5 minutes, works once (case, spaces and dashes are
ignored) and gives a long-lived token of the admin who started the pairing. The claim may pass `"role"` (`user` by
default, or `admin`/`owner` when the starter has that role; never more than the starter has). Paired tokens last one
year. The code is used up only once the token exists: a claim refused for the token cap leaves it valid. Claims are
limited to 5 per minute per address; failed claims are limited to 30 per minute overall. The app's Settings → HomeCore
Server asks for confirmation of the target address before it claims a code.

## Discovery (mDNS)

The server advertises `_homecore._tcp` (TXT `version`, `path=/api/websocket`, `name`) on its first LAN IPv4 interface
with JmDNS. Failure is logged and ignored. In Docker it needs `network_mode: host` (the compose file uses it).

## History (recorder)

State changes and other bus events are written to `data/homecore.db` (SQLite, WAL) in batches by one writer coroutine
(at most one commit per second). Schema v1: `states_meta`, `state_attributes` (deduplicated JSON), `states`,
`event_types`, `events`; timestamps are epoch seconds as in Home Assistant. Everything is redacted before it is stored.
Rows older than `HOMECORE_RECORDER_KEEP_DAYS` (10) are purged two minutes after start and then every 12 hours.

```sh
curl -s -H "Authorization: Bearer $TOKEN" \
  "$HC/api/history/period/2026-12-20T00:00:00Z?filter_entity_id=switch.kitchen&end_time=2026-12-21T00:00:00Z"
```

REST answers HA's shape (one list of state objects per entity; flags `minimal_response`, `no_attributes`,
`skip_initial_state`). WebSocket `history/history_during_period` (`start_time`, `end_time`, `entity_ids`,
`include_start_time_state`, `minimal_response`, `no_attributes`) answers the compressed `{entity_id: [{s, a, lu, lc}]}`.
A query covers at most 31 days (a longer span is cut to 31 days), at most 100 entities, and at most 50 000 rows. A query over
the row cap, or with malformed input, is an error (`400` over REST, `too_large` / `invalid_entity_ids` over WebSocket),
never a silently truncated result.

## TLS and exposure

The server speaks plain HTTP and WebSocket. Tokens travel in clear text, so do not expose the port to the internet or
to untrusted networks as is. Put a TLS-terminating reverse proxy in front (Caddy, nginx, Traefik; forward the
`Upgrade` header for `/api/websocket`) and bind the server to loopback (`HOMECORE_HOST=127.0.0.1`) when the proxy runs
on the same host, or keep it on a trusted LAN/VPN.

## Limits

Unauthenticated WebSocket sessions: first frame at most 16 KiB, at most 64 such sessions at once, 10 s to
authenticate. Per authenticated connection: 100 subscriptions, 8 concurrent `call_service` commands. REST bodies are
limited to 1 MiB (`413`). Malformed or fragmented frames get an `invalid_format` error and the session stays open.
Unexpected errors answer with a generic message; details are only in the server log.

## Docker

```sh
docker compose -f server/docker-compose.yml up -d --build
docker compose -f server/docker-compose.yml exec homecore cat /data/setup_code.txt   # first start: setup code
```

The image is built from the repository root (`server/Dockerfile`, multi-stage: `gradle :server:installDist`, then
`eclipse-temurin:21-jre`, non-root). The compose file uses `network_mode: host`, which LAN discovery needs, and mounts
the named volume `homecore-data` at `/data` (the image runs as uid 10001). To use a host directory instead, create it
with `mkdir -p data && sudo chown 10001 data && chmod 700 data` and mount `./data:/data`. The image has not been built and run in CI yet; the build stage needs the Android SDK only if
Gradle configures the `:composeApp` Android target (it does, because it is part of the build).

## Integrations (`data/integrations.json`)

A JSON array of the core's `IntegrationConfig` objects. Each entry needs a stable `id`. The file is applied at every
start as an upsert by `id`; integrations added from the app are kept.

```json
[
  {
    "id": "shelly-kitchen",
    "kind": "SHELLY",
    "name": "Kitchen relay",
    "host": "192.168.1.50"
  },
  {
    "id": "mqtt-main",
    "kind": "MQTT",
    "name": "Broker",
    "host": "192.168.1.10",
    "username": "homecore",
    "password": "change-me"
  }
]
```

`kind` is one of `MQTT`, `SHELLY`, `TASMOTA`, `ESPHOME`, `CAMERA`, `V720`, `PV_NOVATEK`.

## WebSocket API (`/api/websocket`)

The protocol is Home Assistant's. The server sends `auth_required`; the client answers with its token; the server
replies `auth_ok` or `auth_invalid` and closes on failure.

```text
< {"type":"auth_required","ha_version":"0.1.0"}
> {"type":"auth","access_token":"<TOKEN>"}
< {"type":"auth_ok","ha_version":"0.1.0"}
> {"id":1,"type":"get_states"}
< {"id":1,"type":"result","success":true,"result":[{"entity_id":"switch.kitchen","state":"off", ...}]}
> {"id":2,"type":"call_service","domain":"switch","service":"turn_on","target":{"entity_id":"switch.kitchen"}}
< {"id":2,"type":"result","success":true,"result":{"context":{"id":"…"}}}
> {"id":3,"type":"subscribe_events","event_type":"state_changed"}
< {"id":3,"type":"result","success":true,"result":null}
< {"id":3,"type":"event","event":{"event_type":"state_changed","data":{…},"origin":"LOCAL","time_fired":"…","context":{…}}}
> {"id":4,"type":"unsubscribe_events","subscription":3}
> {"id":5,"type":"ping"}
< {"id":5,"type":"pong"}
```

Commands: `get_states`, `get_services`, `call_service` (`domain`, `service`, `service_data`, `target`),
`subscribe_events` (`event_type` optional; non-admins may subscribe to `state_changed` and `automation_triggered` only, other types answer `unauthorized`), `subscribe_entities` (`entity_ids` optional), `unsubscribe_events`
(`subscription`, also ends `subscribe_entities`), `ping`, `get_config`, `auth/current_user`,
`auth/long_lived_access_token`, `history/history_during_period`, `config/{area,device,entity}_registry/list`, the
automation commands below; admin only: `homecore/integrations/list|upsert|remove|hue_pair|discover|action`, `homekit/status|configure|show_setup|reset_pairings`, `homecore/users/list|create`.
Errors come back as `{"id":…,"type":"result","success":false,"error":{"code":"…","message":"…"}}` with codes
`invalid_format`, `unknown_command`, `not_found`, `service_failed`, `unauthorized`, `not_supported`, `template_error`,
`unknown_error`.

`subscribe_entities` uses HA's compressed format: first `{"a":{entity_id:{"s","a","c","lc","lu"}}}`, then events with
`c` (`{entity_id:{"+":{changed s/a/c/lc/lu},"-":{"a":[removed attribute keys]}}}`), `a` (new entities) and `r`
(removed entity ids). Diffs are computed against what the subscription last sent; quick bursts can be coalesced.

Device registry entries carry HomeCore extensions (`hc_legacy_type`, `hc_protocol`, `hc_address`, `hc_name_ar`) that
the app uses to rebuild its device cards.

### Automations, scripts, scenes, blueprints and helpers

The engine and the config format are described in `docs/AUTOMATIONS.md`. Lists and helper reads are open to every
user; configs and traces (`*/config/get`, `automation/config`, `script/config`, `trace/*`) show the home's actions and
data, so they need an admin too. Writes, reloads and `config/core/update` need an admin; `render_template` is open to every user (see below)
(`unauthorized` otherwise). Trace output is run through the credential redaction.

```text
> {"id":20,"type":"config/automation/config/set","automation_id":"hall","config":{"alias":"Hall","triggers":[…],"actions":[…]}}
< {"id":20,"type":"result","success":true,"result":{"result":"ok","entity_id":"automation.hall"}}
> {"id":21,"type":"config/automation/config/get","automation_id":"hall"}       # the stored config
> {"id":22,"type":"automation/config","entity_id":"automation.hall"}          # {"config":{…}} (HA)
> {"id":23,"type":"config/automation/list"}                                    # id, entity_id, alias, source, state, last_triggered, error
> {"id":24,"type":"automation/trace/list","item_id":"hall"}                    # last 5 runs (also trace/list with domain)
> {"id":25,"type":"trace/get","domain":"automation","item_id":"hall","run_id":"…"}
> {"id":26,"type":"input_boolean/create","name":"Guest mode"}                 # helpers: <type>/list|create|update|delete
> {"id":27,"type":"counter/update","counter_id":"visits","step":2}
> {"id":28,"type":"render_template","template":"{{ states('sun.sun') }}"}   # {"result":…,"listeners":{all,entities,domains,time}}
```

| Commands | Notes |
|---|---|
| `config/automation/config/get\|set\|delete`, `config/automation/list`, `automation/config`, `automation/reload` | `config` may be an object or YAML text; configs are validated (blueprints resolved) before they are stored; `legacy_*` automations (the app's rules) are read-only |
| `trace/list` (`domain`, `item_id` optional), `trace/get`, `automation/trace/list\|get` | admin only; traces are kept in memory, 5 per automation/script, at most 1000 steps each (`truncated` says when steps were dropped) |
| `config/script/config/get\|set\|delete`, `config/script/list`, `script/config`, `script/reload` | |
| `config/scene/config/get\|set\|delete`, `config/scene/list`, `scene/reload`, `scene/capture` (`entity_ids`) | `scene/capture` returns the current states in scene format |
| `blueprint/list` (`domain`), `blueprint/import` (`yaml`, `path`, `overwrite`), `blueprint/save`, `blueprint/delete` | no URL import; a blueprint in use cannot be deleted |
| `<type>/list\|create\|update\|delete` for `input_boolean`, `input_number`, `input_select`, `input_text`, `input_datetime`, `input_button`, `counter`, `timer`, `schedule`, `template`, `utility_meter`, `derivative`, `min_max`, `threshold` | `update`/`delete` take `<type>_id` |
| `render_template` (`template`, `variables`) | any user; one-shot answer (no subscription). Non-admins get 10 renders a second per connection, then `rate_limited` |
| `config/core/update` (`latitude`, `longitude`, `elevation`, `time_zone`), `homecore/automation/location` | persisted; sun triggers are re-armed |

REST, as in HA: `GET|POST|DELETE /api/config/{automation,script,scene}/config/{id}` (all need an admin).
`/api/webhook/{webhook_id}` (GET/HEAD/POST/PUT, **no authentication**, 60 requests a minute per client) feeds
`webhook` triggers with the JSON body (`trigger.json`), form data (`trigger.data`) and query (`trigger.query`). It always
answers `200` so ids cannot be probed; triggers with `local_only: true` (the default) only fire for LAN requests. A direct
peer is judged by its own address. A request from loopback or a `HOMECORE_TRUSTED_PROXIES` proxy is local only when its
`X-Forwarded-For` header is present, well formed, and names a LAN client; a missing or malformed header is not local.

### Dashboards and developer tools

`lovelace/dashboards/list|create|update|delete`, `lovelace/config`, `lovelace/config/save|delete`, `fire_event` and
`homecore/states/set`: see `docs/DASHBOARDS.md` for who may call what. Users who are not admins can create personal
dashboards (`personal: true`, at most 20) and edit only those. A personal dashboard is stored under a unique url_path (the requested one plus `-` and 8 random characters; the reply carries the one to use), its config is at most 1 MB and all of a user's personal configs together at most 5 MB.

### Integrations from the WebSocket (admin)

```text
> {"id":10,"type":"homecore/integrations/upsert","config":{"id":"mqtt-main","kind":"MQTT","name":"Broker","host":"192.168.1.10","username":"hc","password":"…"}}
> {"id":11,"type":"homecore/integrations/list"}     # configs without passwords, plus has_password, health, device_count
> {"id":12,"type":"homecore/integrations/remove","entry_id":"mqtt-main"}
> {"id":13,"type":"homecore/integrations/hue_pair","host":"192.168.1.20"}   # press the bridge's link button; answers app_key, fingerprint, bridge_id
> {"id":14,"type":"homecore/integrations/discover"}                          # Hue / Cast / Sonos via mDNS + SSDP
> {"id":15,"type":"call_service","domain":"weather","service":"get_forecasts","service_data":{"type":"daily"},"target":{"entity_id":"weather.home"},"return_response":true}
```

Native integrations (Hue, Cast, Sonos, Open-Meteo weather, calendar) take kind-specific `options`; see `docs/INTEGRATIONS.md`
for the fields. `list` shows secret option values (`url`, `token`, `app_key`) as `REDACTED`; sending the marker back keeps the stored
value. `hue_pair` waits up to `timeout_ms` (default 30 000) for the link button and returns the new app key once: store it in
`password` with `homecore/integrations/upsert` (kind `HUE`, plus `options.fingerprint`). `call_service` with `"return_response": true`
answers `{context, response}` (response keyed by entity id, redacted).

Changes are persisted in the hub state (`data/local_hub_state_json.json`). An update without `password` keeps the
stored one; likewise an update without `options`, or with `options` that omit `fingerprint` / a secret key (`url`, `token`, `app_key`),
keeps the stored value (send the key as `""` to clear it). Stored secrets do not follow an integration to another destination: changing
kind, host, port, `options.scheme`, `options.calendar_path` or the feed `url` requires the password / secret options again, and a
stored `fingerprint` is dropped when kind, host or port change. Entries listed in `integrations.json` are re-applied at every start and override WebSocket edits of the
same `id`.

## HomeKit Bridge (admin)

The HomeKit Bridge is off until an admin enables it. Its state, including the setup code, is in `data/homekit.json` (mode 0600).
The bridge serves HAP on its own TCP port (default 51826). Nothing here is exposed to non-admins.

```
> {"id":20,"type":"homekit/configure","enabled":true,"name":"HomeCore","exposed":["light.kitchen","lock.front_door","climate.hall"]}
> {"id":21,"type":"homekit/show_setup"}      # answers setup_code and setup_uri (X-HM://…); enter the code in Apple Home
> {"id":22,"type":"homekit/status"}          # enabled, running, port, exposed, paired, setup_failures
> {"id":23,"type":"homekit/reset_pairings"}  # forgets every controller and clears the failed-attempt lock
```

`configure` saves `enabled` only after the bridge started; if the port cannot be bound the previous settings stay and the call
fails. A corrupt `homekit.json` leaves the bridge disabled and `status` carries `error` (the file is kept as `homekit.json.corrupt`).
`reset_pairings` also closes every open HomeKit session. `configure` takes any of `enabled`, `name` (1 to 64 characters), `port` (1024 to 65535) and `exposed` (up to 150 entity ids of
the domains switch, light, lock, cover, climate, binary_sensor and sensor). Errors are `invalid_format` and are redacted.

## REST API (`/api/`)

Every route needs `Authorization: Bearer <TOKEN>`. Without it the answer is `401`.

```sh
export HC=http://127.0.0.1:8123 TOKEN=<owner token>
curl -s -H "Authorization: Bearer $TOKEN" $HC/api/                      # {"message":"API running."}
curl -s -H "Authorization: Bearer $TOKEN" $HC/api/states                # all states
curl -s -H "Authorization: Bearer $TOKEN" $HC/api/states/switch.kitchen # one state, 404 when unknown
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
     -d '{"entity_id":"switch.kitchen"}' $HC/api/services/switch/turn_on  # states the call addressed
curl -s -H "Authorization: Bearer $TOKEN" $HC/api/config
curl -s $HC/healthz
```

## Credentials never leave the server

States and events are redacted before they are sent over REST or WebSocket. A key is normalised (lower case, `-` and
`_` removed) and dropped, at any depth, when it contains `password`, `passwd`, `secret`, `token`, `apikey`,
`privatekey`, `credential` or `authorization`, or equals `pass` or `pwd`. In every string, `scheme://user:pass@host`
becomes `scheme://host`: the userinfo is matched up to the last `@` before whitespace (so `@`, `?` and `/` inside a
password are covered; the cost is that a URL with a later `@` in its path or query is cut too). Credential query
parameters (`pwd`, `pass`, `password`, `token`, `key`, `apikey`, `auth`, `authsig`, `sig`, `signature`, `x-amz-signature`, `x-amz-credential`, `user`, `loginuse`, `loginpas`, …) and Google `/private-<token>/` path segments get
the value `REDACTED`. Integration configs (with passwords) are never exposed by the API.

## The app as a client

Settings → Hub → **HomeCore Server**: enter host and port (desktop can also search the LAN over mDNS), then either type
the pairing code / paste the `homecore://pair?…` text and press **Pair**, or paste a long-lived token and **Save**. The
app (`ServerSmartHomeRepository` in `:core`) authenticates on `/api/websocket`, reads the registries, follows
`subscribe_entities` and sends commands as `call_service`; it reconnects with back-off (1 s to 30 s). Dashboards, automations, scripts, scenes,
helpers and developer tools work against the server (Phase 3, `docs/DASHBOARDS.md`); cameras whose URLs need credentials do not play
(the server redacts them).

## Not in this milestone

Still open in `docs/ARCHITECTURE-SERVER.md`: the `homecore.yaml` config loader, systemd units, the legacy `/api/v1`
facade, logbook and statistics, rotating refresh tokens, per-area/entity ACLs, TLS certificate pinning in pairing,
QR scanning in the app (the payload is typed or pasted), and mDNS browsing on Android/iOS (desktop only).

## Phase 4: system

All commands below are WebSocket commands (`/api/websocket`). Writes to backup, registries, schedule, notify targets,
energy prefs and system settings are admin-only.

- **Backups**: `backup/list|create|delete|download-token|restore|schedule/get|schedule/set|cancel_restore`. Archives are zip
  files of the data directory; with a password they are encrypted chunk-wise with AES-256-GCM (key via PBKDF2-SHA256,
  600k iterations; the count is stored in each file, so older 210k backups still open) and tampering is detected. Download uses `GET /api/backup/download/{token}` with a single-use,
  short-lived token. Restore validates the archive (path traversal, entry count and size limits against zip bombs),
  stages it (staging directory `0700`, files `0600`; a manifest that lists a path twice is refused), then swaps on
  restart: the server exits with **status 3** and relies on its supervisor to start it again (Docker `restart:
  unless-stopped`/`always`; systemd needs `Restart=always` or `Restart=on-failure`, the latter also restarts on exit 3).
  **A restore revokes every refresh token, long-lived token and owner token** that came with the data (users and
  passwords stay, so the owner signs in with the password; a new `owner_token.txt` is written) and raises a Repairs issue
  listing the token count and the users added, removed or changed compared with the data before the restore. Top-level
  dot files, `identity.key` and the temp files are never part of a backup. A scheduled backup with encryption stores its
  password on the server outside the backups (read back exactly as saved); if encryption is on and the password cannot be
  read the run **fails** (Repairs issue `scheduled_backup_failed`) instead of writing an unencrypted copy. The app also
  exports/imports its local settings as JSON: neither the hub token nor the notification webhook address is exported,
  and importing a file that changes the server address or adds addresses drops the token (after a confirmation) unless
  the new addresses prove they are your server (see Server identity below).
- **Presence**: `person.*` states derive from device trackers; the app reports `homecore/mobile/update_location`
  (throttled; latitude, longitude, accuracy and battery must be finite JSON numbers, strings are refused, and a refused
  report neither counts against the throttle nor changes the tracker; the tracker is saved before the in-memory state
  changes). Zones have CRUD commands. Privacy: only owners/admins see other persons' locations; users see their own.
  For everyone else a person or tracker is `home`/`not_home` without coordinates, accuracy, source or exact times
  (`last_changed`/`last_updated` rounded to the hour; events that change nothing visible are not sent). A zone shows
  them no `persons` list and counts only the persons they may see; zones have no history for users. `render_template`
  and `scene/capture` work on that same view, and the `source` of `automation_triggered` events and logbook entries is
  dropped when it names an entity the reader cannot see. There is no per-platform location provider in the app yet.
- **Notifications**: persistent notifications (bell, list, dismiss), mobile push through the app WebSocket outbox
  (no FCM/APNs: delivered only while the app is connected, up to 50 items / 24 h), SMTP with STARTTLS (own client, no
  javax-mail), webhook, ntfy and telegram targets. Credentials are redacted in listings; saving a listing back keeps the
  stored value (the `REDACTED` placeholder, or a URL as shown redacted, is never stored). A target that carries a
  credential (webhook/ntfy token, Telegram bot token) must use `https://`; plain `http://` is accepted only for a host on
  the local network without a credential. Through the API only admins may call `notify.*` services and
  `persistent_notification.*` (a user may call the target of their own phone) and dismiss notifications; users can list
  them. Phones: at most 10 per user; the target is `notify.mobile_app_<name>` (name cut to fit 64 characters, the
  device id's tail added when the name is taken by another device or target). Actionable notifications fire the
  `mobile_app_notification_action` event; the server remembers per phone which notifications it delivered and which
  actions they offered, and accepts `homecore/mobile/notification_action` (`device_id`, `action`, `notification_id`)
  only for those, once, within 24 hours. The event carries `notification_id` and the tapping user as context.
- **Logbook**: `logbook/get_events`, `logbook/subscribe`. **Statistics**: 5-minute and hourly rows,
  `recorder/statistics_during_period` (`5minute` at most 10 days; a request over 50 000 rows is refused as `too_large`;
  the first period's `change` comes from the one row before the window; 5-minute rows are purged with the states after
  `HOMECORE_RECORDER_KEEP_DAYS`, hourly rows stay), `recorder/list_statistic_ids`. **Energy**: `energy/get_prefs|save_prefs|get_data`
  with tariff costs.
- **System**: `system_health/info`, `repairs/list|ignore`, `update/info|configure|check` (GitHub check off by default),
  `homecore/wireguard/generate` (client config and server peer; keys are not stored; no QR code).
- **Remote access**: see `docs/remote-access/` (Caddy + Let's Encrypt compose example with a fixed proxy address and
  `HOMECORE_TRUSTED_PROXIES`). The app supports several server URLs (an external one must be https) and switches only to
  an address that proves it is the paired server; SSID-based switching has no platform source yet (internal addresses that
  list Wi-Fi names are skipped when the Wi-Fi is known and not listed).
- **Server identity**: the server keeps an instance id and a master key in `identity.key` (`0600`, created at the first
  start, not in backups). `POST /api/pairing/claim` answers with `instance_id`, `identity_key_id` and `identity_secret`
  (an HMAC of the master key and the key id); an app that signed in otherwise fetches the same with `POST
  /api/identity/enroll` (needs a token) on its first connect. Before the app switches address it sends a fresh nonce to
  `POST /api/identity/challenge` (`{nonce, key_id}`, no token, rate limited) and checks that the answer
  `HMAC-SHA256(secret, "homecore-identity-v1|<instance_id>|<nonce>")` matches. Only an address that passes is used and
  the access token is never sent to any other. (HMAC with a per-installation secret, not Ed25519: the app's common code has
  no signature library on every target. An attacker who can relay a live challenge to the real server in real time is
  not stopped by this, as with any challenge-response.)

## Phase 5: Assist, media, security, more domains, plugins

WebSocket commands are listed by area; **admin** marks admin-only commands (the server answers `unauthorized`).

- **Assist** (`conversation/process`, HA response shape; `conversation/agent/info`): built-in sentence templates in
  English and Arabic (MSA plus common dialect verbs) with `{name}`, `{area}`, `{domain}`, numbers, colours and
  temperatures; fuzzy names (about one typo in five letters), aliases and Arabic names (`friendly_name_ar`, device
  Arabic names, area aliases); Arabic normalisation (diacritics, alef/ya/ta marbuta folding, Arabic-Indic digits,
  clitics). Intents: HassTurnOn/Off/Toggle, HassLightSet, HassClimateSetTemperature, HassGetState, HassCoverOpen/Close,
  HassMediaPause/Resume/Next, HassSetVolume, HassStartTimer/CancelTimer, HassShoppingListAddItem/HassListAddItem,
  scenes, scripts and automations, plus "when … then …" automation drafting (returns `response.homecore.automation_draft`,
  never saves). Answers name entities in the language of the request.
  **Exposure**: Assist acts only on exposed entities (`assist/expose/list`; **admin** `assist/expose/set`,
  `assist/aliases/set`). Defaults: everyday domains are exposed; alarm panels, cameras, persons and updates are not.
  Locks, garage doors/gates and water valves (and entities listed in `confirm`) need a spoken "yes" in the same
  conversation within 30 s (`response.homecore.requires_confirmation`). Alarm panels are never disarmed by voice.
  Non-admins are also limited by the service ACL. Scripts, scenes and automations run by voice need a spoken "yes" too,
  unless listed in `no_confirm`; the confirmation is kept per user and conversation (bounded, expires). Heavy commands
  (`conversation/process`, `assist_pipeline/run`) are limited to 5 per second per connection (`rate_limited`).
  Assist errors are generic; details go to the server log. `assist/expose/list` is **admin**.
  **Admin** `assist/settings/get|set`: default language, custom sentences (validated), `intent_scripts` (speech template +
  actions; admins may always run them, other users only with `allow_users: true`; entity or target fields may not use
  `{item}`, `{text}` or `{list}` wildcard slots), `no_confirm`, Wyoming `stt` / `tts` endpoints (host and port set by an
  admin only; connection errors are generic and logged). Timers: `homecore/assist/timers`; the `assist_timer_finished` event fires at the end.
- **Pipeline**: `assist_pipeline/run` (`start_stage` `stt|intent`, `end_stage` `intent|tts`, `input.text` or
  `input.audio` = base64 16 kHz 16-bit mono PCM, at most about 60 s) answers `result`, then events `run-start`,
  `stt-start/end`, `intent-start/end`, `tts-start/end`, `error`, `run-end` on the same id.
  `assist_pipeline/pipeline/list` describes the single `homecore` pipeline. STT/TTS use the Wyoming protocol over TCP
  (JSON header line + data + payload; header ≤ 64 KiB, data ≤ 1 MiB, payload ≤ 16 MiB; 5 s connect and 30 s read
  timeouts), e.g. `wyoming-whisper` on 10300 and `wyoming-piper` on 10200.
- **Todo / shopping list**: `todo.*` entities (state = open items), services `todo.add_item|update_item|remove_item|
  remove_completed_items|get_items`, `todo/item/list`, `todo/item/move`, `homecore/todo/lists|create`, **admin**
  `homecore/todo/delete` (the shopping list cannot be deleted).
- **Media**: `media_source/browse_media`, `media_source/resolve_media` and `media_player/browse_media` (HA BrowseMedia
  shape). Local media lives in `HOMECORE_MEDIA_DIR` (default `<data>/media`). Ids are plain relative paths: `..`, hidden
  names, backslashes and control characters are refused, and the real path (after links) must stay inside the folder.
  Only files whose first bytes are audio, video or an image are listed or served, with that type and `nosniff`.
  `resolve_media` returns `/api/media/<token>`: HMAC-SHA256 signed, **valid 5 minutes**, key random per process; the
  token is not logged. `media_player.play_media` accepts `media-source://` ids and hands the speaker an absolute LAN URL
  (`HOMECORE_PUBLIC_HOST` or the LAN address). `tts.speak` (target `tts.homecore_piper`, `media_player_entity_id`,
  `message`, optional `language`) synthesizes with the Wyoming TTS and plays the result on the speakers.
- **Security domains**: **admin** `homecore/virtual/list|create|delete` creates virtual entities of the domains
  cover (position, tilt), fan, vacuum, valve, humidifier, water_heater, select, number, text, date, time, datetime,
  button, event, image, siren (auto-off duration), lawn_mower, update, lock (optional code) and alarm_control_panel
  (manual alarm: arm home/away/night/vacation/custom bypass, arming/pending/trigger times, `code_arm_required`, numeric or
  text code format). Codes are stored as PBKDF2-HMAC-SHA256 hashes, per user/name (**admin**
  `alarm_control_panel/codes/set|remove`). Arming needs a code when `code_arm_required` is on or the panel is not disarmed;
  disarming always needs a code; `alarm_trigger` needs an admin or a valid code; a panel with no codes is admin-only.
  A code may be bound to one user (only that user or an admin can use it). The last code cannot be removed while
  `code_arm_required` is on. Five wrong codes lock the attempts of that user and source for 60 s, doubling up to 15 min
  (a panel-wide cap also applies); the lock survives restarts, and an admin lifts it with `alarm_control_panel/clear_lockout`.
  The panel exposes `locked_out_until`. Lock codes have their own lockout per lock. Codes are never
  returned (listings show `has_code` / `code_names`), never put into `call_service` events, logs or errors. Blueprint
  `homecore/camera_motion_alarm.yaml`: motion while armed triggers the alarm.
- **Plugins** (all **admin**): `homecore/plugins/list|install|uninstall|enable`, `homecore/plugins/keys/list|add|remove`,
  `homecore/plugins/catalog/get|set|refresh|install`; `homecore/plugins/cards` (any user) lists card presets of enabled
  plugins. A plugin is a YAML/JSON manifest (`id`, `version` semver, `author`, `permissions`, sections `blueprints`,
  `dashboards` (url_path `plugin-*`), `cards`, `template_entities`, `virtual_entities` (no locks/alarms/codes),
  `rest_sensors` (https GET to hosts named in `rest:<host>` permissions, ≥ 30 s), `command_line_sensors` (argv, no
  shell; refused unless the operator sets `HOMECORE_ALLOW_COMMAND_LINE=1`), `wyoming` (offered endpoints, applied only by
  an admin), `sentences`). Unknown keys and sections without their permission are refused. **No code is loaded.**
  `homecore/plugins/inspect` (catalog id or manifest) shows what a plugin asks for; install, update and catalog install
  require `accepted_permissions` equal to the manifest's `permissions` (otherwise `consent_required`). Install needs an
  Ed25519 signature (base64, over the exact manifest bytes) by a trusted key, or `allow_unsigned: true` for a local
  import. A key is trusted only for the plugin ids given in `keys/add` `plugin_ids` (required); removing it disables
  those plugins. Plugin intents are namespaced `plugin:<id>:<intent>`; names that clash with built-in intents or admin
  intent scripts are refused. A failed update restores the previous version. `rest_sensors` may not reach private,
  loopback or link-local addresses. Command lines run with a 15 s limit and only `PATH` and `LANG` in the environment. Downgrades are refused; disable and uninstall remove everything the plugin created; an
  `update.plugin_<id>` entity shows catalog updates. The catalog index URL is off by default and must be https.
- **Suggestions** (**admin**): `homecore/suggestions/list|dismiss` from the last 14 days of the recorder: time or sun
  routines, presence-based scenes (off when everyone leaves, on when someone arrives after dark), energy insights
  (left on at 3 am, on for hours while away). Entities already used by an automation are skipped; nothing leaves the server.
- **Repairs**: **admin** `repairs/fix` (`issue_id` `integration_failed:<id>`, `action` `retry|disable`).
