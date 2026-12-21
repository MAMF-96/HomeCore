# API reference

Generated from the server code (`server/src/main/kotlin/com/homecore/server/api`, `core/.../assist/FeatureApi.kt`, `core/.../system/SystemApi.kt`). Behavior and examples: `../SERVER.md`. "Admin" means owner or admin; others get `unauthorized` (WebSocket) or `403` (REST).

## WebSocket `/api/websocket`

Handshake: server `auth_required`, client `{"type":"auth","access_token":"..."}`, server `auth_ok` or `auth_invalid`. Then `{"id":N,"type":"<command>",...}` and `{"id":N,"type":"result","success":true|false,"result"|"error":{"code","message"}}`. Error codes: `invalid_format`, `unknown_command`, `not_found`, `service_failed`, `unauthorized`, `not_supported`, `template_error`, `unknown_error`, plus `rate_limited`, `too_large`, `consent_required`, `not_allowed`.

### Core

| Command | Admin | Notes |
|---|---|---|
| `get_states`, `get_services`, `get_config`, `ping` | no | |
| `call_service` | no | `domain`, `service`, `service_data`, `target`, `return_response`; subject to the service ACL |
| `subscribe_events` | no | Non-admins: only `state_changed` and `automation_triggered` |
| `subscribe_entities`, `unsubscribe_events` | no | Compressed diff format |
| `auth/current_user`, `auth/long_lived_access_token`, `auth/list_tokens`, `auth/revoke_token` | no | Owners see and revoke all tokens |
| `history/history_during_period` | no | 31 days, 100 entities, 50,000 rows |
| `render_template` | no | Non-admin 10 per second |
| `fire_event`, `homecore/states/set` | yes | Developer tools |

### Registries, zones, persons

| Command | Admin |
|---|---|
| `config/area_registry/list`, `config/floor_registry/list`, `config/label_registry/list`, `config/device_registry/list`, `config/entity_registry/list`, `homecore/zones/list`, `homecore/persons/list` | no |
| `config/{area,floor,label}_registry/create|update|delete`, `config/device_registry/update`, `config/entity_registry/update|remove`, `homecore/zones/create|update|delete`, `homecore/persons/create|update|delete` | yes |

### Automation engine

| Command | Admin |
|---|---|
| `config/automation/list`, `config/script/list`, `config/scene/list`, `scene/capture`, `blueprint/list`, `homecore/automation/location` | no |
| `config/automation/config/get`, `automation/config`, `config/script/config/get`, `script/config`, `config/scene/config/get`, `trace/list`, `trace/get`, `automation/trace/list`, `automation/trace/get` | yes |
| `config/automation/config/set|delete`, `config/script/config/set|delete`, `config/scene/config/set|delete`, `automation/reload`, `script/reload`, `scene/reload`, `blueprint/import|save|delete`, `config/core/update` | yes |
| `<type>/list` for helper types | no |
| `<type>/create|update|delete` for `input_boolean`, `input_number`, `input_select`, `input_text`, `input_datetime`, `input_button`, `counter`, `timer`, `schedule`, `template`, `utility_meter`, `derivative`, `min_max`, `threshold` | yes |

### Dashboards

| Command | Admin |
|---|---|
| `lovelace/dashboards/list`, `lovelace/config` | no (visibility rules apply) |
| `lovelace/dashboards/create|update|delete`, `lovelace/config/save|delete` | yes for shared and default; a user may manage personal dashboards |

### Integrations, users, HomeKit

| Command | Admin |
|---|---|
| `homecore/integrations/list|upsert|remove|hue_pair|discover|action` | yes |
| `homecore/users/list|create` | yes |
| `homekit/status|configure|show_setup|reset_pairings` | yes |

### System

| Command | Admin |
|---|---|
| `backup/list|create|delete|download-token|restore|cancel_restore|schedule/get|schedule/set` | yes |
| `notify/targets/list|upsert|delete|test`, `notify/persistent/dismiss` | yes |
| `system_health/info`, `update/configure`, `update/check`, `homecore/wireguard/generate` | yes |
| `energy/save_prefs` | yes |
| `repairs/list`, `repairs/ignore`, `repairs/fix` | yes |
| `logbook/get_events`, `logbook/subscribe`, `recorder/statistics_during_period`, `recorder/list_statistic_ids`, `energy/get_prefs`, `energy/get_data`, `update/info`, `notify/persistent/list` | no |
| `homecore/mobile/register|unregister|devices|subscribe_notifications|update_location|notification_action` | no (own devices; admins see all) |

### Assist, media, todo, security

| Command | Admin |
|---|---|
| `conversation/process`, `conversation/agent/info`, `homecore/assist/draft_automation`, `homecore/assist/timers` | no |
| `assist_pipeline/run`, `assist_pipeline/pipeline/list` | no |
| `assist/expose/list`, `assist/expose/set`, `assist/aliases/set`, `assist/settings/get|set` | yes |
| `todo/item/list`, `todo/item/move`, `homecore/todo/lists`, `homecore/todo/create` | no |
| `homecore/todo/delete` | yes |
| `media_source/browse_media`, `media_source/resolve_media`, `media_player/browse_media` | no |
| `homecore/virtual/list|create|delete` | yes |
| `alarm_control_panel/codes/set|remove`, `alarm_control_panel/clear_lockout` | yes |

### Plugins and suggestions

| Command | Admin |
|---|---|
| `homecore/plugins/cards` | no |
| `homecore/plugins/list|install|uninstall|enable|inspect`, `homecore/plugins/keys/list|add|remove`, `homecore/plugins/catalog/get|set|refresh|install` | yes |
| `homecore/suggestions/list|dismiss` | yes |

## REST

| Method and path | Auth | Admin | Purpose |
|---|---|---|---|
| `GET /healthz` | none | no | `{"status":"ok","version"}` |
| `GET /api/onboarding` | none | no | Onboarding status |
| `POST /api/onboarding/users` | setup code or owner token | no | Create the owner (only while no user exists); rate limited |
| `POST /auth/token` | client credentials | no | `password`, `authorization_code`, `refresh_token` grants; rate limited |
| `POST /auth/revoke` | token in body | no | Revoke access, refresh or long-lived token |
| `POST /api/pairing/claim` | pairing code | no | Exchange a code for a token; 5 per minute per address |
| `POST /api/pairing/start` | Bearer | yes | New pairing code and payload |
| `POST /api/identity/challenge` | none | no | Server identity proof (`nonce`, `key_id`); rate limited |
| `POST /api/identity/enroll` | Bearer | no | Fetch identity credentials |
| `GET /api/` | Bearer | no | `{"message":"API running."}` |
| `GET /api/states`, `GET /api/states/{entity_id}` | Bearer | no | States (`404` when unknown) |
| `POST /api/services/{domain}/{service}` | Bearer | no | Call a service |
| `GET /api/config` | Bearer | no | Core config |
| `GET /api/history/period[/{start}]` | Bearer | no | `filter_entity_id`, `end_time`, `minimal_response`, `no_attributes`, `skip_initial_state` |
| `GET, POST, DELETE /api/config/{automation,script,scene}/config/{id}` | Bearer | yes | Config CRUD |
| `GET, HEAD, POST, PUT /api/webhook/{webhook_id}` | none | no | Feeds `webhook` triggers; 60 per minute; always `200` |
| `GET /api/backup/download/{token}` | single-use token | n/a | Backup file (token from `backup/download-token`, 60 s) |
| `GET /api/media/{token}` | signed token | n/a | Media or speech (5 minutes) |
| `GET /api/websocket` | in-band | | WebSocket |

Without a valid Bearer token Bearer routes answer `401`. Bodies over 1 MiB answer `413`.
