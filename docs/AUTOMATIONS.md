# Automations, scripts, scenes, helpers and templates (Phase 1)

HomeCore's automation engine lives in `:core` (`com.homecore.smarthome.automation`, `…template`, `…yaml`) on top of
the entity layer (`EventBus`, `StateMachine`, `ServiceRegistry`). It runs in the app's Local Hub when the entity layer
is on, and in `:server` (always). Configs use Home Assistant's format, so most HA YAML can be pasted as is.

`AutomationSystem` bundles everything: `automations`, `scripts`, `scenes`, `blueprints`, `helpers`, `traces`,
`webhooks`, the home location and `sun.sun`. Everything is persisted through `KeyValueStore` (keys `core.automations`,
`core.automations.state`, `core.scripts`, `core.scenes`, `core.blueprints`, `core.helpers.<type>`,
`core.helpers.restore`, `core.config`); each document is `{"version":1,…}` and a corrupt one is moved to `<key>.corrupt`.

## Automations

```yaml
alias: Hall light at night
mode: restart                      # single (default) | restart | queued | parallel; max: 10; max_exceeded: silent
triggers:
  - trigger: state                 # `platform:` is accepted too
    entity_id: binary_sensor.hall_motion
    to: "on"
    for: "00:00:05"
conditions:
  - condition: sun
    after: sunset
actions:
  - action: light.turn_on          # `service:` is accepted too
    target: {entity_id: light.hall}
    data: {brightness_pct: "{{ 30 if now().hour >= 23 else 80 }}"}
  - wait_for_trigger: [{trigger: state, entity_id: binary_sensor.hall_motion, to: "off", for: 120}]
    timeout: "00:10:00"
  - action: light.turn_off
    target: {entity_id: light.hall}
```

**Triggers:** `state` (`from`/`to`/`not_from`/`not_to`/`attribute`/`for`, lists, templates in `for`), `numeric_state`
(`above`/`below` as numbers or entity ids, `attribute`, `value_template`, `for`), `time` (`at`: `HH:MM[:SS]`, an
`input_datetime` or timestamp sensor, `offset`, `weekday`), `time_pattern` (`hours`/`minutes`/`seconds`, `/n`),
`sun` (`sunrise`/`sunset` with `offset`, computed locally with NOAA formulas from the home location), `event`
(`event_type`, `event_data` subset match), `homeassistant` (`start`/`shutdown`; fired as `homecore_started` /
`homecore_stop`), `template` (re-rendered when a referenced entity changes, every minute when it uses `now()`, `for`),
`calendar` (`entity_id`, `event: start|end`, `offset`; fires once per event, `trigger.calendar_event` has `summary`, `start`, `end`, `location`, `description`; works with any entity that answers `calendar.get_events`), `webhook` (`webhook_id`, `allowed_methods`, `local_only`; server only) and `device` (treated as `state` on its
`entity_id`). Each trigger may have `id`, `variables` and `enabled: false`. The `trigger` variable carries HA's fields
(`platform`, `entity_id`, `from_state`, `to_state`, `for`, `event`, `json`, `query`, `idx`, `id`, …).

**Conditions:** `state`, `numeric_state`, `time` (`after`/`before`/`weekday`, wraps midnight), `sun`
(`after`/`before` with offsets), `template` (also the plain-string shorthand), `and`/`or`/`not`, `trigger` (`id`),
`device` (as `state`).

**Actions:** service call (`action`, `target`, `data`; `response_variable` stores the service response, e.g. `weather.get_forecasts` or `calendar.get_events`), `delay`, `wait_template` and
`wait_for_trigger` (`timeout`, `continue_on_timeout`; result in `wait`), `choose` (+ `default`), `if`/`then`/`else`,
`repeat` (`count`, `while`, `until`, `for_each`; at most 10 000 iterations), `parallel`, `sequence`, `variables`
(HA 2025.4 scoping: an inner `variables` updates an outer variable of the same name, new names stay local), `stop`
(`error: true` aborts), `event` (`event_data` templated), `scene` (shorthand for `scene.turn_on`), and conditions as
actions. Every action accepts `enabled: false` and `continue_on_error`.

**Modes:** `single` (a new run while one is active is dropped with a warning unless `max_exceeded: silent`),
`restart`, `queued` and `parallel` (both with `max`, default 10).

**Entities and services:** each automation is `automation.<slug>` (`on`/`off`, `unavailable` when invalid, attributes
`id`, `last_triggered`, `mode`, `current`, `max`, `source`, `error`) with `automation.turn_on|turn_off|toggle|trigger|reload`.
`automation_triggered` is fired on each run. The enabled flag and `last_triggered` survive restarts.

**Traces:** the last 5 runs per automation and script, step by step (`trigger/0`, `condition/0`, `action/0`,
`action/1/choose/0/sequence/0`, `action/2/repeat/sequence/0`, …) with changed variables, results and errors, and the
outcome (`finished`, `failed_conditions`, `failed_single`, `failed_max_runs`, `cancelled`, `aborted`, `error`).

## Scripts and scenes

Scripts (`script.<id>`, `on` while running) have `alias`, `mode`, `max`, `fields` (defaults are applied) and `sequence`.
`script.<id>` waits for the run to end (errors propagate); `script.turn_on` starts it in the background;
`script.turn_off`, `script.toggle` and `script.reload` exist too.

Scenes are `{name, entities: {entity_id: state | {state, attributes…}}}`. `scene.turn_on` / `scene.apply` reproduce
states for lights (brightness, colour temperature, colours), climate, covers, locks, `input_*`, `number`, `select`,
`text`, counters and anything with `turn_on`/`turn_off`. `scene.create` makes dynamic scenes (`entities` and/or
`snapshot_entities`), `scene.delete` removes them. The app's own scenes appear as `scene.*` entities too (source
`legacy`).

## Blueprints

Blueprints (`blueprint:` header with `domain`, `input`, optional input `sections`) are stored by path; an automation or
script uses one with `use_blueprint: {path, input}` and every `!input name` is substituted (defaults apply). Import
takes YAML text (`blueprint/import`); URL import is not implemented. Built-ins: `homecore/motion_light.yaml`,
`homecore/turn_off_after.yaml`, `homecore/notify_on_state.yaml`. A blueprint in use cannot be deleted.

## Helpers

Created through the API (or `HelperManager.create`); ids are slugs of the name, unique across helper types. State is
restored after a restart.

| Type | Entity | Services |
|---|---|---|
| `input_boolean` | `input_boolean.*` | `turn_on`, `turn_off`, `toggle` |
| `input_number` | `input_number.*` (`min`, `max`, `step`, `mode`) | `set_value`, `increment`, `decrement` |
| `input_select` | `input_select.*` | `select_option`, `select_next`/`select_previous` (`cycle`), `select_first`/`select_last`, `set_options` |
| `input_text` | `input_text.*` (`min`, `max`, `pattern`) | `set_value` |
| `input_datetime` | `input_datetime.*` (`has_date`, `has_time`) | `set_datetime` (`date`, `time`, `datetime`, `timestamp`) |
| `input_button` | `input_button.*` | `press` |
| `counter` | `counter.*` (`initial`, `step`, `minimum`, `maximum`) | `increment`, `decrement`, `reset`, `set_value` |
| `timer` | `timer.*` (`duration`, `restore`) | `start`, `pause`, `cancel`, `finish`, `change`; events `timer.started/finished/…` |
| `schedule` | `schedule.*` (weekday blocks `from`/`to`) | – |
| `template` | `sensor.*` / `binary_sensor.*` (`template_type`, `state`, `availability`, unit, device class) | – |
| `utility_meter` | `sensor.*` (`source`, `cycle`, `net_consumption`) | `utility_meter.reset`, `utility_meter.calibrate` |
| `derivative` | `sensor.*` (`source`, `unit_time`, `round`) | – |
| `min_max` | `sensor.*` (`type`: min/max/mean/median/last/range/sum) | – |
| `threshold` | `binary_sensor.*` (`lower`, `upper`, `hysteresis`) | – |

Also: `sun.sun`, `homeassistant.turn_on|turn_off|toggle|reload_all`, `notify.notify`,
`persistent_notification.create` and `<input domain>.reload`.

## Templates

A sandboxed Jinja subset: `{{ … }}`, `{% if/elif/else %}`, `{% for … in … if … %}…{% else %}`, `{% set %}` (also
`ns.attr` with `namespace()`), whitespace control (`{%-`, `-%}`), comments. Expressions: literals, lists, dicts,
attribute/item access, slices, arithmetic (`+ - * / // % **`), comparisons, `and/or/not`, `in`, `~`,
`x if c else y`, filters (`|`) and tests (`is`).

- Globals: `states` (`states('x')`, `states.light`, `states.light.kitchen.state`), `is_state`, `state_attr`,
  `is_state_attr`, `has_value`, `expand`, `now`, `utcnow`, `today_at`, `as_timestamp`, `as_datetime`, `as_local`,
  `strptime`, `timedelta`, `float`, `int`, `bool`, `round`, `abs`, `min`, `max`, `range`, `namespace`, `dict`, `iif`,
  `is_number`, `zip`, `pi`, `e`.
- Filters: `float`, `int`, `bool`, `round` (`floor`/`ceil`/`half`), `abs`, `sqrt`, `log`, `sin`/`cos`/`tan`,
  `multiply`, `default`/`d`, `string`, `lower`, `upper`, `capitalize`, `title`, `trim`, `replace`, `length`/`count`,
  `first`, `last`, `list`, `join`, `sum`, `min`, `max`, `sort`, `reverse`, `unique`, `map`, `select`, `reject`,
  `selectattr`, `rejectattr`, `items`, `dictsort`, `batch`, `slugify`, `tojson`/`to_json`, `from_json`,
  `as_timestamp`, `as_datetime`, `as_local`, `timestamp_local`, `timestamp_utc`, `timestamp_custom`, `regex_match`,
  `regex_search`, `regex_findall`, `regex_findall_index`, `regex_replace`, `contains`, `iif`, `split`, `is_number`,
  `has_value`, `state_attr`, `is_state`, `expand`.
- Tests: `defined`, `undefined`, `none`, `number`, `integer`, `float`, `string`, `boolean`, `true`, `false`,
  `mapping`, `sequence`, `list`, `iterable`, `datetime`, `even`, `odd`, `divisibleby`, `in`, `contains`, `match`,
  `search`, `is_number`, `has_value`, `is_state`.
- Datetimes support `.hour`, `.weekday()`, `.isoformat()`, `.timestamp()`, `.strftime()`, `.replace()`, arithmetic
  with `timedelta`; strings, lists and dicts have the common Python methods (`split`, `startswith`, `get`, `items`, …).
- Results of `data`/`variables` are typed like HA's `parse_result` (`"42"` → 42, `"[1, 2]"` → list, `"True"` → true,
  `"None"` → null). The `wait`, `trigger`, `this`, `repeat` and script variables are available.

**Sandbox:** no attribute access to anything but values, states, datetimes and the listed methods (no reflection, no
`__…__`), at most 200 000 evaluation steps, 10 000 items per sequence/range, 256 KB of output, 1 s wall time, parser
depth 64 and regex patterns of at most 256 characters. A violation raises a template error (the action fails, the
trace says why).

## YAML

`Yaml` (common code, no dependency) parses the subset used in configs: block and flow mappings/sequences, plain,
quoted, literal (`|`) and folded (`>`) scalars, comments, YAML 1.2 scalars (`on`/`off`/`yes`/`no` stay strings),
`!input` and `!secret` tags. Anchors, aliases, other tags and duplicate keys are rejected with a line number.

## The app's automations

In the Local Hub with the entity layer on, the app's rules (`AutomationRule`) are converted by
`LegacyAutomationMigration` into HA configs with id `legacy_<rule id>` (source `legacy`, read-only through the API) and
run on this engine; the old `AutomationEngine` keeps running only without the entity layer. Devices resolve to their
entities through the registry (re-converted when the registry changes); a device command becomes the equivalent
service call, or `homecore.device_command` while the device is unknown; app scenes become `scene.*` entities
(`homecore.run_scene` as fallback). Automations created through the API appear in the app's list as read-only rules
(toggle, run and delete work). The app's old rule editor is unchanged; HA configs are edited in the Automations tab (see `docs/DASHBOARDS.md`):
block editor for every trigger / condition / action type, nested blocks, YAML, blueprints with input forms, scene
capture, trace timeline. Without a server or the Local Hub entity layer these run on the app's own workspace.

## Server API

See `docs/SERVER.md` → *Automations*.

## Not implemented yet

`mqtt`, `zone`, `tag`, `conversation` and real device triggers;
`group` and `template` YAML integrations other than the helper; blueprint import by URL; YAML anchors;
`homecore.yaml` packages; AI assist.

## Phase 4 additions

- Trigger `zone` (`entity_id`, `zone`, `event: enter|leave`) and condition `zone` evaluate device_tracker / person
  positions against zones; tested with virtual time.
- Event `script_started`, and event `mobile_app_notification_action` fired when a notification action button is pressed.

## Phase 5 additions

- **Blueprint** `homecore/camera_motion_alarm.yaml`: a motion sensor (camera motion) triggers an alarm panel while it is
  in one of the armed states (default away, night, vacation).
- **Drafting from language** (no external LLM): Assist turns "when the front door opens after sunset turn on the hall
  light", "every day at 7:30 turn on the coffee machine" or "عندما يفتح الباب الأمامي بعد الغروب شغل نور الممر" into
  an automation draft (state, sun and time triggers; after sunset / before sunrise / nobody home conditions; turn on/off,
  toggle, open/close, lock/unlock, notify actions). `homecore/assist/draft_automation` returns the same draft; the
  app opens it in the editor, unsaved. Unclear parts are listed in `problems`.
- **Suggestions** (`homecore/suggestions/list`, server with recorder): routines at a time or relative to sunset/sunrise
  (when the times follow the sun more closely), presence-based scenes and energy insights; "Create automation" opens
  the suggestion in the editor. Dismissed suggestions stay hidden.
- **intent_script**: an Assist intent can run actions in script syntax and answer with a template
  (`{{ slots.name }}`), set in the Assist settings (admin). Admins may run every intent script; other users only when the
  script has `allow_users: true`. Voice runs of scripts, scenes and automations ask for a spoken "yes" first unless listed in `no_confirm`.
