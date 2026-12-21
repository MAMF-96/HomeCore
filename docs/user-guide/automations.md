# Automations, scripts, scenes and blueprints

Tab: **Automations**. Reference for every field: `../AUTOMATIONS.md`. Configs use Home Assistant's YAML, so most HA automations can be pasted.

## Block editor

1. Press add. Fill in the name and pick a mode: `single`, `restart`, `queued` or `parallel`.
2. Add **triggers** (state, numeric state, time, time pattern, sun, event, HomeCore start/stop, template, calendar, webhook on a server, device).
3. Add **conditions** (state, numeric state, time, sun, template, and/or/not, trigger id).
4. Add **actions** (call an action, delay, wait for a template or trigger, choose, if/then/else, repeat, parallel, sequence, variables, stop, fire an event, activate a scene).
5. Use the per-block menu to enable or disable, reorder, duplicate or edit YAML. Undo and redo are available. Save.

Switch to YAML for the whole config at any time. Validation messages show the path of the problem.

## Run and debug

- Toggle the enable switch, or run an automation by hand.
- **Traces** show the last 5 runs: the step timeline with timings, results, changed variables and errors.
- Modes: `single` drops a new run while one is active, `restart` restarts, `queued` and `parallel` allow up to `max` (default 10).

## Scripts and scenes

Scripts are action sequences with optional fields. Scenes store entity states; use **Capture current states** in the scene editor to record what your devices do now.

## Blueprints

Press **From blueprint**, pick one, fill in its inputs, save. Built in: `homecore/motion_light.yaml`, `homecore/turn_off_after.yaml`, `homecore/notify_on_state.yaml`, and `homecore/camera_motion_alarm.yaml` (server). A blueprint in use cannot be deleted. Importing by URL is not available; paste YAML instead.

## Natural-language drafts

In Assist (text or voice) say or type a sentence such as "when the front door opens then turn on the hall light". Assist returns a **draft** and opens it in the editor. Nothing is saved until you review and save it. Works in English and Arabic.

## Suggestions

System, Suggestions (server only, admin): routines found in the last 14 days of history, such as time or sun-based routines, scenes when everyone leaves or arrives after dark, and energy insights (a device left on at 3 am). Each suggestion opens as a draft; you can dismiss it. Entities already used by an automation are skipped. Nothing leaves the server.

## Helpers

Tab Helpers: `input_boolean`, `input_number`, `input_select`, `input_text`, `input_datetime`, `input_button`, `counter`, `timer`, `schedule`, template sensors, `utility_meter`, `derivative`, `min_max`, `threshold`. Create with a form or YAML.

## Developer tools

States (view and set), Actions (call with YAML data and optional response), Template (live render, sandboxed), Events (fire and listen).
