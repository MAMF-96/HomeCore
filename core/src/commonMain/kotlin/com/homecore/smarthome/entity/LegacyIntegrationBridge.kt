package com.homecore.smarthome.entity

import com.homecore.smarthome.integration.Integration
import com.homecore.smarthome.integration.hexRgb
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.CameraAction
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.SmartDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.roundToInt

/** Where a bridged entity's commands go. */
data class LegacyRoute(val integrationId: String, val deviceId: String)

/**
 * Runs the existing [Integration]s (MQTT, Shelly, Tasmota, ESPHome, cameras, V720, PV) on the entity layer:
 * mirrors each integration's `devices` into the [StateMachine] and [Registries] (via [LegacyEntityMapper]),
 * removes the entities of devices / integrations that go away, and registers the standard services
 * (`light.*`, `switch.*`, `climate.*`, `camera.*`) which it turns back into [DeviceCommand]s for `Integration.send`.
 *
 * [integrations] is the live map of running integrations (config id → instance), e.g. the Local Hub's.
 */
class LegacyIntegrationBridge(
    private val scope: CoroutineScope,
    private val integrations: StateFlow<Map<String, Integration>>,
    private val states: StateMachine,
    private val registries: Registries,
    private val services: ServiceRegistry,
) {
    private val _routes = MutableStateFlow<Map<String, LegacyRoute>>(emptyMap())
    /** entity id → integration / device. */
    val routes: StateFlow<Map<String, LegacyRoute>> = _routes.asStateFlow()

    /** The bridged entities projected back to legacy devices (see [EntityToSmartDevice]). */
    val devices: StateFlow<List<SmartDevice>> =
        combine(states.states, registries.entities, registries.devices) { s, e, d -> EntityToSmartDevice.project(s, e, d) }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private var job: Job? = null

    /** Registers the services and starts mirroring (idempotent). [launchScope] owns the mirroring job, so a caller can stop it with its own scope. */
    fun start(launchScope: CoroutineScope = scope) {
        if (job != null) return
        registerServices()
        job = launchScope.launch {
            val running = LinkedHashMap<String, Pair<Integration, Job>>()
            integrations.collect { map ->
                for (id in running.keys.toList()) {
                    val pair = running.getValue(id)
                    if (map[id] !== pair.first) {
                        pair.second.cancelAndJoin()
                        running.remove(id)
                        dropIntegration(id)
                    }
                }
                for ((id, integration) in map) {
                    // Entity-native integrations publish their own entities; mirroring their legacy view would duplicate them.
                    if (id in running || integration is com.homecore.smarthome.integration.entity.EntityIntegration) continue
                    running[id] = integration to launch { integration.devices.collect { sync(id, it) } }
                }
            }
        }
    }

    suspend fun stop() {
        job?.cancelAndJoin()
        job = null
        _routes.value.values.map { it.integrationId }.toSet().forEach(::dropIntegration)
    }

    /** Main entity (switch / light / climate / camera / sensor) of a legacy device id. */
    fun mainEntityOf(deviceId: String): String? =
        registries.entityByUniqueId(deviceId.substringBefore(':'), uniqueIdOf(deviceId, LegacyKeys.MAIN))?.entityId
            ?.takeIf { it in _routes.value || it in states.states.value }

    // ------------------------------------------------------------------ mirroring

    internal fun sync(integrationId: String, list: List<SmartDevice>) {
        val seen = HashSet<String>()
        val updates = ArrayList<StateUpdate>()
        for (d in list) {
            val areaId = LegacyEntityMapper.areaIdOf(d.room)?.also { registries.ensureArea(it, d.room.labelEn) }
            val existing = registries.device(d.id)
            registries.upsertDevice(
                (existing ?: DeviceEntry(id = d.id, name = d.name, areaId = areaId)).copy(
                    integrationId = integrationId,
                    name = d.name,
                    nameAr = d.nameAr,
                    model = d.model,
                    swVersion = d.firmwareVersion,
                    suggestedArea = d.areaName,
                    protocol = d.protocol.name,
                    address = d.ipAddress.ifBlank { null },
                    legacyType = d.type.name,
                )
            )
            for (desc in LegacyEntityMapper.describe(d)) {
                val objectId = slugify(d.name).ifEmpty { slugify(d.id) } + (desc.nameSuffix?.let { "_" + slugify(it) } ?: "")
                val entry = registries.getOrCreateEntity(desc.domain, integrationId, uniqueIdOf(d.id, desc.key), objectId) {
                    it.copy(
                        deviceId = d.id,
                        translationKey = desc.key,
                        originalName = desc.nameSuffix?.let { s -> "${d.name} $s" } ?: d.name,
                        deviceClass = desc.deviceClass,
                        unitOfMeasurement = desc.unit,
                    )
                }
                seen += entry.entityId
                _routes.update { r -> if (r[entry.entityId] == LegacyRoute(integrationId, d.id)) r else r + (entry.entityId to LegacyRoute(integrationId, d.id)) }
                updates += StateUpdate(entry.entityId, desc.state, desc.attributes)
            }
        }
        val gone = _routes.value.filter { it.value.integrationId == integrationId && it.key !in seen }.keys
        if (gone.isNotEmpty()) _routes.update { it - gone }
        // One atomic swap: observers never see a half-synced device.
        states.setAll(updates, gone)
    }

    private fun dropIntegration(integrationId: String) {
        val gone = _routes.value.filter { it.value.integrationId == integrationId }.keys
        _routes.update { it - gone }
        gone.forEach { states.remove(it) }
    }

    // ------------------------------------------------------------------ services

    private fun registerServices() {
        fun reg(domain: String, service: String, build: (ServiceCall, SmartDevice) -> DeviceCommand) =
            services.register(domain, service) { call -> dispatch(call, build) }

        for (domain in listOf("light", "switch")) {
            reg(domain, "turn_on") { c, d -> if (domain == "light") lightOn(c.data, d.id) else DeviceCommand(d.id, isOn = true) }
            reg(domain, "turn_off") { _, d -> DeviceCommand(d.id, isOn = false) }
            reg(domain, "toggle") { c, d -> if (d.isOn) DeviceCommand(d.id, isOn = false) else if (domain == "light") lightOn(c.data, d.id) else DeviceCommand(d.id, isOn = true) }
        }
        reg("climate", "turn_on") { _, d -> DeviceCommand(d.id, isOn = true) }
        reg("climate", "turn_off") { _, d -> DeviceCommand(d.id, isOn = false) }
        reg("climate", "set_hvac_mode") { c, d ->
            val mode = c.data.str("hvac_mode") ?: throw IllegalArgumentException("hvac_mode is required")
            hvacCommand(d.id, mode, null)
        }
        reg("climate", "set_temperature") { c, d ->
            val t = c.data.num("temperature")?.roundToInt() ?: throw IllegalArgumentException("temperature is required")
            c.data.str("hvac_mode")?.let { hvacCommand(d.id, it, t) } ?: DeviceCommand(d.id, targetTempC = t)
        }
        reg("camera", "set_ir_led") { c, d -> DeviceCommand(d.id, cameraAction = if (c.data.flag("on")) CameraAction.IR_ON else CameraAction.IR_OFF) }
        reg("camera", "set_image_flip") { c, d -> DeviceCommand(d.id, cameraAction = if (c.data.flag("on")) CameraAction.FLIP_ON else CameraAction.FLIP_OFF) }
        reg("camera", "reboot") { _, d -> DeviceCommand(d.id, cameraAction = CameraAction.REBOOT) }
    }

    private suspend fun dispatch(call: ServiceCall, build: (ServiceCall, SmartDevice) -> DeviceCommand) {
        val routes = _routes.value
        val targets = call.entityIds.mapNotNull { id -> routes[id]?.let { id to it } }
        if (targets.isEmpty()) throw CommandFailedException("${call.domain}.${call.service}: no matching entities")
        var firstError: Throwable? = null
        for ((entityId, route) in targets) {
            val error = runCatching {
                val integration = integrations.value[route.integrationId] ?: throw CommandFailedException("Integration for $entityId is stopped")
                val device = integration.devices.value.firstOrNull { it.id == route.deviceId } ?: throw CommandFailedException("Unknown device ${route.deviceId}")
                if (!device.isOnline) throw CommandFailedException("${device.name} is offline")
                integration.send(device, build(call, device)).getOrElse { throw CommandFailedException("${device.name}: ${it.message}") }
            }.exceptionOrNull()
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (error != null && firstError == null) firstError = error
        }
        firstError?.let { throw it }
    }

    private fun lightOn(data: JsonObject, deviceId: String): DeviceCommand {
        val pct = data.num("brightness_pct")?.roundToInt()?.coerceIn(0, 100)
            ?: data.num("brightness")?.roundToInt()?.let(LegacyEntityMapper::brightnessPct)
        val rgb = (data["rgb_color"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }?.takeIf { it.size == 3 }
        return DeviceCommand(
            deviceId, isOn = true, brightness = pct,
            colorTempKelvin = data.num("color_temp_kelvin")?.roundToInt(),
            rgbHex = rgb?.let { LegacyEntityMapper.rgbHex(it[0], it[1], it[2]) },
        )
    }

    private fun hvacCommand(deviceId: String, hvac: String, temp: Int?): DeviceCommand =
        if (hvac == States.OFF) DeviceCommand(deviceId, isOn = false, targetTempC = temp)
        else DeviceCommand(deviceId, isOn = true, acMode = LegacyEntityMapper.acModeOf(hvac) ?: throw IllegalArgumentException("Unsupported hvac_mode '$hvac'"), targetTempC = temp)

    companion object {
        fun uniqueIdOf(deviceId: String, key: String) = "$deviceId#$key"

        /**
         * The service call equivalent to a legacy [command] on [device]: `light.turn_on {brightness…}`,
         * `switch.turn_off`, `climate.set_temperature {temperature, hvac_mode}`, `camera.set_ir_led {on}`…
         * Returns `domain` to `service` to `data`, or null when the command asks for nothing.
         */
        fun serviceCallFor(device: SmartDevice, command: DeviceCommand): Triple<String, String, JsonObject>? {
            command.cameraAction?.let { a ->
                return when (a) {
                    CameraAction.IR_ON -> Triple("camera", "set_ir_led", buildJsonObject { put("on", true) })
                    CameraAction.IR_OFF -> Triple("camera", "set_ir_led", buildJsonObject { put("on", false) })
                    CameraAction.FLIP_ON -> Triple("camera", "set_image_flip", buildJsonObject { put("on", true) })
                    CameraAction.FLIP_OFF -> Triple("camera", "set_image_flip", buildJsonObject { put("on", false) })
                    CameraAction.REBOOT -> Triple("camera", "reboot", JsonObject(emptyMap()))
                }
            }
            return when (device.type) {
                DeviceType.LIGHT -> when {
                    command.isOn == false -> Triple("light", "turn_off", JsonObject(emptyMap()))
                    command.isOn == null && command.brightness == null && command.colorTempKelvin == null && command.rgbHex == null -> null
                    else -> Triple("light", "turn_on", buildJsonObject {
                        command.brightness?.let { put("brightness_pct", it.coerceIn(0, 100)) }
                        command.colorTempKelvin?.let { put("color_temp_kelvin", it) }
                        command.rgbHex?.let { hex -> val (r, g, b) = hexRgb(hex); putJsonArray("rgb_color") { add(r); add(g); add(b) } }
                    })
                }
                DeviceType.SWITCH -> command.isOn?.let { Triple("switch", if (it) "turn_on" else "turn_off", JsonObject(emptyMap())) }
                DeviceType.AC -> when {
                    command.isOn == false -> Triple("climate", "turn_off", JsonObject(emptyMap()))
                    command.targetTempC != null -> Triple("climate", "set_temperature", buildJsonObject {
                        put("temperature", command.targetTempC)
                        // Turning on with a temperature: keep the current (or auto) mode so the AC really turns on.
                        (command.acMode ?: if (command.isOn == true) device.acMode ?: AcMode.AUTO else null)
                            ?.let { put("hvac_mode", LegacyEntityMapper.hvacMode(it)) }
                    })
                    command.acMode != null -> Triple("climate", "set_hvac_mode", buildJsonObject { put("hvac_mode", LegacyEntityMapper.hvacMode(command.acMode)) })
                    command.isOn == true -> Triple("climate", "turn_on", JsonObject(emptyMap()))
                    else -> null
                }
                DeviceType.SENSOR, DeviceType.CAMERA -> null
            }
        }

        private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() }
        private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull ?: false
    }
}


