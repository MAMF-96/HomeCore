# Plugin authoring

A plugin is one YAML or JSON manifest, at most 512 KiB. It is data, not code. User view: `../user-guide/plugins.md`. Source of truth: `core/.../plugins/PluginManifest.kt`.

## Manifest

Metadata keys: `id`, `name` (max 80), `version` (semver, max 40), `author` (max 80), `description` (max 2000), `homecore_min`, `permissions`, `homepage`, `icon`, `name_ar`, `description_ar`. Unknown keys are refused.

```yaml
id: demo-weather-card
name: Demo weather card
version: 1.0.0
author: Example Org
description: A card preset and a template sensor
permissions: [cards, template_entities]
cards:
  - name: Outdoor temperature
    config:
      type: tile
      entity: sensor.outdoor_temperature
template_entities:
  - name: Feels hot
    state: "{{ states('sensor.outdoor_temperature') | float(0) > 30 }}"
```

## Sections and permissions

| Section | Permission | Rules |
|---|---|---|
| `blueprints` | `blueprints` | |
| `dashboards` | `dashboards` | `url_path` must start with `plugin-` |
| `cards` | `cards` | each needs `name` and `config` |
| `template_entities` | `template_entities` | each needs `name` and `state` |
| `virtual_entities` | `virtual_entities` | no locks, alarms or codes |
| `rest_sensors` | `rest:<host>` | https GET to named hosts, at least 30 s, never private addresses; each needs `name` |
| `command_line_sensors` | `command_line` | argv (no shell); each needs `name`; refused unless the operator sets `HOMECORE_ALLOW_COMMAND_LINE=1` |
| `wyoming` | `wyoming` | endpoints are offered; applied only by an admin |
| `sentences` | `sentences` | intents are namespaced `plugin:<id>:<intent>` and may not clash with built-ins |

A section without its permission is refused. Install requires `accepted_permissions` equal to the manifest's `permissions`.

## Signing (Ed25519)

The signature is base64 over the exact manifest bytes. The public key is base64 of the raw 32 bytes or of an X.509 SubjectPublicKeyInfo.

```sh
openssl genpkey -algorithm ed25519 -out plugin.key
openssl pkey -in plugin.key -pubout -outform DER | base64 -w0 > plugin.pub          # X.509 form
openssl pkeyutl -sign -rawin -inkey plugin.key -in plugin.yaml | base64 -w0 > plugin.sig
```

Trust and install over the WebSocket (admin):

```text
> {"id":1,"type":"homecore/plugins/keys/add","name":"example-org","public_key":"<plugin.pub>","plugin_ids":["demo-weather-card"]}
> {"id":2,"type":"homecore/plugins/inspect","manifest":"<yaml text>"}
> {"id":3,"type":"homecore/plugins/install","manifest":"<yaml text>","signature":"<plugin.sig>","accepted_permissions":["cards","template_entities"]}
```

For a local test use `"allow_unsigned": true` instead of `signature`. Install downgrades are refused; a failed update restores the previous version.

## Catalog

An admin sets an https index URL (`homecore/plugins/catalog/set`), then `refresh` and `catalog/install` (`plugin_id`, `accepted_permissions`). Catalog entries are signed like local installs.
