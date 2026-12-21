# Contributing

## Setup

JDK 21, Android SDK, Git. Clone and run `./gradlew :composeApp:desktopTest :server:test`. See `building.md` and `testing.md`.

## Conventions

| Topic | Rule |
|---|---|
| Layout | Shared logic in `:core`; UI in `:composeApp/commonMain`; platform code in the matching source set |
| Strings | Every user string exists in English and Arabic (`ui/strings`); layouts must work right to left |
| Secrets | Never log tokens, passwords or secret options; use the redaction helpers. Do not add credentials to fixtures |
| Network code | Every call has a timeout and a size cap; parsers are bounded; redirects stay on the same origin |
| Server commands | Decide admin or not and add it to the matching admin set; add a test; document it in `api.md` |
| Docs | Update `docs/` with the code. Do not invent features; verify names with grep |
| Scope | The `src/` React app is unrelated |

## Pull requests

1. Branch from the default branch. Keep changes focused.
2. Add or update tests; run the relevant Gradle tests.
3. State in the PR what was verified and what is only simulated. Do not claim hardware verification without a real device.
4. Do not commit `local.properties`, `data/` or secrets.
