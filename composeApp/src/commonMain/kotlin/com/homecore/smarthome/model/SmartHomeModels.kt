package com.homecore.smarthome.model

import kotlinx.serialization.Serializable

@Serializable
enum class RoomId(val labelEn: String, val labelAr: String) {
    ALL("All", "الكل"),
    LIVING_ROOM("Living Room", "الصالة"),
    BEDROOM("Bedroom", "غرفة النوم"),
    KITCHEN("Kitchen", "المطبخ"),
}

@Serializable
enum class DeviceType { SWITCH, LIGHT, AC, SENSOR }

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
) {
    fun displayName(arabic: Boolean) = if (arabic) nameAr else name
    val isControllable: Boolean get() = type != DeviceType.SENSOR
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
)

fun SmartDevice.apply(command: DeviceCommand): SmartDevice = copy(
    isOn = command.isOn ?: isOn,
    brightness = command.brightness?.coerceIn(0, 100) ?: brightness,
    colorTempKelvin = command.colorTempKelvin?.coerceIn(2700, 6500) ?: colorTempKelvin,
    rgbHex = command.rgbHex ?: rgbHex,
    targetTempC = command.targetTempC?.coerceIn(AC_MIN_TEMP, AC_MAX_TEMP) ?: targetTempC,
    acMode = command.acMode ?: acMode,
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

@Serializable
enum class TriggerType { TIME, SENSOR_ABOVE, SENSOR_BELOW, DEVICE_ON }

@Serializable
data class AutomationRule(
    val id: String,
    val name: String,
    val triggerType: TriggerType,
    val triggerDeviceId: String? = null,
    val triggerValue: String,
    val action: DeviceCommand,
    val enabled: Boolean = true,
)

@Serializable
data class HubConfig(
    val host: String = "192.168.1.10",
    val httpPort: Int = 8080,
    val mqttPort: Int = 1883,
    val topicPrefix: String = "homecore/v1",
    val useTls: Boolean = false,
    val apiToken: String = "",
) {
    val baseUrl: String get() = "${if (useTls) "https" else "http"}://$host:$httpPort"
    val wsUrl: String get() = "${if (useTls) "wss" else "ws"}://$host:$httpPort/ws"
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
}

class CommandFailedException(message: String) : Exception(message)
