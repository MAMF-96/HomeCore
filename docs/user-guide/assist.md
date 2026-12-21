# Assist (voice and text)

Assist understands commands in English and Arabic (Modern Standard plus common dialect verbs). Open it with the Assist button in the app header (typed text, and voice where the platform supports it). Settings are in System, Assist.

## Examples

| Intent | Say or type |
|---|---|
| Turn on or off, toggle | "turn on the kitchen light", "شغل نور المطبخ" |
| Light settings | "set the hall light to 50%", colors |
| Climate | "set the temperature to 22" |
| State | "is the front door locked" |
| Covers | "open the living room blinds" |
| Media | pause, resume, next, set volume |
| Timers | "start a timer for 5 minutes", cancel |
| Shopping list | "add milk to the shopping list" |
| Scenes, scripts, automations | name them |
| Draft an automation | "when ... then ..." (draft only, never saved) |

Names may contain about one typo per five letters, use aliases, and Arabic names (device or area Arabic names and area aliases). Answers use the language of the question.

## Exposure

Assist acts only on **exposed** entities. Everyday domains are exposed by default; alarm panels, cameras, persons and updates are not. An admin changes this with the exposure list and can add aliases.

## Confirmations

Locks, garage doors and gates, water valves, entities in the `confirm` list, and scripts, scenes and automations need a spoken or typed "yes" within 30 seconds in the same conversation (unless listed in `no_confirm`). Alarm panels are never disarmed by voice. Non-admin users are also limited by the service permissions.

## Admin settings

System, Assist: default language, custom sentences (validated), intent scripts (speech template plus actions; other users may run them only with `allow_users`), `no_confirm`, and the Wyoming endpoints.

## Speech to text and text to speech (Wyoming)

The server speaks the Wyoming protocol over TCP to sidecars:

| Service | Image or project | Default port |
|---|---|---|
| Speech to text | wyoming-faster-whisper | 10300 |
| Text to speech | wyoming-piper | 10200 |

Set host and port as an admin in Assist settings. `tts.speak` (target `tts.homecore_piper`) synthesizes a message and plays it on a media player. Audio input is 16 kHz, 16-bit mono PCM, up to about 60 seconds. Wyoming was tested against a fake server only.

## Limits

Heavy commands are limited to 5 per second per connection. Assist errors are generic; details are in the server log.
