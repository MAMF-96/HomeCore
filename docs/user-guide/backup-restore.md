# Backup and restore

System, Backups (admin, server). Uses the data directory of the server.

## Backups

- Create a backup: a zip of the data directory. Optionally set a password: archives are encrypted in chunks with AES-256-GCM (PBKDF2-SHA256 key, 600,000 iterations) and tampering is detected.
- Download with a single-use, short-lived link (60 seconds).
- Schedule backups. A scheduled encrypted backup stores its password on the server outside the backups. If the password cannot be read, the run fails and raises a Repairs issue instead of writing an unencrypted copy.
- Excluded: top-level dot files, `identity.key` and temp files.

## Restore

1. Choose a backup and restore. The server validates the archive (path traversal, entry count and size limits), stages it, then exits with status 3 to apply it. A supervisor must restart it (`../admin-guide/server-install.md`: Docker `restart: unless-stopped`, systemd `Restart=always`).
2. After a restore **every refresh token, long-lived token and owner token is revoked**. Users and passwords stay: sign in with your password, re-pair devices, and read the new `owner_token.txt`.
3. A Repairs issue lists the revoked token count and users added, removed or changed compared with the data before.
4. The previous data is kept in `.rollback-*` inside the data directory. You can cancel a staged restore before restart (`backup/cancel_restore`).

## App settings export

The app exports and imports its local settings as JSON. The hub token and the notification webhook address are not exported. Importing a file that changes the server address drops the token (after confirmation) unless the new address proves it is your server.
