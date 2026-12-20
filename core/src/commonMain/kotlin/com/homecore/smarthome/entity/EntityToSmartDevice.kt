package com.homecore.smarthome.entity

import com.homecore.smarthome.model.CameraStreamKind
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.Protocol
import com.homecore.smarthome.model.SmartDevice
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.math.roundToInt

/**
 * Projects entities back to the legacy [SmartDevice] list so the current UI keeps working on top of the
 * entity layer (inverse of [LegacyEntityMapper]). Devices appear in device-registry insertion order; entities without a registry entry or device are skipped.
 */
object EntityToSmartDevice {

    fun project(
        states: Map<String, EntityState>,
        entities: Map<String, EntityEntry>,
        devices: Map<String, DeviceEntry>,
    ): List<SmartDevice> {
        val byDevice = HashMap<String, MutableList<Pair<EntityEntry, EntityState>>>()
        for ((id, st) in states) {
            val entry = entities[id] ?: continue
            val deviceId = entry.deviceId ?: continue
            if (deviceId !in devices) continue
            byDevice.getOrPut(deviceId) { mutableListOf() } += entry to st
        }
        // Registry insertion order, so a reconnect (states removed and re-added) does not reshuffle the list.
        return devices.keys.mapNotNull { deviceId -> byDevice[deviceId]?.let { projectDevice(devices.getValue(deviceId), it) } }
    }

    fun projectDevice(device: DeviceEntry, entities: List<Pair<EntityEntry, EntityState>>): SmartDevice? {
        if (entities.isEmpty() || device.legacyType == LegacyKeys.NO_LEGACY) return null
        fun role(key: String) = entities.firstOrNull { it.first.translationKey == key }?.second
        val main = role(LegacyKeys.MAIN)
        val type = device.legacyType?.let { t -> DeviceType.entries.firstOrNull { it.name == t } }
            ?: when (main?.domain) {
                "switch" -> DeviceType.SWITCH
                "light" -> DeviceType.LIGHT
                "climate" -> DeviceType.AC
                "camera" -> DeviceType.CAMERA
                else -> DeviceType.SENSOR
            }
        val a = main?.attributes ?: JsonObject(emptyMap())
        val online = entities.any { it.second.state != States.UNAVAILABLE }
        val isOn = when (main?.domain) {
            "switch", "light" -> main.state == States.ON
            "climate" -> main.state != States.OFF && main.state != States.UNAVAILABLE
            "camera" -> main.state == States.STREAMING
            else -> false
        }
        fun reading(key: String): Double? = role(key)?.state?.toDoubleOrNull()
        val rgb = (a["rgb_color"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }?.takeIf { it.size == 3 }
        return SmartDevice(
            id = device.id,
            name = device.nameByUser ?: device.name,
            nameAr = device.nameByUser ?: device.nameAr ?: device.name,
            room = LegacyEntityMapper.roomOf(device.areaId),
            type = type,
            isOnline = online,
            isOn = isOn,
            protocol = device.protocol?.let { p -> Protocol.entries.firstOrNull { it.name == p } } ?: Protocol.MQTT,
            ipAddress = device.address ?: "",
            powerWatts = reading(LegacyKeys.POWER),
            brightness = a.int("brightness")?.let(LegacyEntityMapper::brightnessPct),
            colorTempKelvin = a.int("color_temp_kelvin"),
            rgbHex = rgb?.let { LegacyEntityMapper.rgbHex(it[0], it[1], it[2]) },
            targetTempC = if (type == DeviceType.AC) a.double("temperature")?.roundToInt() else null,
            ambientTempC = if (type == DeviceType.AC) a.double("current_temperature") else null,
            acMode = a.string(HcAttrs.LAST_HVAC_MODE)?.let(LegacyEntityMapper::acModeOf),
            temperatureC = reading(LegacyKeys.TEMPERATURE),
            humidityPercent = reading(LegacyKeys.HUMIDITY)?.roundToInt(),
            batteryPercent = reading(LegacyKeys.BATTERY)?.roundToInt(),
            areaName = device.suggestedArea,
            streamUrl = a.string(HcAttrs.STREAM_URL),
            snapshotUrl = a.string(HcAttrs.SNAPSHOT_URL),
            streamKind = a.string(HcAttrs.STREAM_KIND)?.let { k -> CameraStreamKind.entries.firstOrNull { it.name == k } },
            hasAudio = a.bool(HcAttrs.HAS_AUDIO),
            irLedOn = a.bool(HcAttrs.IR_LED_ON),
            imageFlipped = a.bool(HcAttrs.IMAGE_FLIPPED),
            firmwareVersion = device.swVersion,
            model = device.model,
        )
    }

    private fun JsonObject.prim(k: String) = this[k] as? JsonPrimitive
    private fun JsonObject.int(k: String) = prim(k)?.let { it.intOrNull ?: it.doubleOrNull?.roundToInt() }
    private fun JsonObject.double(k: String) = prim(k)?.doubleOrNull
    private fun JsonObject.bool(k: String) = prim(k)?.booleanOrNull
    private fun JsonObject.string(k: String) = prim(k)?.takeIf { it.isString }?.content
}
