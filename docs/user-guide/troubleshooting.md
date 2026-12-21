# Troubleshooting

| Problem | Try |
|---|---|
| Server not found by the app | mDNS browsing is desktop only. Type host and port. In Docker use `network_mode: host`. Check the firewall for port 8123 |
| Pairing code rejected | Codes last 5 minutes, work once, and are limited to 5 claims per minute per address. Create a new one |
| `401` or `auth_invalid` | The token was revoked or expired. Re-pair. After a restore all tokens are revoked |
| Setup code missing | Read `data/setup_code.txt` on the server (printed path). It exists only until the owner is created. A restart before onboarding makes a new code |
| Login blocked | Five failed sign-ins block that username with back-off (30 s up to 15 min) |
| `429` | Rate limit hit (10 login attempts a minute per address). Wait a minute. Behind a proxy set `HOMECORE_TRUSTED_PROXIES` |
| Hue "certificate changed" | The bridge certificate differs from the pinned one. Remove and re-add the integration if you replaced the bridge |
| Hue pairing times out | Press the link button before pressing Pair; you have 30 seconds |
| Camera does not play on the server hub | Credentials are redacted by the server. Use the Local Hub or a URL without credentials |
| V720 no picture | Join the camera's own Wi-Fi first. The camera is at 192.168.169.1:6123 |
| PV camera not found | Join its Wi-Fi; the Novatek camera is at 192.168.1.254 |
| No talk-back sound | IDs starting with 22 are likely without a speaker (`cameras.md`) |
| Restore never finishes | The process exits with status 3 and needs a supervisor to restart it |
| Web version blank | Browser needs WebAssembly GC. Do not mix an https page with an http server |
| iOS app expires after 7 days | Free Apple ID certificate. Re-install with xtool (`installation-ios.md`) |
| macOS says app is damaged | `xattr -dr com.apple.quarantine /Applications/HomeCore.app` |
| Windows SmartScreen | More info, Run anyway |

## Logs

- App: Settings, About, tap the version 5 times for Developer Mode and the debug log.
- Server: standard output (logback). With Docker: `docker logs`. The setup code is never printed to logs; read the file.
- Health check: `GET /healthz` returns `{"status":"ok","version":"..."}`; System, Overview shows system health and Repairs.
