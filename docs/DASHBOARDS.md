# Dashboards, editors and developer tools (Phase 3)

## Model (`:core`, `com.homecore.smarthome.dashboard`)

A dashboard is a Lovelace-style config: `LovelaceConfig` → `views` (`LovelaceView`: title, path, icon, type
`masonry` / `sections` / `panel` / `sidebar`) → `cards`, or `sections` (`LovelaceSection`, `type: grid`) → cards. Cards
stay as JSON objects, so options the app does not know survive a round trip; unknown keys on configs and views are kept
in `extra`.

- **Import / export**: `Lovelace.fromYaml` / `fromJsonText` / `parse` accept HA's raw-config YAML or JSON, HA's storage
  file (`data.config`), a bare list of views, or a single view. Cards that are not mappings or lack a `type` are dropped
  with a warning. Caps: 2,000 cards, nesting depth 12, 1,000,000 characters per saved config. `toYaml()` / `toJson()`
  export.
- **Card schemas** (`CardSchemas`): 20 card types (`tile`, `button`, `entities`, `glance`, `light`, `thermostat`,
  `media-control`, `gauge`, `sensor`, `history-graph`, `picture-entity`, `weather-forecast`, `calendar`, `markdown`,
  `map`, `heading`, `conditional`, `horizontal-stack`, `vertical-stack`, `grid`) with typed fields
  (entity / entities / string / template / number / boolean / select / icon / cards / card / yaml), default widths and
  suggested domains. `validate(card)` and `validate(config)` report errors and warnings with paths
  (`views[0].cards[2].entity`), including unknown entities. Width is HA's `grid_options.columns` out of 12.
- **Default dashboard** (`DefaultDashboard.generate`): shown when nothing is saved. An *Overview* sections view with one
  section per area (sorted by name, heading card with icon), then per-domain sections for the rest, and an
  *Automations* view with automations, scripts, scenes and helpers. `sun`, `zone`, `update` and similar are skipped.
- **Storage** (`DashboardStore` over a `KeyValueStore`): dashboard list in `core.lovelace.dashboards`, each config in
  `core.lovelace.config.<url_path>` (default dashboard: `lovelace`). Url paths: lowercase letters, digits, `_` and `-`,
  must contain a dash, not reserved, at most 64 characters. Dashboards may be personal (`user_id`) and admin-only
  (`require_admin`).
- **Editor reducer** (`DashboardEditorState.reduce`): add / remove / duplicate / move (within and across sections) /
  resize / update cards, add / edit / remove / reorder views (masonry ↔ sections keeps the cards), add / remove sections,
  replace from YAML, undo / redo (100 steps, consecutive edits of one card can coalesce), dirty tracking. Cards carry
  stable keys for the UI.

## Server (WebSocket, HA-compatible)

| Command | Who | |
|---|---|---|
| `lovelace/dashboards/list` | any user | dashboards visible to the caller (personal ones only to their owner, `require_admin` only to admins) |
| `lovelace/dashboards/create` | admin; any user with `personal: true` | `url_path`, `title`, `icon`, `show_in_sidebar`, `require_admin`; at most 20 personal dashboards per user. A personal dashboard's stored url_path gets a random 8-character suffix (`<url_path>-xxxxxxxx`), so users cannot collide with or see each other's paths; use the url_path in the reply |
| `lovelace/dashboards/update`, `.../delete` | admin, or the owner of a personal dashboard | `dashboard_id` |
| `lovelace/config` | any user who can see it | `url_path` (null = default); `config_not_found` when none was saved |
| `lovelace/config/save`, `lovelace/config/delete` | admin (shared / default), owner (personal) | `config` as an object or a YAML string; validated. A config over 1 MB is refused before parsing; personal configs of one user together at most 5 MB |
| `fire_event` | admin | `event_type`, `event_data` |
| `homecore/states/set` | admin | `entity_id`, `state`, `attributes` (Developer Tools; the integration overwrites it on its next update) |

## App

The app talks to a `HubApi` (`:core`, `hub/`): `ServerHubApi` over the server's WebSocket in HomeCore Server mode,
`LocalHubApi` on the Local Hub's entity layer when it is on, and otherwise on the app's own **workspace**
(`AppWorkspace`): an in-process entity runtime that mirrors the current backend's devices as entities and runs its own
HA-style automations, scripts, scenes, helpers and dashboards (stored under `workspace.` in the app's preferences).
Device commands from it go through the active repository.

New tabs: **Dashboards** (opened at start when a saved dashboard exists; otherwise Home stays first), **Automations**,
**Helpers**, **Developer tools**. On phones the bottom bar shows Dashboards, Home, Cameras, Automations and *More*.

- **Dashboards**: dashboard menu (default, others, new — personal on a server — and delete), view tabs with icons, a
  lazy grid with stable keys (2 columns on phones, 4 / 6 / 8 on larger windows; cards span by their 12-column width;
  panel views use one column). Cards read entities through a `derivedStateOf` per entity, so a state change only
  recomposes the cards that show it. Camera cards play the matching device's feed; markdown cards render templates on
  the hub (debounced); sensor and history-graph cards draw what the app has seen since it started.
- **Edit mode**: add card (picker by category with live previews), drag to reorder (long-press on touch, the grip handle
  with a mouse; move earlier / later buttons and accessibility actions too), resize (width − / +), per-card form generated
  from the schema with an entity picker (search), YAML per card and for the whole dashboard with validation messages,
  undo / redo, add / edit / delete views (title, path, icon, layout), sections, Save / Discard.
- **Automations / scripts / scenes**: list with enable switch, run, traces (run list and step timeline with timings,
  results, changed variables and errors), edit and delete. Block editor: triggers, conditions and actions with a form
  per type (entity pickers, durations, times, weekdays, action suggestions from the hub's services, targets, YAML for
  data), nested `choose` / `if` / `repeat` (count / while / until / for each) / `parallel` / `sequence` /
  `wait_for_trigger`, enable / disable, reorder, duplicate, per-block YAML, YAML for the whole config, undo / redo.
  *From blueprint*: pick a blueprint, fill its inputs (by selector), save. Scene editor: entities with their captured
  states, *Capture current states*.
- **Helpers**: per type list; create / edit with a form (or YAML) for `input_*`, `counter`, `timer`, `schedule`,
  template sensors, `utility_meter`, `derivative`, `min_max`, `threshold`; delete.
- **Developer tools**: States (filter, pick, set state with YAML attributes), Actions (call with YAML data, optional
  response), Template (live render, sandboxed), Events (fire, listen to one type or all).

All new strings exist in English and Arabic (`ui/strings/Phase3Strings.kt`, `LocalStrings.current.p3`); the layout
follows RTL.

## Not done yet

Card types beyond the 20 above (picture-elements, statistics graph, energy, logbook, alarm panel, webpage), a real map,
card `features` (tile controls), per-card visibility rules, themes and kiosk mode (M3.3), drag across views, and
history from the server's recorder in sensor cards (they use what the app saw).

## Phase 4 cards

`map` (OpenStreetMap tiles with one-time consent, in-memory tile cache, attribution always shown, zones and person
markers filtered by privacy), `logbook`, `statistics-graph` (uses `recorder/statistics_during_period`) and
`energy-summary`. The System tab hosts the full Logbook, Energy and Registry screens.

## Phase 5 cards

- **`alarm-panel`** (`entity` = `alarm_control_panel.*`, optional `name`, `states`): state, keypad and the arm modes the
  panel supports (`supported_features`) or the listed `states`. The code is only held while typing and cleared after
  every action; the hub checks it (hashed), the app never stores it. The keypad stays left to right in Arabic.
- **Tile features**: a tile draws HA `features` (`[{type: cover-open-close}, ...]`) or, with `features: auto`, the
  defaults of its domain: `cover-open-close`, `cover-position`, `cover-tilt-position`, `fan-speed`, `vacuum-commands`,
  `lawn-mower-commands`, `valve-open-close`, `target-humidity`, `target-temperature`, `water-heater-operation-modes`,
  `select-options`, `numeric-input`, `button`, `siren`, `lock-commands`, `update-actions`, `alarm-modes`.
- The card picker suggests the new domains (valve, humidifier, water_heater, vacuum, lawn_mower, siren, select, number,
  text, update) for button cards; plugins can ship card presets (`homecore/plugins/cards`) and `plugin-*` dashboards.
