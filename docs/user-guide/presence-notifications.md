# Presence and notifications

System tab sections: **People and zones**, **Notifications**.

## Presence

- `person.*` entities derive from device trackers. The app reports its location to the server (throttled; coordinates must be valid numbers). Zones can be created, edited and deleted (admin).
- Privacy: owners and admins see everyone's location. Other users see only their own; for others a person is just `home` or `not_home` with no coordinates, accuracy or exact times. Zones show them only people they may see.
- There is no per-platform location provider in the app yet, so location reports must come from another source.
- The `map` card shows zones and people (filtered by privacy).

## Notifications

| Target | Notes |
|---|---|
| Persistent notifications | The bell in the app; list and dismiss (admins dismiss) |
| Mobile push | Through the app's WebSocket only, while the app is connected. No FCM or APNs. Kept up to 50 items or 24 hours. Up to 10 phones per user; target `notify.mobile_app_<name>` |
| SMTP email | STARTTLS, no downgrade |
| Webhook, ntfy, Telegram | A target with a credential must use `https://`. Plain `http://` is allowed only for a local-network host without a credential |

Actionable notifications fire the `mobile_app_notification_action` event, usable as an automation trigger. Credentials are hidden in listings; saving a listing back keeps the stored value. Only admins can call `notify.*` services (a user may call their own phone).

Tested against in-process fakes, not real email, ntfy or Telegram providers.

## Logbook

System, Logbook (server): events with their source, searchable by time range and entity. The `logbook` card shows it on a dashboard.
