package com.homecore.smarthome.integration.mqtt

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.integration.Integration
import com.homecore.smarthome.integration.bool
import com.homecore.smarthome.integration.deviceId
import com.homecore.smarthome.integration.int
import com.homecore.smarthome.integration.kelvinToMireds
import com.homecore.smarthome.integration.miredsToKelvin
import com.homecore.smarthome.integration.num
import com.homecore.smarthome.integration.obj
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
import com.homecore.smarthome.integration.hexRgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Talks MQTT to a broker and auto-discovers devices from three dialects:
 *  1. Home Assistant MQTT discovery (ESPHome, Tasmota with SetOption19, Shelly, OpenMQTTGateway, Z2M with HA on, …)
 *  2. Zigbee2MQTT's native bridge (`zigbee2mqtt/bridge/devices`)
 *  3. Tasmota's native discovery (`tasmota/discovery/<mac>/config`)
 * Every message is handled under one lock, so entity state never races with outgoing commands.
 */
class MqttIntegration(
    override val config: IntegrationConfig,
    private val logger: DebugLogger,
) : Integration {

    private class Entity(
        var device: SmartDevice,
        val group: String?,
        val command: (SmartDevice, DeviceCommand) -> List<Pair<String, String>>,
    )

    private val entities = LinkedHashMap<String, Entity>()
    /** topic → (owner, handler). The owner (an entity key) lets removal drop exactly its handlers. */
    private val routes = mutableMapOf<String, MutableList<Pair<String, (String) -> Unit>>>()
    private var owner = ""
    /** discovery config topic → owner key, and owner → its state topic (for Z2M de-duplication). */
    private val discoveryOwners = mutableMapOf<String, String>()
    private val ownerStateTopic = mutableMapOf<String, String>()
    private val lock = Mutex()
    private var client: MqttClient? = null
    private var job: Job? = null
    private var z2mNative = false

    private val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()
    private val _health = MutableStateFlow<IntegrationHealth>(IntegrationHealth.Stopped)
    override val health: StateFlow<IntegrationHealth> = _health.asStateFlow()

    private val dp get() = config.discoveryPrefix.trim('/')
    private val z2m get() = config.zigbee2mqttPrefix.trim('/')

    override fun start(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch {
            var attempt = 0
            while (isActive) {
                _health.value = IntegrationHealth.Connecting
                val c = MqttClient(
                    config.host, config.port, "homecore-${Random.nextInt(100_000, 999_999)}",
                    config.username.ifBlank { null }, config.password.ifBlank { null },
                )
                try {
                    c.connect(this)
                    client = c
                    attempt = 0
                    _health.value = IntegrationHealth.Online
                    log(LogDirection.INFO, "MQTT connected ${config.host}:${config.port}")
                    val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                        c.messages.collect { m -> lock.withLock { handle(m) } }
                    }
                    try {
                        val known = lock.withLock { routes.keys.toList() }
                        c.subscribe(
                            "$dp/+/+/config", "$dp/+/+/+/config", "$z2m/bridge/devices",
                            "tasmota/discovery/+/config", "tasmota/discovery/+/sensors", *known.toTypedArray(),
                        )
                        val cause = c.awaitClosed()
                        throw cause ?: IllegalStateException("Broker closed the connection")
                    } finally {
                        collector.cancel()
                    }
                } catch (e: CancellationException) {
                    c.close(); throw e
                } catch (e: Throwable) {
                    c.close(); client = null
                    attempt++
                    _health.value = IntegrationHealth.Failed(e.message ?: "Connection failed")
                    log(LogDirection.ERROR, "MQTT ${config.host}: ${e.message}")
                    lock.withLock { entities.values.forEach { it.device = it.device.copy(isOnline = false) }; publish() }
                    delay((1_000L shl attempt.coerceAtMost(5)).coerceAtMost(30_000))
                }
            }
        }
    }

    override suspend fun stop() {
        job?.cancel(); job = null
        client?.close(); client = null
        _health.value = IntegrationHealth.Stopped
    }

    override suspend fun ping(): Result<Long> = runCatching { (client ?: error("Not connected")).ping() }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = runCatching {
        val c = client ?: error("MQTT broker offline")
        val local = device.id.substringAfter(':')
        val out = lock.withLock {
            val e = entities[local] ?: error("Unknown device")
            e.command(e.device, command)
        }
        if (out.isEmpty()) error("Not supported by this device")
        out.forEach { (topic, payload) ->
            log(LogDirection.OUT, "→ $topic", payload)
            c.publish(topic, payload)
        }
    }

    // ---------------------------------------------------------------- routing

    private suspend fun handle(m: MqttMessage) {
        when {
            MqttCodec.matches("$dp/+/+/config", m.topic) || MqttCodec.matches("$dp/+/+/+/config", m.topic) -> onDiscovery(m)
            m.topic == "$z2m/bridge/devices" -> onZ2mDevices(m.payload)
            MqttCodec.matches("tasmota/discovery/+/config", m.topic) -> onTasmotaConfig(m.payload)
            MqttCodec.matches("tasmota/discovery/+/sensors", m.topic) -> onTasmotaSensors(m.topic.split('/')[2], m.payload)
        }
        val hs = routes[m.topic] ?: return
        hs.toList().forEach { (_, h) -> runCatching { h(m.payload) } }
        publish()
    }

    private suspend fun route(topic: String?, handler: (String) -> Unit) {
        if (topic.isNullOrBlank()) return
        val list = routes.getOrPut(topic) { mutableListOf() }
        if (list.any { it.first == owner }) return // re-announced: handler already in place
        list += owner to handler
        if (list.size == 1) runCatching { client?.subscribe(topic) }
    }

    private fun forget(key: String) {
        entities.remove(key)
        routes.values.forEach { l -> l.removeAll { it.first == key } }
        ownerStateTopic.remove(key)
    }

    private fun update(local: String, f: (SmartDevice) -> SmartDevice) {
        entities[local]?.let { it.device = f(it.device) }
    }

    private fun publish() { _devices.value = entities.values.map { it.device } }

    private fun newDevice(local: String, name: String, type: DeviceType) = SmartDevice(
        id = config.deviceId(local), name = name, nameAr = name, room = RoomId.OTHER, type = type,
        protocol = Protocol.MQTT, isOnline = true, ipAddress = config.host,
    )

    private fun log(dir: LogDirection, msg: String, payload: String? = null) =
        logger.log(LogChannel.MQTT, dir, msg, payload, RepositorySource.LIVE)

    // ---------------------------------------------------------------- 1. Home Assistant MQTT discovery

    private suspend fun onDiscovery(m: MqttMessage) {
        val parts = m.topic.removePrefix("$dp/").split('/')
        if (m.payload.isBlank()) { // removal: drop exactly the entity this config topic created
            discoveryOwners.remove(m.topic)?.let { forget(it) }
            publish(); return
        }
        val e = DiscoveryParser.parse(m.topic, m.payload, dp) ?: return
        if (z2mNative && e.stateTopic?.startsWith("$z2m/") == true) return
        val local = "ha_" + e.uniqueId
        if (entities.containsKey(local)) return
        owner = local
        discoveryOwners[m.topic] = local
        e.stateTopic?.let { ownerStateTopic[local] = it }
        when (e.component) {
            "light" -> registerLight(local, e)
            "switch" -> registerSwitch(local, e)
            "climate" -> registerClimate(local, e)
            "sensor" -> registerSensor(e)
            else -> return
        }
        route(e.availabilityTopic) { p ->
            val online = p == (e.s("payload_available") ?: "online")
            entities.values.filter { it.group == e.deviceKey }.forEach { it.device = it.device.copy(isOnline = online) }
            update(local) { it.copy(isOnline = online) }
        }
        log(LogDirection.IN, "Discovered ${e.component} “${e.name}”")
        publish()
    }

    private suspend fun registerSwitch(local: String, e: DiscoveryEntity) {
        val on = e.s("payload_on") ?: "ON"
        val off = e.s("payload_off") ?: "OFF"
        val stateOn = e.s("state_on") ?: on
        entities[local] = Entity(newDevice(local, e.name, DeviceType.SWITCH).copy(powerWatts = 0.0), e.deviceKey) { _, c ->
            listOfNotNull(c.isOn?.let { (e.commandTopic ?: return@Entity emptyList()) to (if (it) on else off) })
        }
        route(e.stateTopic) { p ->
            val v = ValueTemplate.render(e.s("value_template"), p) ?: return@route
            update(local) { it.copy(isOn = v == stateOn || v.equals("on", true) || v == "true") }
        }
    }

    private suspend fun registerLight(local: String, e: DiscoveryEntity) {
        val scale = e.raw.int("brightness_scale") ?: 255
        val modes = e.raw["supported_color_modes"]?.toString().orEmpty()
        val hasBri = e.raw.bool("brightness") == true || e.s("brightness_command_topic") != null ||
            listOf("brightness", "color_temp", "rgb", "hs", "xy").any { it in modes }
        val hasCt = e.raw.bool("color_temp") == true || e.s("color_temp_command_topic") != null || "color_temp" in modes
        val hasRgb = e.raw.bool("rgb") == true || e.s("rgb_command_topic") != null || listOf("rgb", "hs", "xy").any { it in modes }
        val base = newDevice(local, e.name, DeviceType.LIGHT).copy(
            brightness = if (hasBri) 100 else null, colorTempKelvin = if (hasCt) 4000 else null, rgbHex = if (hasRgb) "#FFFFFF" else null,
        )
        if (e.isJsonSchema) {
            entities[local] = Entity(base, e.deviceKey) { _, c ->
                val cmdTopic = e.commandTopic ?: return@Entity emptyList()
                listOf(cmdTopic to lightJson(c, scale).toString())
            }
            route(e.stateTopic) { p ->
                val j = parseJsonOrNull(p) ?: return@route
                update(local) { d -> applyLightJson(d, j, scale) }
            }
        } else {
            val on = e.s("payload_on") ?: "ON"
            val off = e.s("payload_off") ?: "OFF"
            entities[local] = Entity(base, e.deviceKey) { _, c ->
                buildList {
                    val bri = c.brightness
                    if (c.isOn != null && !(c.isOn && bri != null && e.s("brightness_command_topic") != null))
                        e.commandTopic?.let { add(it to if (c.isOn) on else off) }
                    if (bri != null) e.s("brightness_command_topic")?.let { add(it to (bri * scale / 100).toString()) }
                    c.colorTempKelvin?.let { k -> e.s("color_temp_command_topic")?.let { add(it to kelvinToMireds(k).toString()) } }
                    c.rgbHex?.let { h -> e.s("rgb_command_topic")?.let { add(it to rgbCsv(h)) } }
                }
            }
            route(e.stateTopic) { p ->
                val v = ValueTemplate.render(e.s("state_value_template"), p) ?: return@route
                update(local) { it.copy(isOn = v == (e.s("state_on") ?: on) || v.equals("on", true)) }
            }
            route(e.s("brightness_state_topic")) { p ->
                val v = ValueTemplate.render(e.s("brightness_value_template"), p)?.toDoubleOrNull() ?: return@route
                update(local) { it.copy(brightness = (v * 100 / scale).roundToInt().coerceIn(0, 100)) }
            }
            route(e.s("color_temp_state_topic")) { p ->
                val v = ValueTemplate.render(e.s("color_temp_value_template"), p)?.toDoubleOrNull() ?: return@route
                update(local) { it.copy(colorTempKelvin = miredsToKelvin(v.toInt())) }
            }
        }
    }

    private suspend fun registerClimate(local: String, e: DiscoveryEntity) {
        var lastMode = "cool"
        entities[local] = Entity(
            newDevice(local, e.name, DeviceType.AC).copy(targetTempC = 24, acMode = AcMode.COOL), e.deviceKey,
        ) { d, c ->
            buildList {
                val modeTopic = e.s("mode_command_topic")
                when {
                    c.acMode != null -> modeTopic?.let { add(it to haMode(c.acMode)) }
                    c.isOn == false -> modeTopic?.let { add(it to "off") }
                    c.isOn == true && !d.isOn -> modeTopic?.let { add(it to lastMode) }
                }
                c.targetTempC?.let { t -> e.s("temperature_command_topic")?.let { add(it to t.toString()) } }
            }
        }
        route(e.s("mode_state_topic")) { p ->
            val v = ValueTemplate.render(e.s("mode_state_template"), p) ?: return@route
            if (v != "off") lastMode = v
            update(local) { it.copy(isOn = v != "off", acMode = acMode(v) ?: it.acMode) }
        }
        route(e.s("temperature_state_topic")) { p ->
            val v = ValueTemplate.render(e.s("temperature_state_template"), p)?.toDoubleOrNull() ?: return@route
            update(local) { it.copy(targetTempC = v.roundToInt()) }
        }
        route(e.s("current_temperature_topic")) { p ->
            val v = ValueTemplate.render(e.s("current_temperature_template"), p)?.toDoubleOrNull() ?: return@route
            update(local) { it.copy(ambientTempC = v) }
        }
    }

    /** Sensors from the same physical device collapse into one card; a power sensor feeds its sibling switch. */
    private suspend fun registerSensor(e: DiscoveryEntity) {
        val unit = e.s("unit_of_measurement").orEmpty()
        val cls = e.deviceClass ?: when {
            unit.contains("°") -> "temperature"; unit == "%" && e.name.contains("hum", true) -> "humidity"
            unit == "W" -> "power"; else -> null
        }
        if (cls !in setOf("temperature", "humidity", "battery", "power")) return
        val group = "grp_" + e.deviceKey
        if (cls != "power" && group !in entities) {
            entities[group] = Entity(newDevice(group, e.deviceName ?: e.name, DeviceType.SENSOR), e.deviceKey) { _, _ -> emptyList() }
        }
        route(e.stateTopic) { p ->
            val v = ValueTemplate.render(e.s("value_template"), p)?.toDoubleOrNull() ?: return@route
            when (cls) {
                "temperature" -> update(group) { it.copy(temperatureC = v) }
                "humidity" -> update(group) { it.copy(humidityPercent = v.roundToInt()) }
                "battery" -> update(group) { it.copy(batteryPercent = v.roundToInt()) }
                "power" -> entities.values.firstOrNull { it.group == e.deviceKey && it.device.type == DeviceType.SWITCH }
                    ?.let { it.device = it.device.copy(powerWatts = v) }
            }
        }
    }

    // ---------------------------------------------------------------- 2. Zigbee2MQTT native

    private suspend fun onZ2mDevices(payload: String) {
        val list = Z2mParser.parseDevices(payload)
        z2mNative = true
        // Drop HA-discovery duplicates of Z2M entities (Z2M with its HA integration on) and devices that left.
        ownerStateTopic.filterValues { it.startsWith("$z2m/") }.keys.toList().forEach { forget(it) }
        val ieees = list.map { "z2m_" + it.ieee }.toSet()
        entities.keys.filter { (it.startsWith("z2m_") && it !in ieees) }.toList().forEach { forget(it) }
        for (d in list) {
            val local = "z2m_" + d.ieee
            owner = local
            val existing = entities[local]
            if (existing != null && existing.group == d.friendlyName) continue
            val type = when (d.kind) {
                Z2mDevice.Kind.LIGHT -> DeviceType.LIGHT; Z2mDevice.Kind.SWITCH -> DeviceType.SWITCH
                Z2mDevice.Kind.CLIMATE -> DeviceType.AC; Z2mDevice.Kind.SENSOR -> DeviceType.SENSOR
            }
            val name = com.homecore.smarthome.integration.prettify(d.friendlyName.substringAfterLast('/'))
            val base = newDevice(local, name, type).copy(
                brightness = if (d.kind == Z2mDevice.Kind.LIGHT) 100 else null,
                colorTempKelvin = if (d.hasColorTemp) 4000 else null,
                rgbHex = if (d.hasColor) "#FFFFFF" else null,
                powerWatts = if (d.kind == Z2mDevice.Kind.SWITCH && "power" in d.numeric) 0.0 else null,
                targetTempC = if (d.kind == Z2mDevice.Kind.CLIMATE) 22 else null,
                acMode = if (d.kind == Z2mDevice.Kind.CLIMATE) AcMode.HEAT else null,
            )
            val topic = "$z2m/${d.friendlyName}"
            entities[local] = Entity(existing?.device?.copy(name = name, nameAr = name) ?: base, d.friendlyName) { dev, c ->
                listOf("$topic/set" to z2mCommand(d, dev, c).toString())
            }
            route(topic) { p ->
                val j = parseJsonOrNull(p) ?: return@route
                update(local) { cur -> applyZ2m(cur, d, j) }
            }
            route("$topic/availability") { p ->
                val online = p == "online" || parseJsonOrNull(p).str("state") == "online"
                update(local) { it.copy(isOnline = online) }
            }
            if (d.kind != Z2mDevice.Kind.SENSOR) runCatching { client?.publish("$topic/get", """{"state":""}""") }
        }
        log(LogDirection.IN, "Zigbee2MQTT: ${list.size} devices")
        publish()
    }

    private fun applyZ2m(cur: SmartDevice, d: Z2mDevice, j: JsonElement): SmartDevice {
        var x = cur
        j.str("state")?.let { x = x.copy(isOn = it.equals("ON", true)) }
        j.num("brightness")?.let { x = x.copy(brightness = (it * 100 / d.brightnessMax).roundToInt().coerceIn(0, 100)) }
        j.int("color_temp")?.let { x = x.copy(colorTempKelvin = miredsToKelvin(it)) }
        j.obj("color")?.let { c -> rgbFromJson(c)?.let { x = x.copy(rgbHex = it) } }
        j.num("temperature")?.let { x = x.copy(temperatureC = it) }
        j.num("humidity")?.let { x = x.copy(humidityPercent = it.roundToInt()) }
        j.num("battery")?.let { x = x.copy(batteryPercent = it.roundToInt()) }
        j.num("power")?.let { x = x.copy(powerWatts = it) }
        j.num("local_temperature")?.let { x = x.copy(ambientTempC = it) }
        d.setpointProperty?.let { p -> j.num(p)?.let { x = x.copy(targetTempC = it.roundToInt()) } }
        j.str("system_mode")?.let { m -> x = x.copy(isOn = m != "off", acMode = acMode(m) ?: x.acMode) }
        return x
    }

    private fun z2mCommand(d: Z2mDevice, dev: SmartDevice, c: DeviceCommand): JsonObject = buildJsonObject {
        if (d.kind == Z2mDevice.Kind.CLIMATE) {
            when {
                c.acMode != null -> put("system_mode", haMode(c.acMode).let { if (it == "fan_only") "fan_only" else it })
                c.isOn == false -> put("system_mode", "off")
                c.isOn == true -> put("system_mode", d.systemModes.firstOrNull { it != "off" } ?: "heat")
            }
            c.targetTempC?.let { t -> d.setpointProperty?.let { put(it, t) } }
            return@buildJsonObject
        }
        c.isOn?.let { put("state", if (it) "ON" else "OFF") }
        c.brightness?.let { put("brightness", it * d.brightnessMax / 100); if (c.isOn == null) put("state", "ON") }
        c.colorTempKelvin?.let { put("color_temp", kelvinToMireds(it)) }
        c.rgbHex?.let { put("color", buildJsonObject { put("hex", it) }) }
        if (c.isOn == null && c.brightness == null && c.colorTempKelvin == null && c.rgbHex == null) put("state", if (dev.isOn) "ON" else "OFF")
    }

    // ---------------------------------------------------------------- 3. Tasmota native discovery

    private suspend fun onTasmotaConfig(payload: String) {
        val n = TasmotaDiscoveryParser.parse(payload) ?: return
        val active = n.relays.withIndex().filter { it.value != 0 }
        val stat = n.topicFor("stat"); val tele = n.topicFor("tele"); val cmnd = n.topicFor("cmnd")
        for ((i, kind) in active) {
            val idx = i + 1
            val local = "tas_${n.mac}_$idx"
            if (local in entities) continue
            owner = local
            val key = if (active.size == 1) "POWER" else "POWER$idx"
            val isLight = kind == 2
            val name = if (active.size == 1) n.name else "${n.name} $idx"
            entities[local] = Entity(
                newDevice(local, name, if (isLight) DeviceType.LIGHT else DeviceType.SWITCH).copy(
                    ipAddress = n.ip ?: config.host,
                    brightness = if (isLight && n.lightSubtype >= 1) 100 else null,
                    colorTempKelvin = if (isLight && n.lightSubtype in setOf(2, 5)) 4000 else null,
                    powerWatts = if (!isLight) 0.0 else null,
                ),
                "tas_${n.mac}",
            ) { _, c ->
                buildList {
                    c.isOn?.let { add("$cmnd/$key" to if (it) "ON" else "OFF") }
                    c.brightness?.let { add("$cmnd/Dimmer" to it.toString()) }
                    c.colorTempKelvin?.let { add("$cmnd/CT" to kelvinToMireds(it).coerceIn(153, 500).toString()) }
                }
            }
            val onState: (String) -> Unit = { p ->
                parseJsonOrNull(p)?.let { j ->
                    update(local) { d ->
                        var x = d
                        j.str(key)?.let { x = x.copy(isOn = it.equals("ON", true)) }
                        if (isLight) {
                            j.int("Dimmer")?.let { x = x.copy(brightness = it) }
                            j.int("CT")?.let { x = x.copy(colorTempKelvin = miredsToKelvin(it)) }
                        }
                        x
                    }
                }
            }
            route("$stat/RESULT", onState)
            route("$tele/STATE", onState)
            route("$tele/LWT") { p -> entities.values.filter { it.group == "tas_${n.mac}" }.forEach { it.device = it.device.copy(isOnline = p.equals("Online", true)) } }
        }
        owner = "tas_${n.mac}_sensorroute"
        route("$tele/SENSOR") { p -> tasmotaSensor(n.mac, n.name, parseJsonOrNull(p)) }
        runCatching { client?.publish("$cmnd/STATE", "") }
        log(LogDirection.IN, "Tasmota “${n.name}” (${active.size} relay${if (active.size == 1) "" else "s"})")
        publish()
    }

    private fun onTasmotaSensors(mac: String, payload: String) {
        val name = entities.values.firstOrNull { it.group == "tas_$mac" }?.device?.name ?: mac
        tasmotaSensor(mac, name, parseJsonOrNull(payload).obj("sn"))
        publish()
    }

    private fun tasmotaSensor(mac: String, name: String, j: JsonElement?) {
        if (j == null) return
        findNumber(j.obj("ENERGY"), "Power")?.let { w ->
            entities["tas_${mac}_1"]?.let { it.device = it.device.copy(powerWatts = w) }
        }
        val t = findNumber(j, "Temperature"); val h = findNumber(j, "Humidity")
        if (t == null && h == null) return
        val local = "tas_${mac}_sensor"
        val e = entities.getOrPut(local) { Entity(newDevice(local, "$name sensor", DeviceType.SENSOR), "tas_$mac") { _, _ -> emptyList() } }
        e.device = e.device.copy(temperatureC = t ?: e.device.temperatureC, humidityPercent = h?.roundToInt() ?: e.device.humidityPercent)
    }

    // ---------------------------------------------------------------- shared helpers

    private fun lightJson(c: DeviceCommand, scale: Int): JsonObject = buildJsonObject {
        val on = c.isOn ?: if (c.brightness != null || c.colorTempKelvin != null || c.rgbHex != null) true else null
        on?.let { put("state", if (it) "ON" else "OFF") }
        c.brightness?.let { put("brightness", it * scale / 100) }
        c.colorTempKelvin?.let { put("color_temp", kelvinToMireds(it)) }
        c.rgbHex?.let { h ->
            val (r, g, b) = hexRgb(h)
            putJsonObject("color") { put("r", r); put("g", g); put("b", b) }
        }
    }

    private fun applyLightJson(d: SmartDevice, j: JsonElement, scale: Int): SmartDevice {
        var x = d
        j.str("state")?.let { x = x.copy(isOn = it.equals("ON", true)) }
        j.num("brightness")?.let { x = x.copy(brightness = (it * 100 / scale).roundToInt().coerceIn(0, 100)) }
        j.int("color_temp")?.let { x = x.copy(colorTempKelvin = miredsToKelvin(it)) }
        j.obj("color")?.let { c -> rgbFromJson(c)?.let { x = x.copy(rgbHex = it) } }
        return x
    }

    private fun rgbFromJson(c: JsonElement): String? {
        c.str("hex")?.let { return it.uppercase() }
        val r = c.int("r") ?: return null; val g = c.int("g") ?: return null; val b = c.int("b") ?: return null
        return "#" + listOf(r, g, b).joinToString("") { it.coerceIn(0, 255).toString(16).padStart(2, '0') }.uppercase()
    }

    private fun rgbCsv(hex: String): String {
        return hexRgb(hex).toList().joinToString(",")
    }

    companion object {
        fun acMode(ha: String): AcMode? = when (ha) {
            "cool" -> AcMode.COOL; "heat" -> AcMode.HEAT; "fan_only", "fan" -> AcMode.FAN
            "auto", "heat_cool", "dry" -> AcMode.AUTO; else -> null
        }
        fun haMode(m: AcMode) = when (m) { AcMode.COOL -> "cool"; AcMode.HEAT -> "heat"; AcMode.FAN -> "fan_only"; AcMode.AUTO -> "auto" }
    }
}

