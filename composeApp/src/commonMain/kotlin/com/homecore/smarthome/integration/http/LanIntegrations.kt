package com.homecore.smarthome.integration.http

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.integration.Integration
import com.homecore.smarthome.integration.PollingIntegration
import com.homecore.smarthome.integration.arr
import com.homecore.smarthome.integration.bool
import com.homecore.smarthome.integration.deviceId
import com.homecore.smarthome.integration.int
import com.homecore.smarthome.integration.kelvinToMireds
import com.homecore.smarthome.integration.miredsToKelvin
import com.homecore.smarthome.integration.mqtt.findNumber
import com.homecore.smarthome.integration.mqtt.parseJsonOrNull
import com.homecore.smarthome.integration.num
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.prettify
import com.homecore.smarthome.integration.str
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.Protocol
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.request.basicAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.appendPathSegments
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToInt

private fun IntegrationConfig.base() = "http://$host${if (port == 80) "" else ":$port"}"

private fun lanDevice(cfg: IntegrationConfig, local: String, name: String, type: DeviceType) = SmartDevice(
    id = cfg.deviceId(local), name = name, nameAr = name, room = RoomId.OTHER, type = type,
    protocol = Protocol.WIFI, ipAddress = cfg.host,
)

private suspend fun HttpResponse.jsonOrThrow(): JsonElement {
    if (status == HttpStatusCode.Unauthorized) error("Wrong username or password")
    if (!status.isSuccess()) error("HTTP ${status.value}")
    return parseJsonOrNull(bodyAsText()) ?: error("Not a JSON reply")
}

// =====================================================================================  Shelly

/** Pure parsers so they can be unit-tested against captured device replies. */
object ShellyParser {
    /** Gen2+ `Shelly.GetStatus`; `names` comes from `Shelly.GetConfig` (`switch:0.name`). */
    fun gen2(cfg: IntegrationConfig, deviceName: String, status: JsonElement, names: Map<String, String>): List<SmartDevice> {
        val o = status as? JsonObject ?: return emptyList()
        val out = mutableListOf<SmartDevice>()
        val channels = o.keys.filter { it.startsWith("switch:") || it.startsWith("light:") }
        for (key in channels.sorted()) {
            val c = o[key]
            val label = names[key] ?: if (channels.size == 1) deviceName else "$deviceName ${key.substringAfter(':').toInt() + 1}"
            out += if (key.startsWith("light:")) lanDevice(cfg, key, label, DeviceType.LIGHT).copy(
                isOn = c.bool("output") ?: false, brightness = c.int("brightness") ?: 100,
            ) else lanDevice(cfg, key, label, DeviceType.SWITCH).copy(
                isOn = c.bool("output") ?: false, powerWatts = c.num("apower") ?: 0.0,
            )
        }
        val t = o.keys.firstOrNull { it.startsWith("temperature:") }?.let { o[it].num("tC") }
        val h = o.keys.firstOrNull { it.startsWith("humidity:") }?.let { o[it].num("rh") }
        if (t != null || h != null) out += lanDevice(cfg, "sensor", "$deviceName sensor", DeviceType.SENSOR).copy(
            temperatureC = t, humidityPercent = h?.roundToInt(), batteryPercent = o["devicepower:0"].obj("battery")?.int("percent"),
        )
        return out
    }

    fun gen1(cfg: IntegrationConfig, deviceName: String, status: JsonElement): List<SmartDevice> {
        val out = mutableListOf<SmartDevice>()
        val relays = status.arr("relays").orEmpty()
        val meters = status.arr("meters").orEmpty()
        relays.forEachIndexed { i, r ->
            out += lanDevice(cfg, "relay:$i", if (relays.size == 1) deviceName else "$deviceName ${i + 1}", DeviceType.SWITCH).copy(
                isOn = r.bool("ison") ?: false, powerWatts = meters.getOrNull(i).num("power") ?: 0.0,
            )
        }
        status.arr("lights").orEmpty().forEachIndexed { i, l ->
            out += lanDevice(cfg, "light:$i", deviceName, DeviceType.LIGHT).copy(
                isOn = l.bool("ison") ?: false, brightness = l.int("brightness") ?: 100,
                colorTempKelvin = l.int("temp")?.takeIf { it > 0 },
            )
        }
        val t = status.obj("tmp")?.num("tC")
        val h = status.obj("hum")?.num("value")
        if ((t != null && relays.isEmpty()) || h != null) out += lanDevice(cfg, "sensor", "$deviceName sensor", DeviceType.SENSOR).copy(
            temperatureC = t, humidityPercent = h?.roundToInt(), batteryPercent = status.obj("bat")?.int("value"),
        )
        return out
    }
}

class ShellyIntegration(config: IntegrationConfig, logger: DebugLogger, private val http: HttpClient) :
    PollingIntegration(config, logger) {
    private var gen = 0
    private var name = config.name
    private var names = emptyMap<String, String>()

    private suspend fun get(path: String) = http.get(config.base() + path) {
        if (config.username.isNotBlank()) basicAuth(config.username, config.password)
    }.jsonOrThrow()

    override suspend fun poll(): List<SmartDevice> {
        if (gen == 0) {
            val info = get("/shelly")
            gen = info.int("gen") ?: 1
            name = info.str("name") ?: config.name
            if (gen >= 2) runCatching {
                val c = get("/rpc/Shelly.GetConfig") as JsonObject
                names = c.entries.mapNotNull { (k, v) -> v.str("name")?.let { k to it } }.toMap()
                c["sys"].obj("device")?.str("name")?.let { name = it }
            } else runCatching { get("/settings").str("name")?.let { name = it } }
            log("Shelly gen$gen “$name” @ ${config.host}")
        }
        return if (gen >= 2) ShellyParser.gen2(config, name, get("/rpc/Shelly.GetStatus"), names)
        else ShellyParser.gen1(config, name, get("/status"))
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = runCatching {
        val (kind, idx) = device.id.substringAfter(':').split(':').let { it[0] to it[1] }
        val q = buildList {
            if (gen >= 2) {
                add("id=$idx")
                command.isOn?.let { add("on=$it") }
                command.brightness?.let { add("brightness=$it"); if (command.isOn == null) add("on=true") }
            } else {
                command.isOn?.let { add("turn=${if (it) "on" else "off"}") }
                command.brightness?.let { add("brightness=$it"); if (command.isOn == null) add("turn=on") }
                command.colorTempKelvin?.let { add("temp=${it.coerceIn(2700, 6500)}") }
            }
        }.joinToString("&")
        val path = if (gen >= 2) "/rpc/${if (kind == "light") "Light" else "Switch"}.Set?$q" else "/$kind/$idx?$q"
        logger.log(LogChannel.HTTP, LogDirection.OUT, "Shelly ${config.host}$path", source = RepositorySource.LIVE)
        get(path)
        pollSoon()
    }

    override suspend fun ping(): Result<Long> = runCatching {
        val t0 = currentTimeMillis(); get("/shelly"); currentTimeMillis() - t0
    }
}

// =====================================================================================  Tasmota (HTTP)

object TasmotaHttpParser {
    fun parse(cfg: IntegrationConfig, status0: JsonElement): List<SmartDevice> {
        val st = status0.obj("Status")
        val name = st?.arr("FriendlyName")?.firstOrNull()?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            ?: st?.str("DeviceName") ?: cfg.name
        val sts = status0.obj("StatusSTS")
        val sns = status0.obj("StatusSNS")
        val keys = sts?.keys?.filter { Regex("POWER\\d*").matches(it) }?.sorted().orEmpty()
        val dimmer = sts.int("Dimmer")
        val out = keys.mapIndexed { i, key ->
            val isLight = dimmer != null && i == keys.lastIndex
            lanDevice(cfg, key, if (keys.size == 1) name else "$name ${i + 1}", if (isLight) DeviceType.LIGHT else DeviceType.SWITCH).copy(
                isOn = sts.str(key).equals("ON", true),
                brightness = if (isLight) dimmer else null,
                colorTempKelvin = if (isLight) miredsToKelvin(sts.int("CT")) else null,
                powerWatts = if (!isLight && i == 0) findNumber(sns.obj("ENERGY"), "Power") ?: 0.0 else null,
            )
        }.toMutableList()
        val t = findNumber(sns, "Temperature"); val h = findNumber(sns, "Humidity")
        if (t != null || h != null) out += lanDevice(cfg, "sensor", "$name sensor", DeviceType.SENSOR).copy(
            temperatureC = t, humidityPercent = h?.roundToInt(),
        )
        return out
    }
}

class TasmotaHttpIntegration(config: IntegrationConfig, logger: DebugLogger, private val http: HttpClient) :
    PollingIntegration(config, logger) {

    private suspend fun cmnd(c: String) = http.get(config.base() + "/cm") {
        url.parameters.append("cmnd", c)
        if (config.username.isNotBlank()) { url.parameters.append("user", config.username); url.parameters.append("password", config.password) }
    }.jsonOrThrow().also { if (it.str("WARNING") != null) error(it.str("WARNING")!!) }

    override suspend fun poll(): List<SmartDevice> = TasmotaHttpParser.parse(config, cmnd("Status 0"))

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = runCatching {
        val key = device.id.substringAfter(':')
        val cmds = buildList {
            command.isOn?.let { add("$key ${if (it) "ON" else "OFF"}") }
            command.brightness?.let { add("Dimmer $it") }
            command.colorTempKelvin?.let { add("CT ${kelvinToMireds(it).coerceIn(153, 500)}") }
        }
        if (cmds.isEmpty()) error("Not supported by this device")
        val c = if (cmds.size == 1) cmds[0] else "Backlog " + cmds.joinToString("; ")
        logger.log(LogChannel.HTTP, LogDirection.OUT, "Tasmota ${config.host}: $c", source = RepositorySource.LIVE)
        cmnd(c)
        pollSoon()
    }

    override suspend fun ping(): Result<Long> = runCatching {
        val t0 = currentTimeMillis(); cmnd("Status"); currentTimeMillis() - t0
    }
}

// =====================================================================================  ESPHome (web_server)

/** Applies one ESPHome `/events` state message (`{"id":"light-kitchen","state":"ON",...}`) to the device list. */
object EspHomeParser {
    fun apply(cfg: IntegrationConfig, node: String, current: Map<String, SmartDevice>, data: JsonElement): Map<String, SmartDevice> {
        val id = data.str("id") ?: return current
        val domain = id.substringBefore('-')
        val obj = id.substringAfter('-')
        val label = data.str("name") ?: prettify(obj)
        val next = current.toMutableMap()
        when (domain) {
            "light" -> next[id] = (current[id] ?: lanDevice(cfg, id, label, DeviceType.LIGHT).copy(brightness = 100)).let { d ->
                d.copy(
                    isOn = data.str("state").equals("ON", true),
                    brightness = data.num("brightness")?.let { (it * 100 / 255).roundToInt() } ?: d.brightness,
                    colorTempKelvin = data.int("color_temp")?.let { miredsToKelvin(it) } ?: d.colorTempKelvin,
                )
            }
            "switch" -> next[id] = (current[id] ?: lanDevice(cfg, id, label, DeviceType.SWITCH).copy(powerWatts = 0.0))
                .copy(isOn = data.str("state").equals("ON", true))
            "climate" -> next[id] = (current[id] ?: lanDevice(cfg, id, label, DeviceType.AC).copy(targetTempC = 24, acMode = AcMode.COOL)).let { d ->
                val mode = data.str("mode")?.uppercase()
                d.copy(
                    isOn = mode != null && mode != "OFF",
                    acMode = when (mode) { "COOL" -> AcMode.COOL; "HEAT" -> AcMode.HEAT; "FAN_ONLY" -> AcMode.FAN; "AUTO", "HEAT_COOL", "DRY" -> AcMode.AUTO; else -> d.acMode },
                    targetTempC = data.num("target_temperature")?.roundToInt() ?: d.targetTempC,
                    ambientTempC = data.num("current_temperature") ?: d.ambientTempC,
                )
            }
            "sensor" -> {
                val state = data.str("state").orEmpty()
                val v = data.num("value") ?: state.substringBefore(' ').toDoubleOrNull() ?: return current
                val key = "sensor-node"
                fun card() = next[key] ?: lanDevice(cfg, key, node, DeviceType.SENSOR)
                when {
                    state.endsWith("°C") || obj.contains("temp", true) -> next[key] = card().copy(temperatureC = v)
                    obj.contains("hum", true) -> next[key] = card().copy(humidityPercent = v.roundToInt())
                    obj.contains("batt", true) -> next[key] = card().copy(batteryPercent = v.roundToInt())
                    state.endsWith(" W") || obj.contains("power", true) ->
                        next.values.firstOrNull { it.type == DeviceType.SWITCH }?.let { next[it.id.substringAfter(':')] = it.copy(powerWatts = v) }
                }
            }
        }
        return next
    }
}

class EspHomeIntegration(
    override val config: IntegrationConfig,
    private val logger: DebugLogger,
    private val http: HttpClient,
) : Integration {
    private val state = MutableStateFlow<Map<String, SmartDevice>>(emptyMap())
    private val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()
    private val _health = MutableStateFlow<IntegrationHealth>(IntegrationHealth.Stopped)
    override val health: StateFlow<IntegrationHealth> = _health.asStateFlow()
    private var job: Job? = null

    override fun start(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch {
            launch { state.collect { m -> _devices.value = m.values.sortedBy { it.type.ordinal } } }
            var attempt = 0
            while (isActive) {
                _health.value = IntegrationHealth.Connecting
                try {
                    var node = config.name
                    readServerSentEvents(
                        config.host, config.port, "/events", config.username.ifBlank { null }, config.password,
                        onOpen = {
                            _health.value = IntegrationHealth.Online
                            attempt = 0
                            logger.log(LogChannel.HTTP, LogDirection.INFO, "ESPHome ${config.host} event stream open", source = RepositorySource.LIVE)
                        },
                    ) { event, raw ->
                        val data = parseJsonOrNull(raw)
                        if (event == "ping") data.str("title")?.let { node = it }
                        if (event == "state" && data != null) state.update { EspHomeParser.apply(config, node, it, data) }
                    }
                    error("Event stream closed")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    attempt++
                    _health.value = IntegrationHealth.Failed(e.message ?: "Unreachable")
                    state.update { m -> m.mapValues { it.value.copy(isOnline = false) } }
                    delay((1_000L shl attempt.coerceAtMost(5)).coerceAtMost(30_000))
                }
            }
        }
    }

    override suspend fun stop() { job?.cancel(); job = null; _health.value = IntegrationHealth.Stopped }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = runCatching {
        val id = device.id.substringAfter(':')
        val domain = id.substringBefore('-')
        val obj = id.substringAfter('-')
        val (action, params) = when (domain) {
            "light" -> if (command.isOn == false) "turn_off" to emptyList() else "turn_on" to listOfNotNull(
                command.brightness?.let { "brightness" to (it * 255 / 100).toString() },
                command.colorTempKelvin?.let { "color_temp" to kelvinToMireds(it).toString() },
            )
            "switch" -> when (command.isOn) {
                true -> "turn_on"; false -> "turn_off"; null -> error("Not supported by this device")
            } to emptyList()
            "climate" -> "set" to listOfNotNull(
                when {
                    command.acMode != null -> "mode" to when (command.acMode) { AcMode.COOL -> "COOL"; AcMode.HEAT -> "HEAT"; AcMode.FAN -> "FAN_ONLY"; AcMode.AUTO -> "AUTO" }
                    command.isOn == false -> "mode" to "OFF"
                    command.isOn == true -> "mode" to "COOL"
                    else -> null
                },
                command.targetTempC?.let { "target_temperature" to it.toString() },
            )
            else -> error("Not supported by this device")
        }
        logger.log(LogChannel.HTTP, LogDirection.OUT, "ESPHome ${config.host} $domain/$obj/$action $params", source = RepositorySource.LIVE)
        val r = http.post(config.base()) {
            url { appendPathSegments(domain, obj, action); params.forEach { (k, v) -> parameters.append(k, v) } }
            if (config.username.isNotBlank()) basicAuth(config.username, config.password)
        }
        if (!r.status.isSuccess()) error("HTTP ${r.status.value}")
    }

    override suspend fun ping(): Result<Long> = runCatching {
        val t0 = currentTimeMillis()
        val r = http.get(config.base() + "/")
        if (!r.status.isSuccess()) error("HTTP ${r.status.value}")
        currentTimeMillis() - t0
    }
}
