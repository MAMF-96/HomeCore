# Testing

## Unit and UI tests

| Command | Runs |
|---|---|
| `./gradlew :core:desktopTest` | Core tests on the JVM (engine, parsers, integrations against fakes) |
| `./gradlew :server:test` | Server tests (Ktor test host, in-process fakes for SMTP, webhook, Wyoming, controller) |
| `./gradlew :composeApp:desktopTest` | Compose UI tests (`runComposeUiTest`) and regression tests |
| `./gradlew :composeApp:testDebugUnitTest` | Android unit tests |

## Live tests against simulators

`tools/localhub-sim/fake_lan.py` simulates a LAN: Zigbee2MQTT, an HA-discovery plug, Tasmota (MQTT and HTTP), Shelly Gen2, ESPHome web_server, an ONVIF/MJPEG/snapshot camera (:8084), a V720 camera (:6123), LawMate PV cameras (Novatek :8085 with events on :3333, HiSilicon :8086), a Hue bridge (:8087), a Sonos player (:8088), and Open-Meteo plus an iCal feed (:8089).

```sh
pip install paho-mqtt
tools/localhub-sim/run.sh          # starts mosquitto on 1883 and the simulator, then runs the live test
```

`run.sh` runs: `LOCAL_HUB_LIVE=1 ./gradlew :composeApp:desktopTest --tests '*LocalHubLiveTest*' --rerun -i`. Needs `mosquitto` and `python3` with `paho-mqtt`.

## Environment flags

| Flag | Effect |
|---|---|
| `LOCAL_HUB_LIVE=1` | Enables the live tests that need the simulator |
| `HOMECORE_ALLOW_INSECURE_TEST=1` | Lets Hue use plain http when the integration also has `options.scheme=http` and `allow_insecure_test=true`. Tests only |
| `PHASE3_SCREENSHOT_DIR`, `PHASE4_SCREENSHOT_DIR`, `PHASE5_SCREENSHOT_DIR` | Output folder for screenshot tests; they render nothing when unset |
| `HA_URL_HOST`, `HA_TOKEN` | Optional, for tests against a real Home Assistant |

## Screenshots

```sh
PHASE3_SCREENSHOT_DIR=$PWD/docs/images ./gradlew :composeApp:desktopTest --tests '*Phase3ScreenshotTest*'
```

Same for `Phase4ScreenshotTest` and `Phase5ScreenshotTest`.

## What is not covered

Android, iOS and wasm actuals are compiled but never run in CI. Hue over real pinned TLS, Cast, Sonos, CalDAV providers, Z-Wave, Matter, HomeKit interoperability, Wyoming sidecars and real notification providers were not tested against the real thing.
