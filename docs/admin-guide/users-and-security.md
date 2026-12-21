# Users and security

## Roles

| Role | Can |
|---|---|
| `owner` | Everything; creates admins |
| `admin` | Integrations, users (not admins), backups, system settings, plugins, assist settings, editing shared dashboards and automations |
| `user` | States, services (within the service ACL), own personal dashboards, listing, own tokens, `render_template` |

Admin-only commands answer `unauthorized` (WebSocket) or `403` (REST). Create users with `homecore/users/create` (`username`, `password`, `name`, `role`); list with `homecore/users/list`.

## Tokens

| Token | Lifetime | Notes |
|---|---|---|
| Access | 30 minutes | In memory only |
| Refresh | 90 days unused | `grant_type=refresh_token` on `/auth/token`; revoke at `/auth/revoke` |
| Long-lived | default 3650 days | `auth/long_lived_access_token` (`client_name`, `lifespan`); 50 per user |
| Paired | one year | From a pairing code |

`auth/list_tokens` and `auth/revoke_token` manage tokens (owners see all). A revoked token closes its WebSocket sessions with `auth_invalid`; sessions re-check every 60 seconds and before each command.

## Pairing QR

`POST /api/pairing/start` (admin) returns `code`, a `homecore://pair?host=...&port=...&code=...` payload and `expires_at`. Valid 5 minutes, single use. The claim can request a role, never above the starter's. Claims: 5 per minute per address, 30 failed per minute overall. Set `HOMECORE_PUBLIC_HOST` so the QR carries the right host (the request's `Host` header is never used).

## Identity verification

The server has an instance id and master key in `identity.key`. Pairing returns `instance_id`, `identity_key_id` and `identity_secret`; signed-in apps fetch them with `POST /api/identity/enroll`. Before switching address the app proves the target with `POST /api/identity/challenge` (HMAC-SHA256 over a fresh nonce). A relay attack in real time is not prevented, as with any challenge-response.

## Rate limits and limits

| Limit | Value |
|---|---|
| Login, onboarding, revoke | 10 per minute per client address (`429`) |
| Failed sign-in | 5 in a row blocks the username: 30 s doubling to 15 min |
| Webhooks | 60 per minute per client, no authentication |
| Unauthenticated WebSocket | first frame at most 16 KiB, 64 at once, 10 s to authenticate |
| Authenticated WebSocket | 100 subscriptions, 8 concurrent `call_service` |
| Heavy Assist commands | 5 per second per connection |
| `render_template` (non-admin) | 10 per second per connection |
| REST body | 1 MiB (`413`) |

## Trusted proxies

`HOMECORE_TRUSTED_PROXIES` lists proxies whose `X-Forwarded-For` is believed. Without it, every client behind the proxy looks like the proxy and shares its rate limit. Loopback is always believed. Local-only webhooks require a well-formed `X-Forwarded-For` naming a LAN client.

## TLS reverse proxy

The server speaks plain HTTP. Terminate TLS at Caddy, nginx or Traefik, forward the `Upgrade` header for `/api/websocket`, and bind the server to `127.0.0.1` when the proxy is on the same host. Example: `../remote-access/`.

## Credentials

Passwords and token-like keys are redacted from states, events and listings (`password`, `token`, `secret`, `apikey`, `credential`, `authorization` and URL userinfo or credential query parameters). Integration configs with passwords are never exposed by the API. Setting a stored value back with the `REDACTED` marker keeps the old value.
