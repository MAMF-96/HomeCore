package com.homecore.smarthome.model

import kotlinx.serialization.Serializable

/** Device ecosystems the standalone Local Hub talks to directly — no Home Assistant server needed. */
@Serializable
enum class IntegrationKind(val label: String, val labelAr: String, val defaultPort: Int, val blurb: String) {
    MQTT("MQTT broker", "وسيط MQTT", 1883, "Zigbee2MQTT, Tasmota, ESPHome & any HA-discovery device"),
    SHELLY("Shelly", "شيلي", 80, "Gen1 & Gen2+ relays, plugs, dimmers"),
    TASMOTA("Tasmota (HTTP)", "تاسموتا (HTTP)", 80, "Sonoff & other Tasmota plugs, bulbs, sensors"),
    ESPHOME("ESPHome", "ESPHome", 80, "ESPHome nodes with web_server enabled"),
    CAMERA("IP camera", "كاميرا IP", 80, "ONVIF, RTSP, MJPEG & snapshot Wi-Fi cameras"),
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
    val enabled: Boolean = true,
)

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
