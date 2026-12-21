# Hardening checklist

| Item | Action |
|---|---|
| Network | Do not publish port 8123. Use a TLS reverse proxy or VPN. Bind to `127.0.0.1` behind a local proxy |
| Proxy | Set `HOMECORE_TRUSTED_PROXIES` to the proxy address only; fix the proxy's address as in `../remote-access/docker-compose.yml` |
| Public host | Set `HOMECORE_PUBLIC_HOST` to the name apps should use |
| Sidecars | `zwave-js-server` (3000) and `python-matter-server` (5580) have no authentication. Bind to localhost or a private network and never publish them |
| Owner token | Move `owner_token.txt` into a password manager and delete the file |
| Setup code | Not echoed to logs; it vanishes once the owner exists |
| Data directory | Mode 0700, owned by the service user. Do not share backups unencrypted |
| Backups | Use a password (AES-256-GCM). Test a restore. Keep the supervisor on `Restart=always` |
| Users | Give day-to-day users the `user` role. Few admins |
| Tokens | Revoke unused long-lived tokens (`auth/list_tokens`) |
| Plugins | Trust few publisher keys, each for named plugin ids. Leave `HOMECORE_ALLOW_COMMAND_LINE` unset |
| Test flags | Never set `HOMECORE_ALLOW_INSECURE_TEST` |
| HomeKit | Enable only if used; reset pairings when a controller is lost |
| Updates | Keep the server updated (`upgrade.md`) |

Known gaps: no per-area or per-entity ACLs, no certificate pinning in pairing, refresh tokens do not rotate, no QR scanning in the app (type or paste the payload).
