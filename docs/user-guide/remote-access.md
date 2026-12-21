# Remote access

Never expose the server's plain HTTP port to the internet. Use TLS in front, or a VPN.

| Option | How |
|---|---|
| Reverse proxy with TLS | Caddy and Let's Encrypt example in `../remote-access/` (compose file and Caddyfile). Set `HOMECORE_TRUSTED_PROXIES` to the proxy address and `HOMECORE_PUBLIC_HOST` to your domain |
| WireGuard | System, Remote: generates a client config and a server peer (keys are not stored; no QR code) |
| LAN or VPN only | Keep the default setup and connect through your VPN |

## Several addresses in the app

The app can hold several server URLs: an internal one and an external one (external must be https). It switches only to an address that proves it is your server: it sends a fresh nonce to `POST /api/identity/challenge` and checks an HMAC answer. The access token is never sent to any other address. SSID-based switching has no platform source yet.

Details: `../admin-guide/hardening.md`, `../SERVER.md`.
