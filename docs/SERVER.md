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
| `HOMECORE_DATA` | `./data` | Data dir: `server.tokens.json`, `owner_token.txt`, `integrations.json` (input), hub state and registries |
| `HOMECORE_HOST` | `0.0.0.0` | Bind address |
| `HOMECORE_PORT` | `8123` | HTTP and WebSocket port |
| `HOMECORE_LOCATION_NAME` | `Home` | Reported by `get_config` / `GET /api/config` |

`GET /healthz` answers `{"status":"ok","version":"…"}` without authentication.

## Owner token

On the first start, when no token exists, the server creates an `owner` token and writes it to
`data/owner_token.txt` (mode `0600`). Only the path is printed, so the token never reaches the logs; it is echoed to
the terminal only when the server runs on an interactive console. Read the file, store the token in a password
manager and delete the file. Only the SHA-256 is kept in `data/server.tokens.json`. If the token is lost, stop the
server, delete `data/server.tokens.json` and start again: a new owner token is written (this invalidates every earlier
token). A corrupt token file stops the server with an explicit error instead of silently resetting.

The data directory is created `0700` and its files `0600` (where the filesystem supports POSIX permissions); keep it
out of backups you share and out of version control (`/data/` and `/server/data/` are in `.gitignore`).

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
docker compose -f server/docker-compose.yml exec homecore cat /data/owner_token.txt   # first start: owner token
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
`subscribe_events` (`event_type` optional), `unsubscribe_events` (`subscription`), `ping`, `get_config`.
Errors come back as `{"id":…,"type":"result","success":false,"error":{"code":"…","message":"…"}}` with codes
`invalid_format`, `unknown_command`, `not_found`, `service_failed`, `unknown_error`.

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
parameters (`pwd`, `pass`, `password`, `token`, `key`, `apikey`, `auth`, `sig`, `user`, `loginuse`, `loginpas`, …) get
the value `REDACTED`. Integration configs (with passwords) are never exposed by the API.

## Not in this milestone

M0.3 covers the WebSocket and REST basics, the owner token, `integrations.json`, redaction, Docker and this guide.
Still open in `docs/ARCHITECTURE-SERVER.md`: users and roles, QR pairing and onboarding, JmDNS advertising, the SQLite
recorder (history and logbook), systemd units, the legacy `/api/v1` facade and `subscribe_entities`.
