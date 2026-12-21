package com.homecore.smarthome.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class RoomId(val labelEn: String, val labelAr: String) {
    ALL("All", "الكل"),
    LIVING_ROOM("Living Room", "الصالة"),
    BEDROOM("Bedroom", "غرفة النوم"),
    KITCHEN("Kitchen", "المطبخ"),
    OTHER("Other", "أخرى"),
}

@Serializable
enum class DeviceType { SWITCH, LIGHT, AC, SENSOR, CAMERA }

/** How a camera's [SmartDevice.streamUrl] is played: MJPEG/SNAPSHOT run everywhere, RTSP/HLS need a native player. */
@Serializable
enum class CameraStreamKind { MJPEG, SNAPSHOT, RTSP, HLS, /** Naxclow V720 raw-TCP JPEG + G.711 stream, served in-process by the V720 integration. */ V720 }

/** One-shot camera actions (cameras are otherwise read-only). */
@Serializable
enum class CameraAction { IR_ON, IR_OFF, FLIP_ON, FLIP_OFF, REBOOT }

@Serializable
enum class AcMode { COOL, HEAT, FAN, AUTO }

@Serializable
enum class RepositorySource { MOCK, LIVE }

@Serializable
enum class Protocol { WIFI, MQTT, LAN, MATTER }

/**
 * Single flat model for every device type. Type-specific fields are nullable so the
 * same object can be serialized to the hub, to Alexa/Google adapters and to local cache.
 */
@Serializable
data class SmartDevice(
    val id: String,
    val name: String,
    val nameAr: String,
    val room: RoomId,
    val type: DeviceType,
    val isOnline: Boolean = true,
    val isOn: Boolean = false,
    val protocol: Protocol = Protocol.MQTT,
    val ipAddress: String = "",
    // Switch / Plug
    val powerWatts: Double? = null,
    // Light
    val brightness: Int? = null,
    val colorTempKelvin: Int? = null,
    val rgbHex: String? = null,
    // AC
    val targetTempC: Int? = null,
    val ambientTempC: Double? = null,
    val acMode: AcMode? = null,
    // Sensor
    val temperatureC: Double? = null,
    val humidityPercent: Int? = null,
    val batteryPercent: Int? = null,
    /** Free-form area name from the backend (e.g. a Home Assistant area). */
    val areaName: String? = null,
    // Camera (URLs may carry `user:pass@` userinfo; HTTP players turn it into Basic auth)
    val streamUrl: String? = null,
    val snapshotUrl: String? = null,
    val streamKind: CameraStreamKind? = null,
    val hasAudio: Boolean? = null,
    /** Camera: infrared night LED state, when the camera reports it. */
    val irLedOn: Boolean? = null,
    /** Camera: picture flipped (mirror/upside-down), when the camera reports it. */
    val imageFlipped: Boolean? = null,
    val firmwareVersion: String? = null,
    val model: String? = null,
) {
    fun displayName(arabic: Boolean) = if (arabic) nameAr else name
    /** Sensors and cameras have no on/off: they are watched, not switched. */
    val isControllable: Boolean get() = type != DeviceType.SENSOR && type != DeviceType.CAMERA
}

/** Partial update. Null fields are left untouched. */
@Serializable
data class DeviceCommand(
    val deviceId: String,
    val isOn: Boolean? = null,
    val brightness: Int? = null,
    val colorTempKelvin: Int? = null,
    val rgbHex: String? = null,
    val targetTempC: Int? = null,
    val acMode: AcMode? = null,
    /** Camera-only action (IR LED, flip, reboot). Allowed on otherwise read-only cameras. */
    val cameraAction: CameraAction? = null,
)

fun SmartDevice.apply(command: DeviceCommand): SmartDevice = copy(
    isOn = command.isOn ?: isOn,
    brightness = command.brightness?.coerceIn(0, 100) ?: brightness,
    colorTempKelvin = command.colorTempKelvin?.coerceIn(2700, 6500) ?: colorTempKelvin,
    rgbHex = command.rgbHex ?: rgbHex,
    targetTempC = command.targetTempC?.coerceIn(AC_MIN_TEMP, AC_MAX_TEMP) ?: targetTempC,
    acMode = command.acMode ?: acMode,
    irLedOn = when (command.cameraAction) { CameraAction.IR_ON -> true; CameraAction.IR_OFF -> false; else -> irLedOn },
    imageFlipped = when (command.cameraAction) { CameraAction.FLIP_ON -> true; CameraAction.FLIP_OFF -> false; else -> imageFlipped },
)

const val AC_MIN_TEMP = 16
const val AC_MAX_TEMP = 30

@Serializable
data class SmartScene(
    val id: String,
    val name: String,
    val nameAr: String,
    val icon: String,
    val commands: List<DeviceCommand>,
) {
    fun displayName(arabic: Boolean) = if (arabic) nameAr else name
}

/** Numeric attribute a trigger / condition can watch (mirrors Home Assistant `numeric_state`). */
@Serializable
enum class Metric { TEMPERATURE, HUMIDITY, POWER, BRIGHTNESS, TARGET_TEMP }

fun SmartDevice.metric(m: Metric): Double? = when (m) {
    Metric.TEMPERATURE -> temperatureC ?: ambientTempC
    Metric.HUMIDITY -> humidityPercent?.toDouble()
    Metric.POWER -> powerWatts
    Metric.BRIGHTNESS -> brightness?.toDouble()
    Metric.TARGET_TEMP -> targetTempC?.toDouble()
}

/** Home Assistant–style automation: triggers → conditions → actions. */
@Serializable
sealed interface AutomationTrigger {
    /** Fires once a day at `at` (HH:mm, device local time). */
    @Serializable @SerialName("time") data class Time(val at: String) : AutomationTrigger
    /** Fires when a device switches to `on` (true) or `off` (false). */
    @Serializable @SerialName("state") data class State(val deviceId: String, val on: Boolean) : AutomationTrigger
    /** Fires when the metric crosses into the above/below window. */
    @Serializable @SerialName("numeric_state") data class NumericState(
        val deviceId: String, val metric: Metric, val above: Double? = null, val below: Double? = null,
    ) : AutomationTrigger
}

@Serializable
sealed interface AutomationCondition {
    @Serializable @SerialName("state") data class State(val deviceId: String, val on: Boolean) : AutomationCondition
    @Serializable @SerialName("numeric_state") data class NumericState(
        val deviceId: String, val metric: Metric, val above: Double? = null, val below: Double? = null,
    ) : AutomationCondition
    /** Inclusive HH:mm window; wraps midnight when after > before. */
    @Serializable @SerialName("time") data class TimeWindow(val after: String, val before: String) : AutomationCondition
}

@Serializable
sealed interface AutomationAction {
    @Serializable @SerialName("device") data class Device(val command: DeviceCommand) : AutomationAction
    @Serializable @SerialName("scene") data class Scene(val sceneId: String) : AutomationAction
    @Serializable @SerialName("delay") data class Delay(val seconds: Int) : AutomationAction
    @Serializable @SerialName("notify") data class Notify(val message: String) : AutomationAction
}

@Serializable
data class AutomationRule(
    val id: String,
    val name: String,
    val triggers: List<AutomationTrigger>,
    val conditions: List<AutomationCondition> = emptyList(),
    val actions: List<AutomationAction>,
    val enabled: Boolean = true,
    val lastTriggeredMillis: Long? = null,
    /** Set when the backend rule uses features this editor can't represent (still toggle/runnable). */
    val readOnlyReason: String? = null,
)

@Serializable
enum class BackendType(val label: String, val defaultPort: Int) {
    /** The app itself is the hub: talks to MQTT / Shelly / Tasmota / ESPHome directly. */
    LOCAL_HUB("Local Hub", 0),
    HOME_ASSISTANT("Home Assistant", 8123),
    HOMECORE_HUB("HomeCore Hub", 8080),
    /** A HomeCore server (`:server`, docs/SERVER.md) over its Home Assistant-compatible WebSocket API. */
    HOMECORE_SERVER("HomeCore Server", 8123),
}

@Serializable
data class HubConfig(
    val backend: BackendType = BackendType.HOMECORE_HUB,
    val host: String = "192.168.1.10",
    val httpPort: Int = 8080,
    val mqttPort: Int = 1883,
    val topicPrefix: String = "homecore/v1",
    val useTls: Boolean = false,
    val apiToken: String = "",
) {
    val baseUrl: String get() = "${if (useTls) "https" else "http"}://$host:$httpPort"
    val wsUrl: String get() = "${if (useTls) "wss" else "ws"}://$host:$httpPort/ws"
    val haWebSocketUrl: String get() = "${if (useTls) "wss" else "ws"}://$host:$httpPort/api/websocket"
}

@Serializable
data class DiscoveredDevice(
    val id: String,
    val name: String,
    val type: DeviceType,
    val protocol: Protocol,
    val address: String,
    val signalDbm: Int,
)

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data class Connected(val source: RepositorySource) : ConnectionState
    data class Error(val message: String) : ConnectionState

    /** The server rejected the token (revoked, expired or unknown). Retrying cannot help: the app must pair again. */
    data object AuthFailed : ConnectionState
}

/** A failed command. [code] is the server's machine-readable error code when it sent one (e.g. `config_not_found`). */
class CommandFailedException(message: String, val code: String? = null) : Exception(message)
