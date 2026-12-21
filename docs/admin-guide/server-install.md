# Install the server

The server (`:server`) is a JVM 21 application. It needs about 256 MB of RAM and a writable data directory.

## From a release

`HomeCore-server-<version>.zip` (or `.tar`) is the `installDist` layout: `bin/server`, `bin/server.bat`, `lib/`.

```sh
unzip HomeCore-server-<version>.zip -d /opt/homecore
HOMECORE_DATA=/var/lib/homecore /opt/homecore/server/bin/server      # needs JDK 21 on PATH or JAVA_HOME
```

## From source

```sh
./gradlew :server:installDist
HOMECORE_DATA=./data server/build/install/server/bin/server
```

## Docker

```sh
docker compose -f server/docker-compose.yml up -d --build
docker compose -f server/docker-compose.yml exec homecore cat /data/setup_code.txt
```

The image (`server/Dockerfile`) is multi-stage: Gradle `:server:installDist`, then `eclipse-temurin:21-jre`, user uid 10001, `VOLUME /data`, `EXPOSE 8123`. The compose file uses `network_mode: host` (needed for mDNS and LAN discovery), restart `unless-stopped`, a named volume `homecore-data` and a `/healthz` health check. Host directory instead of the volume: `mkdir -p data && sudo chown 10001 data && chmod 700 data`, mount `./data:/data`. The Docker image has not been built in CI.

For TLS in front, see `../remote-access/docker-compose.yml` (Caddy).

## systemd

`/etc/systemd/system/homecore.service`:

```ini
[Unit]
Description=HomeCore server
After=network-online.target
Wants=network-online.target

[Service]
User=homecore
Group=homecore
Environment=HOMECORE_DATA=/var/lib/homecore
Environment=HOMECORE_HOST=127.0.0.1
Environment=HOMECORE_TIME_ZONE=Europe/Amsterdam
ExecStart=/opt/homecore/server/bin/server
# A backup restore stops the process with exit status 3 and relies on this restart.
Restart=always
RestartSec=3
StateDirectory=homecore
StateDirectoryMode=0700
NoNewPrivileges=true
ProtectSystem=strict
ReadWritePaths=/var/lib/homecore

[Install]
WantedBy=multi-user.target
```

```sh
sudo useradd --system --home /var/lib/homecore --shell /usr/sbin/nologin homecore
sudo systemctl daemon-reload && sudo systemctl enable --now homecore
sudo journalctl -u homecore -f
```

`Restart=on-failure` also restarts on exit code 3, but `Restart=always` is recommended. Without a supervisor a restore stops the server and nothing starts it again.

## Environment variables

| Variable | Default | Meaning |
|---|---|---|
| `HOMECORE_DATA` | `./data` | Data directory |
| `HOMECORE_HOST` | `0.0.0.0` | Bind address |
| `HOMECORE_PORT` | `8123` | HTTP and WebSocket port |
| `HOMECORE_LOCATION_NAME` | `Home` | Name in `get_config` and mDNS |
| `HOMECORE_MDNS` | on | `0`, `false` or `off` disables the `_homecore._tcp` advertisement |
| `HOMECORE_PUBLIC_HOST` | LAN address | Host in pairing QR payloads and media URLs |
| `HOMECORE_TRUSTED_PROXIES` | empty | IPs or CIDRs whose `X-Forwarded-For` is trusted (loopback always is) |
| `HOMECORE_RECORDER_KEEP_DAYS` | `10` | History retention; `0` disables the recorder |
| `HOMECORE_LATITUDE`, `HOMECORE_LONGITUDE`, `HOMECORE_ELEVATION` | unset, unset, `0` | Default home location (sun triggers) |
| `HOMECORE_TIME_ZONE` | system zone | IANA zone for automation times |
| `HOMECORE_MEDIA_DIR` | `<data>/media` | Local media folder |
| `HOMECORE_ALLOW_COMMAND_LINE` | unset | `1` allows plugin command-line sensors |
| `HOMECORE_ALLOW_INSECURE_TEST` | unset | `1` allows plain http for Hue in tests. Never set in production |

## Data directory layout

Created `0700`, files `0600` where POSIX permissions exist. Keep it out of shared backups and version control.

| Path | Content |
|---|---|
| `server.auth.json` | Users (PBKDF2 hashes) and token hashes |
| `server.tokens.json` | Token store (SHA-256 only) |
| `setup_code.txt` | One-time onboarding code; deleted after the owner exists |
| `owner_token.txt` | Legacy owner token, written on first start; read, store, delete |
| `integrations.json` | Optional input: integrations applied at every start (upsert by `id`) |
| `local_hub_state_json.json` | Hub state, including integrations added from the app |
| `homecore.db` | Recorder (SQLite WAL) |
| `homekit.json` | HomeKit bridge keys, setup code, pairings |
| `identity.key` | Instance id and master key (not in backups) |
| `media/` | Local media |
| `backups/` | Backup archives |

## Onboarding

1. First start with no users: the server writes `data/setup_code.txt` and prints its path (the code is echoed only to an interactive console, never to logs).
2. Create the owner with that code:
   ```sh
   curl -s -X POST -H "Content-Type: application/json" \
     -d '{"name":"Owner","username":"owner","password":"a long passphrase","client_id":"http://cli/","setup_code":"<code>"}' \
     http://127.0.0.1:8123/api/onboarding/users
   ```
   The answer carries a single-use `auth_code` (10 minutes). Exchange it, or sign in with `grant_type=password` on `/auth/token`.
3. Pair the app: create a code with `POST /api/pairing/start` and enter it in Settings, Hub, HomeCore Server.

## Owner token

The legacy token in `data/owner_token.txt` acts as the owner and can also authorize onboarding in place of the setup code. Store it in a password manager and delete the file. Only its SHA-256 is kept. If lost, stop the server, delete `data/server.tokens.json` and start again (this invalidates every token; a new file is written while no user exists, and after a restore). A corrupt token file stops the server with an explicit error.

## Declarative integrations

`data/integrations.json` is a JSON array of integration configs, each with a stable `id`, applied at every start. Entries here override WebSocket edits of the same `id`.

```json
[{"id":"shelly-kitchen","kind":"SHELLY","name":"Kitchen relay","host":"192.168.1.50"}]
```

More in `../SERVER.md`.
