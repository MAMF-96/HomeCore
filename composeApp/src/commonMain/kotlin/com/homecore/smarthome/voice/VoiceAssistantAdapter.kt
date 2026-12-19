package com.homecore.smarthome.voice

import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Result of translating an external assistant request into internal commands. */
data class FulfillmentRequest(
    val ecosystem: String,
    val commands: List<DeviceCommand>,
    val sceneId: String? = null,
    /** Builds the ecosystem-specific response once the commands were applied. */
    val respond: (updated: List<SmartDevice>, errors: Map<String, String>) -> JsonObject,
)

/**
 * Unified fulfillment adapter. Pure functions (no I/O) so the same code can run inside the app
 * (for Developer Mode simulation) or inside a cloud Lambda / Cloud Function written in Kotlin/JVM.
 *
 *  Alexa Smart Home Skill API v3: Discovery, PowerController, BrightnessController,
 *        ColorTemperatureController, ThermostatController, TemperatureSensor, SceneController.
 *  Google Smart Home: action.devices.SYNC / QUERY / EXECUTE.
 */
class VoiceAssistantAdapter(
    private val json: Json = Json { prettyPrint = true; encodeDefaults = false },
) {
    fun pretty(element: JsonElement): String = json.encodeToString(JsonElement.serializer(), element)

    // ================================== ALEXA ==========================================

    fun alexaDiscoveryResponse(devices: List<SmartDevice>, scenes: List<SmartScene>, messageId: String): JsonObject = buildJsonObject {
        putJsonObject("event") {
            putJsonObject("header") {
                put("namespace", "Alexa.Discovery"); put("name", "Discover.Response")
                put("payloadVersion", "3"); put("messageId", messageId)
            }
            putJsonObject("payload") {
                putJsonArray("endpoints") {
                    // Cameras need a cloud-reachable stream for Alexa.CameraStreamController: not exposed.
                    devices.filter { it.type != DeviceType.CAMERA }.forEach { d -> add(alexaEndpoint(d)) }
                    scenes.forEach { s ->
                        addJsonObject {
                            put("endpointId", "scene-${s.id}"); put("manufacturerName", "HomeCore")
                            put("friendlyName", s.name); put("description", "HomeCore scene")
                            putJsonArray("displayCategories") { add("SCENE_TRIGGER") }
                            putJsonArray("capabilities") {
                                add(alexaInterface())
                                addJsonObject {
                                    put("type", "AlexaInterface"); put("interface", "Alexa.SceneController"); put("version", "3")
                                    put("supportsDeactivation", false)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun alexaEndpoint(d: SmartDevice): JsonObject = buildJsonObject {
        put("endpointId", d.id); put("manufacturerName", "HomeCore"); put("friendlyName", d.name)
        put("description", "${d.type.name.lowercase()} · ${d.room.labelEn}")
        putJsonArray("displayCategories") {
            add(when (d.type) { DeviceType.LIGHT -> "LIGHT"; DeviceType.SWITCH -> "SMARTPLUG"; DeviceType.AC -> "THERMOSTAT"; DeviceType.SENSOR -> "TEMPERATURE_SENSOR"; DeviceType.CAMERA -> "CAMERA" })
        }
        putJsonArray("capabilities") {
            add(alexaInterface())
            add(alexaCapability("Alexa.EndpointHealth", "connectivity"))
            when (d.type) {
                DeviceType.SWITCH -> add(alexaCapability("Alexa.PowerController", "powerState"))
                DeviceType.LIGHT -> {
                    add(alexaCapability("Alexa.PowerController", "powerState"))
                    add(alexaCapability("Alexa.BrightnessController", "brightness"))
                    add(alexaCapability("Alexa.ColorTemperatureController", "colorTemperatureInKelvin"))
                }
                DeviceType.AC -> {
                    add(alexaCapability("Alexa.PowerController", "powerState"))
                    add(alexaCapability("Alexa.ThermostatController", "targetSetpoint", "thermostatMode") {
                        putJsonObject("configuration") {
                            put("ordered", false)
                            putJsonArray("supportedModes") { add("COOL"); add("HEAT"); add("AUTO"); add("OFF") }
                        }
                    })
                    add(alexaCapability("Alexa.TemperatureSensor", "temperature"))
                }
                DeviceType.SENSOR -> add(alexaCapability("Alexa.TemperatureSensor", "temperature"))
                DeviceType.CAMERA -> {}
            }
        }
    }

    private fun alexaInterface() = buildJsonObject { put("type", "AlexaInterface"); put("interface", "Alexa"); put("version", "3") }

    private fun alexaCapability(iface: String, vararg props: String, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("type", "AlexaInterface"); put("interface", iface); put("version", "3")
        putJsonObject("properties") {
            putJsonArray("supported") { props.forEach { p -> addJsonObject { put("name", p) } } }
            put("proactivelyReported", true); put("retrievable", true)
        }
        extra()
    }

    /** Parses an Alexa directive. Returns null for unsupported namespaces. */
    fun parseAlexaDirective(raw: String, devices: List<SmartDevice>): FulfillmentRequest? {
        val directive = json.parseToJsonElement(raw).jsonObject["directive"]?.jsonObject ?: return null
        val header = directive["header"]!!.jsonObject
        val namespace = header.str("namespace") ?: return null
        val name = header.str("name") ?: return null
        val token = directive["endpoint"]?.jsonObject?.get("scope")?.jsonObject?.str("token")
        val correlation = header.str("correlationToken")
        val endpointId = directive["endpoint"]?.jsonObject?.str("endpointId")
        val payload = directive["payload"]?.jsonObject ?: JsonObject(emptyMap())
        val device = devices.firstOrNull { it.id == endpointId }

        if (namespace == "Alexa.Discovery" && name == "Discover") {
            return FulfillmentRequest("alexa", emptyList()) { updated, _ -> alexaDiscoveryResponse(updated, emptyList(), header.str("messageId") ?: "msg") }
        }
        if (namespace == "Alexa.SceneController" && name == "Activate") {
            val sceneId = endpointId?.removePrefix("scene-") ?: return null
            return FulfillmentRequest("alexa", emptyList(), sceneId) { _, errors ->
                if (errors.isNotEmpty()) alexaError(correlation, endpointId, errors.values.first())
                else alexaEvent("Alexa.SceneController", "ActivationStarted", correlation, endpointId, token) {
                    putJsonObject("cause") { put("type", "VOICE_INTERACTION") }
                    put("timestamp", "1970-01-01T00:00:00Z")
                }
            }
        }
        val id = endpointId ?: return null
        val command: DeviceCommand = when ("$namespace.$name") {
            "Alexa.PowerController.TurnOn" -> DeviceCommand(id, isOn = true)
            "Alexa.PowerController.TurnOff" -> DeviceCommand(id, isOn = false)
            "Alexa.BrightnessController.SetBrightness" -> DeviceCommand(id, isOn = true, brightness = payload.int("brightness"))
            "Alexa.BrightnessController.AdjustBrightness" ->
                DeviceCommand(id, isOn = true, brightness = ((device?.brightness ?: 50) + (payload.int("brightnessDelta") ?: 0)).coerceIn(0, 100))
            "Alexa.ColorTemperatureController.SetColorTemperature" ->
                DeviceCommand(id, isOn = true, colorTempKelvin = payload.int("colorTemperatureInKelvin"))
            "Alexa.ThermostatController.SetTargetTemperature" -> {
                val sp = payload["targetSetpoint"]?.jsonObject
                val value = sp?.get("value")?.jsonPrimitive?.doubleOrNull ?: return null
                val celsius = if (sp.str("scale") == "FAHRENHEIT") (value - 32) * 5 / 9 else value
                DeviceCommand(id, isOn = true, targetTempC = kotlin.math.round(celsius).toInt())
            }
            "Alexa.ThermostatController.AdjustTargetTemperature" -> {
                val delta = payload["targetSetpointDelta"]?.jsonObject?.get("value")?.jsonPrimitive?.doubleOrNull ?: 0.0
                DeviceCommand(id, isOn = true, targetTempC = ((device?.targetTempC ?: 24) + delta.toInt()))
            }
            "Alexa.ThermostatController.SetThermostatMode" -> when (payload["thermostatMode"]?.jsonObject?.str("value")) {
                "OFF" -> DeviceCommand(id, isOn = false)
                "COOL" -> DeviceCommand(id, isOn = true, acMode = AcMode.COOL)
                "HEAT" -> DeviceCommand(id, isOn = true, acMode = AcMode.HEAT)
                "ECO", "AUTO" -> DeviceCommand(id, isOn = true, acMode = AcMode.AUTO)
                else -> DeviceCommand(id, isOn = true, acMode = AcMode.FAN)
            }
            "Alexa.ReportState" -> DeviceCommand(id)
            else -> return null
        }
        return FulfillmentRequest("alexa", if (name == "ReportState") emptyList() else listOf(command)) { updated, errors ->
            val d = updated.firstOrNull { it.id == id }
            when {
                errors.isNotEmpty() -> alexaError(correlation, id, errors.values.first())
                d == null -> alexaError(correlation, id, "NO_SUCH_ENDPOINT")
                else -> alexaStateResponse(d, correlation, token, if (name == "ReportState") "StateReport" else "Response")
            }
        }
    }

    fun alexaStateResponse(d: SmartDevice, correlationToken: String?, token: String?, name: String = "Response"): JsonObject = buildJsonObject {
        putJsonObject("event") {
            putJsonObject("header") {
                put("namespace", "Alexa"); put("name", name); put("payloadVersion", "3")
                put("messageId", "resp-${d.id}"); correlationToken?.let { put("correlationToken", it) }
            }
            putJsonObject("endpoint") {
                token?.let { putJsonObject("scope") { put("type", "BearerToken"); put("token", it) } }
                put("endpointId", d.id)
            }
            putJsonObject("payload") {}
        }
        putJsonObject("context") { put("properties", alexaProperties(d)) }
    }

    fun alexaProperties(d: SmartDevice): JsonArray = JsonArray(buildList {
        fun prop(ns: String, n: String, v: JsonElement) = add(buildJsonObject {
            put("namespace", ns); put("name", n); put("value", v)
            put("timeOfSample", "1970-01-01T00:00:00Z"); put("uncertaintyInMilliseconds", 500)
        })
        prop("Alexa.EndpointHealth", "connectivity", buildJsonObject { put("value", if (d.isOnline) "OK" else "UNREACHABLE") })
        if (d.isControllable) prop("Alexa.PowerController", "powerState", JsonPrimitive(if (d.isOn) "ON" else "OFF"))
        d.brightness?.let { prop("Alexa.BrightnessController", "brightness", JsonPrimitive(it)) }
        d.colorTempKelvin?.let { prop("Alexa.ColorTemperatureController", "colorTemperatureInKelvin", JsonPrimitive(it)) }
        d.targetTempC?.let { prop("Alexa.ThermostatController", "targetSetpoint", temp(it.toDouble())) }
        if (d.type == DeviceType.AC) prop("Alexa.ThermostatController", "thermostatMode",
            JsonPrimitive(if (!d.isOn) "OFF" else when (d.acMode) { AcMode.COOL -> "COOL"; AcMode.HEAT -> "HEAT"; else -> "AUTO" }))
        (d.temperatureC ?: d.ambientTempC)?.let { prop("Alexa.TemperatureSensor", "temperature", temp(it)) }
    })

    private fun temp(v: Double) = buildJsonObject { put("value", v); put("scale", "CELSIUS") }

    private fun alexaEvent(ns: String, name: String, correlation: String?, endpointId: String?, token: String?, payload: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        putJsonObject("event") {
            putJsonObject("header") {
                put("namespace", ns); put("name", name); put("payloadVersion", "3"); put("messageId", "evt-$endpointId")
                correlation?.let { put("correlationToken", it) }
            }
            putJsonObject("endpoint") {
                token?.let { putJsonObject("scope") { put("type", "BearerToken"); put("token", it) } }
                endpointId?.let { put("endpointId", it) }
            }
            putJsonObject("payload", payload)
        }
    }

    fun alexaError(correlation: String?, endpointId: String?, message: String) = alexaEvent("Alexa", "ErrorResponse", correlation, endpointId, null) {
        put("type", if (message == "NO_SUCH_ENDPOINT") "NO_SUCH_ENDPOINT" else "ENDPOINT_UNREACHABLE"); put("message", message)
    }

    fun sampleAlexaDirective(deviceId: String, on: Boolean = true): String = pretty(buildJsonObject {
        putJsonObject("directive") {
            putJsonObject("header") {
                put("namespace", "Alexa.PowerController"); put("name", if (on) "TurnOn" else "TurnOff")
                put("payloadVersion", "3"); put("messageId", "dev-sim-1"); put("correlationToken", "dev-corr-1")
            }
            putJsonObject("endpoint") {
                putJsonObject("scope") { put("type", "BearerToken"); put("token", "access-token-from-skill") }
                put("endpointId", deviceId)
            }
            putJsonObject("payload") {}
        }
    })

    fun sampleAlexaThermostatDirective(deviceId: String, celsius: Int): String = pretty(buildJsonObject {
        putJsonObject("directive") {
            putJsonObject("header") {
                put("namespace", "Alexa.ThermostatController"); put("name", "SetTargetTemperature")
                put("payloadVersion", "3"); put("messageId", "dev-sim-2"); put("correlationToken", "dev-corr-2")
            }
            putJsonObject("endpoint") { put("endpointId", deviceId) }
            putJsonObject("payload") { putJsonObject("targetSetpoint") { put("value", celsius); put("scale", "CELSIUS") } }
        }
    })

    // ================================== GOOGLE =========================================

    fun googleSync(devices: List<SmartDevice>, requestId: String, agentUserId: String): JsonObject = buildJsonObject {
        put("requestId", requestId)
        putJsonObject("payload") {
            put("agentUserId", agentUserId)
            putJsonArray("devices") {
                // Google's CameraStream trait needs a cloud-reachable stream: cameras stay local-only.
                devices.filter { it.type != DeviceType.CAMERA }.forEach { d ->
                    addJsonObject {
                        put("id", d.id)
                        put("type", when (d.type) {
                            DeviceType.LIGHT -> "action.devices.types.LIGHT"
                            DeviceType.SWITCH -> "action.devices.types.OUTLET"
                            DeviceType.AC -> "action.devices.types.AC_UNIT"
                            DeviceType.SENSOR -> "action.devices.types.SENSOR"
                            DeviceType.CAMERA -> "action.devices.types.CAMERA"
                        })
                        putJsonArray("traits") {
                            when (d.type) {
                                DeviceType.SWITCH -> add("action.devices.traits.OnOff")
                                DeviceType.LIGHT -> { add("action.devices.traits.OnOff"); add("action.devices.traits.Brightness"); add("action.devices.traits.ColorSetting") }
                                DeviceType.AC -> { add("action.devices.traits.OnOff"); add("action.devices.traits.TemperatureSetting") }
                                DeviceType.SENSOR -> { add("action.devices.traits.TemperatureControl"); add("action.devices.traits.HumiditySetting") }
                                DeviceType.CAMERA -> {}
                            }
                        }
                        putJsonObject("name") {
                            put("name", d.name)
                            putJsonArray("nicknames") { add(d.nameAr) }
                        }
                        put("willReportState", true)
                        put("roomHint", d.room.labelEn)
                        putJsonObject("attributes") {
                            when (d.type) {
                                DeviceType.LIGHT -> putJsonObject("colorTemperatureRange") { put("temperatureMinK", 2700); put("temperatureMaxK", 6500) }
                                DeviceType.AC -> {
                                    put("availableThermostatModes", JsonArray(listOf("off", "cool", "heat", "fan-only", "auto").map(::JsonPrimitive)))
                                    put("thermostatTemperatureUnit", "C")
                                    putJsonObject("thermostatTemperatureRange") { put("minThresholdCelsius", 16); put("maxThresholdCelsius", 30) }
                                }
                                DeviceType.SENSOR -> {
                                    put("queryOnlyTemperatureControl", true); put("temperatureUnitForUX", "C")
                                    put("queryOnlyHumiditySetting", true)
                                    putJsonObject("temperatureRange") { put("minThresholdCelsius", -20); put("maxThresholdCelsius", 60) }
                                }
                                DeviceType.SWITCH, DeviceType.CAMERA -> {}
                            }
                        }
                        putJsonObject("deviceInfo") { put("manufacturer", "HomeCore"); put("model", d.type.name.lowercase()); put("swVersion", "1.0.0") }
                    }
                }
            }
        }
    }

    fun googleState(d: SmartDevice): JsonObject = buildJsonObject {
        put("online", d.isOnline); put("status", if (d.isOnline) "SUCCESS" else "OFFLINE")
        if (d.isControllable) put("on", d.isOn)
        d.brightness?.let { put("brightness", it) }
        d.colorTempKelvin?.let { putJsonObject("color") { put("temperatureK", it) } }
        if (d.type == DeviceType.AC) {
            put("thermostatMode", if (!d.isOn) "off" else when (d.acMode) { AcMode.COOL -> "cool"; AcMode.HEAT -> "heat"; AcMode.FAN -> "fan-only"; else -> "auto" })
            d.targetTempC?.let { put("thermostatTemperatureSetpoint", it) }
            d.ambientTempC?.let { put("thermostatTemperatureAmbient", it) }
        }
        if (d.type == DeviceType.SENSOR) {
            d.temperatureC?.let { put("temperatureAmbientCelsius", it) }
            d.humidityPercent?.let { put("humidityAmbientPercent", it) }
        }
    }

    /** Handles a full Google fulfillment request body (SYNC / QUERY / EXECUTE / DISCONNECT). */
    fun parseGoogleRequest(raw: String, devices: List<SmartDevice>, agentUserId: String = "homecore-user"): FulfillmentRequest? {
        val root = json.parseToJsonElement(raw).jsonObject
        val requestId = root.str("requestId") ?: "req"
        val input = root["inputs"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        return when (input.str("intent")) {
            "action.devices.SYNC" -> FulfillmentRequest("google", emptyList()) { updated, _ -> googleSync(updated, requestId, agentUserId) }
            "action.devices.QUERY" -> {
                val ids = input["payload"]?.jsonObject?.get("devices")?.jsonArray?.mapNotNull { it.jsonObject.str("id") } ?: emptyList()
                FulfillmentRequest("google", emptyList()) { updated, _ ->
                    buildJsonObject {
                        put("requestId", requestId)
                        putJsonObject("payload") {
                            putJsonObject("devices") {
                                ids.forEach { id ->
                                    val d = updated.firstOrNull { it.id == id }
                                    put(id, d?.let(::googleState) ?: buildJsonObject { put("status", "ERROR"); put("errorCode", "deviceNotFound") })
                                }
                            }
                        }
                    }
                }
            }
            "action.devices.EXECUTE" -> {
                val commands = mutableListOf<DeviceCommand>()
                input["payload"]?.jsonObject?.get("commands")?.jsonArray?.forEach { group ->
                    val g = group.jsonObject
                    val ids = g["devices"]?.jsonArray?.mapNotNull { it.jsonObject.str("id") } ?: emptyList()
                    g["execution"]?.jsonArray?.forEach { exec ->
                        val e = exec.jsonObject
                        val p = e["params"]?.jsonObject ?: JsonObject(emptyMap())
                        ids.forEach { id -> googleExecution(id, e.str("command"), p, devices)?.let(commands::add) }
                    }
                }
                FulfillmentRequest("google", commands) { updated, errors ->
                    buildJsonObject {
                        put("requestId", requestId)
                        putJsonObject("payload") {
                            putJsonArray("commands") {
                                commands.map { it.deviceId }.distinct().forEach { id ->
                                    addJsonObject {
                                        putJsonArray("ids") { add(id) }
                                        val err = errors[id]
                                        if (err != null) { put("status", "ERROR"); put("errorCode", "deviceTurnedOff"); put("debugString", err) }
                                        else { put("status", "SUCCESS"); updated.firstOrNull { it.id == id }?.let { put("states", googleState(it)) } }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            "action.devices.DISCONNECT" -> FulfillmentRequest("google", emptyList()) { _, _ -> buildJsonObject {} }
            else -> null
        }
    }

    private fun googleExecution(id: String, command: String?, p: JsonObject, devices: List<SmartDevice>): DeviceCommand? = when (command) {
        "action.devices.commands.OnOff" -> DeviceCommand(id, isOn = p["on"]?.jsonPrimitive?.booleanOrNull)
        "action.devices.commands.BrightnessAbsolute" -> DeviceCommand(id, isOn = true, brightness = p.int("brightness"))
        "action.devices.commands.BrightnessRelative" -> {
            val cur = devices.firstOrNull { it.id == id }?.brightness ?: 50
            DeviceCommand(id, isOn = true, brightness = (cur + (p.int("brightnessRelativePercent") ?: (p.int("brightnessRelativeWeight") ?: 0) * 10)).coerceIn(0, 100))
        }
        "action.devices.commands.ColorAbsolute" -> DeviceCommand(id, isOn = true,
            colorTempKelvin = p["color"]?.jsonObject?.int("temperature") ?: p["color"]?.jsonObject?.int("temperatureK"))
        "action.devices.commands.ThermostatTemperatureSetpoint" ->
            DeviceCommand(id, isOn = true, targetTempC = p["thermostatTemperatureSetpoint"]?.jsonPrimitive?.doubleOrNull?.let { kotlin.math.round(it).toInt() })
        "action.devices.commands.ThermostatSetMode" -> when (p.str("thermostatMode")) {
            "off" -> DeviceCommand(id, isOn = false)
            "cool" -> DeviceCommand(id, isOn = true, acMode = AcMode.COOL)
            "heat" -> DeviceCommand(id, isOn = true, acMode = AcMode.HEAT)
            "fan-only" -> DeviceCommand(id, isOn = true, acMode = AcMode.FAN)
            else -> DeviceCommand(id, isOn = true, acMode = AcMode.AUTO)
        }
        else -> null
    }

    fun sampleGoogleExecute(deviceId: String, brightness: Int): String = pretty(buildJsonObject {
        put("requestId", "ff36a3cc-ec34-11e6-b1a0-64510650abcf")
        putJsonArray("inputs") {
            addJsonObject {
                put("intent", "action.devices.EXECUTE")
                putJsonObject("payload") {
                    putJsonArray("commands") {
                        addJsonObject {
                            putJsonArray("devices") { addJsonObject { put("id", deviceId) } }
                            putJsonArray("execution") {
                                addJsonObject {
                                    put("command", "action.devices.commands.BrightnessAbsolute")
                                    putJsonObject("params") { put("brightness", brightness) }
                                }
                            }
                        }
                    }
                }
            }
        }
    })

    fun sampleGoogleQuery(ids: List<String>): String = pretty(buildJsonObject {
        put("requestId", "query-1")
        putJsonArray("inputs") {
            addJsonObject {
                put("intent", "action.devices.QUERY")
                putJsonObject("payload") { putJsonArray("devices") { ids.forEach { id -> addJsonObject { put("id", id) } } } }
            }
        }
    })

    // ================================== SIRI / WEBHOOK =================================

    /** Shape the Swift AppIntent forwards into Kotlin (see iosApp/SmartHomeIntents.swift). */
    fun siriIntentPayload(intent: String, targetId: String, phrase: String): JsonObject = buildJsonObject {
        put("source", "siri"); put("intent", intent); put("target", targetId); put("utterance", phrase)
        put("deepLink", if (intent == "RunSceneIntent") "homecore://scene/$targetId" else "homecore://device/$targetId/on")
    }

    /** IFTTT / generic webhook payload sent on every state change. */
    fun webhookEvent(d: SmartDevice): JsonObject = buildJsonObject {
        put("event", "device_state_changed"); put("deviceId", d.id); put("name", d.name)
        put("room", d.room.name); put("type", d.type.name)
        put("value1", d.name); put("value2", if (d.isOn) "on" else "off")
        put("value3", (d.brightness ?: d.targetTempC ?: d.powerWatts ?: d.temperatureC)?.toString() ?: "")
        put("state", googleState(d))
    }
}

private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
