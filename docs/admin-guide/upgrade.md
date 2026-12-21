# Upgrade

1. Create a backup (System, Backups, with a password) and download it.
2. Stop the server (or `docker compose down`).
3. Replace the install:
   - Release zip: unpack the new `HomeCore-server-<version>.zip` over a fresh directory, keep the data directory.
   - Docker: `git pull` (or fetch the new source), then `docker compose -f server/docker-compose.yml up -d --build`.
4. Start. Check `GET /healthz` for the new `version`, and System, Overview for Repairs issues.
5. Update the apps to the same or a newer version.

| Topic | Detail |
|---|---|
| Data compatibility | Stored documents carry a version; a corrupt document is moved to `<key>.corrupt` instead of being overwritten. Always keep a backup before upgrading |
| Recorder | Schema version 1; old rows are purged after `HOMECORE_RECORDER_KEEP_DAYS` |
| Downgrade | Not supported. Restore a backup taken before the upgrade |
| Update check | System update info (`update/info`) can check GitHub for releases; it is off by default |
| Windows and macOS apps | The MSI upgrades in place. Replace the app bundle on macOS |
| iOS | Reinstall the IPA (sideloaded builds also expire every 7 days with a free Apple ID) |
