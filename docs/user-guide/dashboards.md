# Dashboards

Tab: **Dashboards**. Model and schemas: `../DASHBOARDS.md`.

## Use

- The dashboard menu switches between the default dashboard, others, and creates or deletes dashboards. With no saved dashboard HomeCore shows a generated one: an Overview with a section per area, then per-domain sections, and an Automations view.
- Views appear as tabs. Layouts: masonry, sections, panel, sidebar.
- Cards read entities live. Camera cards play the matching camera, markdown cards render templates.

## Edit mode

| Action | How |
|---|---|
| Add a card | Picker grouped by category with live previews |
| Reorder | Long-press and drag on touch, grip handle with a mouse, or move earlier and later buttons |
| Resize | Width minus and plus (a 12-column grid) |
| Configure | A form per card with an entity search, or YAML per card |
| Views and sections | Add, edit, remove, reorder; masonry and sections keep their cards when switched |
| Whole dashboard | YAML with validation messages |
| Undo, redo | Up to 100 steps |
| Save or Discard | Buttons at the top |

## Card types

`tile`, `button`, `entities`, `glance`, `light`, `thermostat`, `media-control`, `gauge`, `sensor`, `history-graph`, `picture-entity`, `weather-forecast`, `calendar`, `markdown`, `map`, `heading`, `conditional`, `horizontal-stack`, `vertical-stack`, `grid`, plus `logbook`, `statistics-graph`, `energy-summary` and `alarm-panel`. Tiles support HA `features` (use `features: auto` for domain defaults).

The `map` card downloads OpenStreetMap tiles only after you consent once and always shows attribution.

## Import and export

Paste HA raw-config YAML or JSON, an HA storage file, a list of views or a single view. Cards without a `type` are dropped with a warning. Limits: 2,000 cards, nesting depth 12, 1,000,000 characters.

## Server dashboards

On a HomeCore server admins manage shared dashboards. Any user can create personal dashboards (up to 20) and edit only their own. Admin-only dashboards are hidden from others. Plugins can add `plugin-*` dashboards.

## Not done

Picture-elements, webpage cards, card visibility rules, themes and kiosk mode, drag between views.
