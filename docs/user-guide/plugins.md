# Plugins

System, Plugins (server, admin). A plugin is a declarative manifest. **No plugin code is loaded or executed on the server** (command-line sensors are a separate operator opt-in).

A plugin can contribute: blueprints, dashboards (`plugin-*`), card presets, template entities, virtual entities (no locks or alarms), REST sensors, command-line sensors, Wyoming endpoints and Assist sentences.

## Install flow

1. Inspect: shows exactly what the plugin asks for (permissions and contents).
2. Consent: you must approve **exactly** the manifest's permissions (`accepted_permissions`), or the install fails with `consent_required`. Updates need consent again.
3. Signature: install needs an Ed25519 signature over the exact manifest bytes by a **trusted key**, or `allow_unsigned` for a local import by an admin.
4. Enable or disable. Uninstall removes everything the plugin created. A failed update restores the previous version; downgrades are refused.

## Trusting a publisher

Add the publisher's public key with the plugin ids it may sign. A key is trusted only for those ids. Removing a key disables those plugins.

## Catalog

The catalog index URL is empty by default and must be https. Set it as admin, refresh, then install from the list. Available updates show as `update.plugin_<id>` entities.

## Permissions

| Permission | Allows |
|---|---|
| `blueprints`, `dashboards`, `cards`, `template_entities`, `virtual_entities`, `sentences`, `wyoming` | Matching manifest section |
| `rest:<host>` | HTTPS GET polling of that host only, at most every 30 s; never private, loopback or link-local addresses |
| `command_line` | Runs argv commands (no shell, 15 s limit, only `PATH` and `LANG`). Refused unless the operator sets `HOMECORE_ALLOW_COMMAND_LINE=1` |

Authoring: `../developer-guide/plugin-authoring.md`.
