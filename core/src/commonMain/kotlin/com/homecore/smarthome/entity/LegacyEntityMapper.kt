package com.homecore.smarthome.entity

import com.homecore.smarthome.integration.hexRgb
import com.homecore.smarthome.model.AC_MAX_TEMP
import com.homecore.smarthome.model.AC_MIN_TEMP
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.roundToInt

/** One entity a legacy [SmartDevice] maps to, before the registry gives it an entity id. */
data class EntityDescription(
    /** Role on the device; also the unique-id suffix (`<deviceId>#<key>`). */
    val key: String,
    val domain: String,
    val state: String,
    val attributes: JsonObject,
    /** Appended to the device name for the entity name / suggested object id (`Temperature`). */
    val nameSuffix: String? = null,
    val deviceClass: String? = null,
    val unit: String? = null,
)

/** Entity keys (roles) used by the legacy mapping. */
object LegacyKeys {
    const val MAIN = "main"
    const val TEMPERATURE = "temperature"
    const val HUMIDITY = "humidity"
    const val BATTERY = "battery"
    const val POWER = "power"
    /** `DeviceEntry.legacyType` of entity-native devices the app's `SmartDevice` cards cannot show (media players, weather, calendars). */
    const val NO_LEGACY = "NONE"
}

/** HomeCore-specific attribute names (not in Home Assistant). */
object HcAttrs {
    const val FRIENDLY_NAME = "friendly_name"
    const val LAST_HVAC_MODE = "last_hvac_mode"
    const val STREAM_URL = "stream_url"
    const val SNAPSHOT_URL = "snapshot_url"
    const val STREAM_KIND = "stream_kind"
    const val HAS_AUDIO = "has_audio"
    const val IR_LED_ON = "ir_led_on"
    const val IMAGE_FLIPPED = "image_flipped"
}

/**
 * Pure mapping from the legacy flat [SmartDevice] to entities (docs/ARCHITECTURE-SERVER.md §2):
 * SWITCH → `switch`, LIGHT → `light` (brightness 0-255, color_temp_kelvin, rgb_color), AC → `climate`,
 * CAMERA → `camera`, and every reading (temperature / humidity / battery / power) → `sensor.*_<reading>`.
 * A SENSOR device without readings gets one `sensor` with state `unknown` so the device is not lost.
 */
object LegacyEntityMapper {

    fun describe(d: SmartDevice): List<EntityDescription> = buildList {
        val online = d.isOnline
        fun onOff(on: Boolean) = if (!online) States.UNAVAILABLE else if (on) States.ON else States.OFF
        when (d.type) {
            DeviceType.SWITCH -> add(EntityDescription(LegacyKeys.MAIN, "switch", onOff(d.isOn), attrs(d.name) {}))
            DeviceType.LIGHT -> add(EntityDescription(LegacyKeys.MAIN, "light", onOff(d.isOn), attrs(d.name) { lightAttrs(d) }))
            DeviceType.AC -> add(EntityDescription(LegacyKeys.MAIN, "climate", climateState(d), attrs(d.name) { climateAttrs(d) }))
            DeviceType.CAMERA -> add(EntityDescription(
                LegacyKeys.MAIN, "camera",
                if (!online) States.UNAVAILABLE else if (d.isOn) States.STREAMING else States.IDLE,
                attrs(d.name) { cameraAttrs(d) },
            ))
            DeviceType.SENSOR -> Unit
        }
        if (d.type != DeviceType.AC) d.temperatureC?.let { add(reading(d, LegacyKeys.TEMPERATURE, "Temperature", "temperature", "°C", num(it))) }
        d.humidityPercent?.let { add(reading(d, LegacyKeys.HUMIDITY, "Humidity", "humidity", "%", it.toString())) }
        d.batteryPercent?.let { add(reading(d, LegacyKeys.BATTERY, "Battery", "battery", "%", it.toString())) }
        d.powerWatts?.let { add(reading(d, LegacyKeys.POWER, "Power", "power", "W", num(it))) }
        if (isEmpty()) add(EntityDescription(LegacyKeys.MAIN, "sensor", if (online) States.UNKNOWN else States.UNAVAILABLE, attrs(d.name) {}))
    }

    /** `living_room` for [RoomId.LIVING_ROOM]; null for [RoomId.ALL]. */
    fun areaIdOf(room: RoomId): String? = if (room == RoomId.ALL) null else room.name.lowercase()

    fun roomOf(areaId: String?): RoomId =
        RoomId.entries.firstOrNull { it != RoomId.ALL && it.name.lowercase() == areaId } ?: RoomId.OTHER

    fun hvacMode(mode: AcMode): String = when (mode) {
        AcMode.COOL -> "cool"
        AcMode.HEAT -> "heat"
        AcMode.FAN -> "fan_only"
        AcMode.AUTO -> "auto"
    }

    fun acModeOf(hvac: String): AcMode? = when (hvac) {
        "cool" -> AcMode.COOL
        "heat" -> AcMode.HEAT
        "fan_only" -> AcMode.FAN
        "auto", "heat_cool" -> AcMode.AUTO
        else -> null
    }

    /** 0-100 % → 0-255 (exactly reversible with [brightnessPct]). */
    fun brightness255(pct: Int): Int = (pct.coerceIn(0, 100) * 255 / 100.0).roundToInt()
    fun brightnessPct(b255: Int): Int = (b255.coerceIn(0, 255) * 100 / 255.0).roundToInt()

    fun rgbHex(r: Int, g: Int, b: Int): String =
        "#" + listOf(r, g, b).joinToString("") { it.coerceIn(0, 255).toString(16).padStart(2, '0').uppercase() }

    private fun climateState(d: SmartDevice): String = when {
        !d.isOnline -> States.UNAVAILABLE
        !d.isOn -> States.OFF
        else -> hvacMode(d.acMode ?: AcMode.AUTO)
    }

    private fun reading(d: SmartDevice, key: String, suffix: String, deviceClass: String, unit: String, value: String) = EntityDescription(
        key = key, domain = "sensor",
        state = if (d.isOnline) value else States.UNAVAILABLE,
        attributes = attrs("${d.name} $suffix") {
            put("device_class", deviceClass)
            put("unit_of_measurement", unit)
            put("state_class", "measurement")
        },
        nameSuffix = suffix, deviceClass = deviceClass, unit = unit,
    )

    private fun JsonObjectBuilder.lightAttrs(d: SmartDevice) {
        val modes = buildList {
            if (d.rgbHex != null) add("rgb")
            if (d.colorTempKelvin != null) add("color_temp")
            if (isEmpty() && d.brightness != null) add("brightness")
            if (isEmpty()) add("onoff")
        }
        putJsonArray("supported_color_modes") { modes.forEach { add(it) } }
        d.brightness?.let { put("brightness", brightness255(it)) }
        d.colorTempKelvin?.let {
            put("color_temp_kelvin", it)
            put("min_color_temp_kelvin", 2700)
            put("max_color_temp_kelvin", 6500)
        }
        d.rgbHex?.let { hex ->
            val (r, g, b) = hexRgb(hex)
            putJsonArray("rgb_color") { add(r); add(g); add(b) }
        }
    }

    private fun JsonObjectBuilder.climateAttrs(d: SmartDevice) {
        putJsonArray("hvac_modes") { listOf("off", "cool", "heat", "fan_only", "auto").forEach { add(it) } }
        put("min_temp", AC_MIN_TEMP)
        put("max_temp", AC_MAX_TEMP)
        put("target_temp_step", 1)
        put("temperature_unit", "°C")
        d.targetTempC?.let { put("temperature", it) }
        d.ambientTempC?.let { put("current_temperature", it) }
        d.acMode?.let { put(HcAttrs.LAST_HVAC_MODE, hvacMode(it)) }
    }

    private fun JsonObjectBuilder.cameraAttrs(d: SmartDevice) {
        d.streamUrl?.let { put(HcAttrs.STREAM_URL, it) }
        d.snapshotUrl?.let { put(HcAttrs.SNAPSHOT_URL, it) }
        d.streamKind?.let { put(HcAttrs.STREAM_KIND, it.name) }
        d.hasAudio?.let { put(HcAttrs.HAS_AUDIO, it) }
        d.irLedOn?.let { put(HcAttrs.IR_LED_ON, it) }
        d.imageFlipped?.let { put(HcAttrs.IMAGE_FLIPPED, it) }
    }

    private inline fun attrs(friendlyName: String, extra: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put(HcAttrs.FRIENDLY_NAME, friendlyName)
        extra()
    }

    /** `21.5` → "21.5", `21.0` → "21.0" on every platform (JS would print "21"). */
    private fun num(v: Double): String {
        val s = v.toString()
        return if (v.isFinite() && v == v.toLong().toDouble() && '.' !in s && 'E' !in s && 'e' !in s) "$s.0" else s
    }
}
