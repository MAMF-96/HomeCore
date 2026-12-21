package com.homecore.smarthome.model

import kotlinx.serialization.Serializable

/** Device ecosystems the standalone Local Hub talks to directly — no Home Assistant server needed. */
@Serializable
enum class IntegrationKind(val label: String, val labelAr: String, val defaultPort: Int, val blurb: String, val defaultHost: String = "") {
    MQTT("MQTT broker", "وسيط MQTT", 1883, "Zigbee2MQTT, Tasmota, ESPHome & any HA-discovery device"),
    SHELLY("Shelly", "شيلي", 80, "Gen1 & Gen2+ relays, plugs, dimmers"),
    TASMOTA("Tasmota (HTTP)", "تاسموتا (HTTP)", 80, "Sonoff & other Tasmota plugs, bulbs, sensors"),
    ESPHOME("ESPHome", "ESPHome", 80, "ESPHome nodes with web_server enabled"),
    CAMERA("IP camera", "كاميرا IP", 80, "ONVIF, RTSP, MJPEG & snapshot Wi-Fi cameras"),
    /** Experimental: Naxclow "V720" / A9 mini cameras in AP (hotspot) mode, raw TCP on 192.168.169.1:6123. */
    V720("V720 camera (AP)", "كاميرا V720 (نقطة اتصال)", 6123, "A9 / Naxclow mini cameras over their own Wi-Fi hotspot (experimental)", "192.168.169.1"),
    /** LawMate PV-series cameras (PV-CC10W coffee cup…) on their own Wi-Fi: Novatek HTTP/XML API on 192.168.1.254, RTSP live view. */
    PV_NOVATEK("PV camera (LawMate)", "كاميرا PV (لوميت)", 80, "LawMate PV cameras (PV Cam Viewer, e.g. PV-CC10W coffee cup) over their own Wi-Fi", "192.168.1.254"),
    /** Philips Hue bridge (CLIP v2 over HTTPS, link-button pairing, SSE push). The app key is kept in [IntegrationConfig.password]. */
    HUE("Philips Hue", "فيليبس هيو", 443, "Hue bridge: lights, rooms, scenes, motion / temperature / light sensors, buttons"),
    /** Google Cast (Chromecast, Nest speakers, Android TV): CASTV2 over TLS. */
    CAST("Google Cast", "جوجل كاست", 8009, "Chromecast, Google / Nest speakers and displays, Android TV"),
    /** Sonos speaker: UPnP / SOAP on port 1400. */
    SONOS("Sonos", "سونوس", 1400, "Sonos speakers: playback, volume, groups"),
    /** Open-Meteo weather (no API key). [IntegrationConfig.host] is only a label; coordinates are in `options`. */
    WEATHER("Weather (Open-Meteo)", "الطقس (Open-Meteo)", 443, "Current weather and forecasts, no API key", "api.open-meteo.com"),
    /** Calendar: CalDAV (PROPFIND / REPORT) or a read-only iCal URL. */
    CALENDAR("Calendar", "التقويم", 443, "CalDAV server or iCal (.ics) URL"),
    /** Z-Wave network through a zwave-js-server sidecar (WebSocket, `ws://host:3000`). Inclusion / exclusion are admin actions. */
    ZWAVE("Z-Wave (zwave-js)", "زي-واف (zwave-js)", 3000, "Z-Wave network via zwave-js-server: switches, dimmers, locks, thermostats, sensors"),
    /** Matter fabric through a python-matter-server sidecar (WebSocket, `ws://host:5580/ws`). Commissioning is an admin action. */
    MATTER("Matter", "ماتر", 5580, "Matter devices via python-matter-server: lights, plugs, locks, blinds, thermostats, sensors"),
}

/** How the camera integration finds the video: AUTO tries ONVIF, then common MJPEG/snapshot paths, then RTSP. */
@Serializable
enum class CameraProtocol(val label: String) { AUTO("Auto"), MJPEG("MJPEG"), SNAPSHOT("Snapshot"), RTSP("RTSP"), ONVIF("ONVIF") }

const val DEFAULT_ONVIF_PATH = "/onvif/device_service"

@Serializable
data class IntegrationConfig(
    val id: String,
    val kind: IntegrationKind,
    val name: String,
    val host: String,
    val port: Int = kind.defaultPort,
    val username: String = "",
    val password: String = "",
    /** MQTT only: Home Assistant MQTT-discovery prefix. */
    val discoveryPrefix: String = "homeassistant",
    /** MQTT only: Zigbee2MQTT base topic. */
    val zigbee2mqttPrefix: String = "zigbee2mqtt",
    /** Camera only: stream path (`/video`, `/live`…) or a full `rtsp://` / `http://` URL. Blank = auto. */
    val streamPath: String = "",
    /** Camera only: still-image path (`/snapshot.jpg`…) or full URL. Blank = auto. */
    val snapshotPath: String = "",
    /** Camera only: ONVIF device-service path (vendors differ; WS-Discovery tells us). */
    val onvifPath: String = DEFAULT_ONVIF_PATH,
    /** Camera only. */
    val cameraProtocol: CameraProtocol = CameraProtocol.AUTO,
    /** V720 only: the camera's 12-hex Naxclow ID (hotspot `Nax_<ID>`). Blank = learnt from the camera. */
    val v720DeviceId: String = "",
    /** PV (Novatek) only: TCP port of the camera's event socket (3333 on real cameras; tests point it elsewhere). */
    val pvEventPort: Int = 3333,
    /**
     * Kind-specific settings (see docs/INTEGRATIONS.md): `fingerprint` (Hue pinned cert SHA-256), `latitude`, `longitude`,
     * `units` (weather), `url`, `mode`, `calendar_path` (calendar). Values of [SECRET_OPTION_KEYS] are credentials.
     */
    val options: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
)

/** Option keys whose values are credentials (never shown in lists, redacted in logs). */
val SECRET_OPTION_KEYS: Set<String> = setOf("url", "token", "app_key")

/** User edits that survive the device re-announcing itself (name, room, hidden). */
@Serializable
data class DeviceOverride(
    val name: String? = null,
    val room: RoomId? = null,
    val hidden: Boolean = false,
)

/** Everything the Local Hub persists. */
@Serializable
data class LocalHubState(
    val integrations: List<IntegrationConfig> = emptyList(),
    val automations: List<AutomationRule> = emptyList(),
    val scenes: List<SmartScene> = emptyList(),
    val overrides: Map<String, DeviceOverride> = emptyMap(),
)

sealed interface IntegrationHealth {
    data object Stopped : IntegrationHealth
    data object Connecting : IntegrationHealth
    data object Online : IntegrationHealth
    data class Failed(val message: String) : IntegrationHealth
}

data class IntegrationStatus(
    val config: IntegrationConfig,
    val health: IntegrationHealth,
    val deviceCount: Int,
)

/** Normalises what a user may paste for a V720 camera ID: `Nax_22000C013F96`, ` 22000c013f96 ` → `22000C013F96`. */
fun normalizeV720DeviceId(raw: String): String =
    raw.trim().removePrefix("Nax_").removePrefix("NAX_").removePrefix("nax_").filterNot { it.isWhitespace() || it == '_' || it == '-' || it == ':' }.uppercase()
