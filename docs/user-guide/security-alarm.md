# Security, alarm panel and locks

Admins create virtual security entities (server, `homecore/virtual/create`), including a **manual alarm panel** (`alarm_control_panel`) and **locks** with an optional code. The `alarm-panel` dashboard card is the keypad.

## Alarm panel

| Feature | Behavior |
|---|---|
| Modes | arm home, away, night, vacation, custom bypass; arming, pending and trigger times are configurable |
| Codes | Numeric or text format. Stored as PBKDF2-HMAC-SHA256 hashes, per user and name. Never returned by the API and never put in logs or events |
| Arming | Needs a code when `code_arm_required` is on, or when the panel is not disarmed |
| Disarming | Always needs a code |
| Trigger | `alarm_trigger` needs an admin or a valid code |
| No codes set | Panel is admin-only |
| Bound codes | A code can be bound to one user |
| Last code | Cannot be removed while `code_arm_required` is on |
| Lockout | Five wrong codes lock that user and source for 60 seconds, doubling up to 15 minutes. Survives restarts. Admin clears it with `alarm_control_panel/clear_lockout`. The panel shows `locked_out_until` |
| Voice | Assist never disarms an alarm panel |

The keypad holds the code only while you type and clears it after each action; the app does not store it.

## Locks

Locks have their own lockout per lock. Locking and unlocking through Assist needs a confirmation. Matter locks accept a PIN; Z-Wave and virtual locks work through their services.

## Camera motion alarm

Blueprint `homecore/camera_motion_alarm.yaml`: motion while the panel is armed triggers the alarm.

## Other virtual entities

Admins can also create: cover, fan, vacuum, valve, humidifier, water heater, select, number, text, date, time, datetime, button, event, image, siren, lawn mower and update.
