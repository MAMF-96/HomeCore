# FAQ

**Is HomeCore a Home Assistant replacement?** It is an alternative with a smaller feature set. It reuses HA's WebSocket protocol, YAML formats and dashboard model, so many configs transfer, but integrations are far fewer.

**Do I need a server?** No. The app can be its own hub (Local Hub). A server adds history, backups, Assist pipeline, plugins, HomeKit bridge and multi-device sync.

**Can I use my Home Assistant?** Yes: Settings, Hub, Home Assistant.

**Are the builds signed?** No. Android is debug-signed, iOS is unsigned, Windows and macOS installers are not signed or notarized.

**Does push notification work when the app is closed?** No. There is no FCM or APNs; delivery needs the app connected.

**Which camera was tested on real hardware?** Only V720 live view.

**Does HomeCore send my data to the cloud?** No cloud account exists. Exceptions you control: Open-Meteo weather requests, the Hue discovery fallback for scans you start (sends only your public IP), OpenStreetMap map tiles after your consent, the optional GitHub update check (off by default), and the optional plugin catalog (off by default).

**Where is my data?** App settings on the device; server data in `HOMECORE_DATA` (default `./data`). Back up with System, Backups.

**How do I reset the owner password or token?** Sign in with the owner's password. A lost owner token is replaced only while no user exists; otherwise create a long-lived token from a signed-in session. Restoring a backup writes a new `owner_token.txt`. See `../admin-guide/users-and-security.md`.

**Is Arabic fully supported?** UI, voice commands and layout are in Arabic. Dialect coverage in Assist is limited to common verbs.
