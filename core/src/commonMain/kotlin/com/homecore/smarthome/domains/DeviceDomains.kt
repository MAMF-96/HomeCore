package com.homecore.smarthome.domains

import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.automation.JsonDocStore
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityServiceHandler
import com.homecore.smarthome.entity.slugify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds

/**
 * The Phase 5 domains as hub-held ("virtual") entities with HA's services: cover, fan, vacuum, valve, humidifier,
 * water_heater, select, number, button, text, date, time, datetime, event, image, siren, lawn_mower, update, lock and
 * alarm_control_panel (manual). They act at once (optimistic), keep their state across restarts and serve as the
 * reference behaviour for the same domains coming from MQTT discovery or plugins. Services are registered per entity
 * owner, so integrations providing the same domains keep their own entities.
 *
 * Lock and alarm codes are only stored as hashes ([CodeHasher]); [list] never returns them.
 */
class DeviceDomains(private val runtime: EntityRuntime, private val docs: JsonDocStore) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val configs = LinkedHashMap<String, JsonObject>()   // entity id → stored config
    private val values = LinkedHashMap<String, JsonObject>()    // entity id → {state, attributes} for restore
    private val alarms = HashMap<String, ManualAlarm>()
    private val sirenJobs = HashMap<String, Job>()
    private val attempts = HashMap<String, CodeAttempts>()   // failed-code lockouts per lock / alarm entity
    private val unregister = ArrayList<() -> Unit>()
    private var scope: CoroutineScope? = null

    init {
        docs.readList(KEY).forEach { c -> (c["entity_id"] as? JsonPrimitive)?.content?.let { configs[it] = c } }
        (docs.readObject(KEY_STATE))?.forEach { (k, v) -> (v as? JsonObject)?.let { values[k] = it } }
        (docs.readObject(KEY_LOCKOUTS))?.forEach { (k, v) -> (v as? JsonObject)?.let { attemptsFor(k).restore(it) } }
    }

    private fun attemptsFor(entityId: String): CodeAttempts = attempts.getOrPut(entityId) { CodeAttempts() }

    private fun persistLockouts() = docs.writeObject(KEY_LOCKOUTS, JsonObject(attempts.mapValues { it.value.toJson() }))

    fun owns(entityId: String) = entityId in configs

    fun start(scope: CoroutineScope) {
        this.scope = scope
        for ((id, c) in configs) materialize(id, c)
        registerServices()
    }

    fun stop() {
        unregister.forEach { it() }; unregister.clear()
        alarms.values.forEach { it.stop() }
        sirenJobs.values.forEach { it.cancel() }; sirenJobs.clear()
        scope = null
        // The entities come back from the store on the next start (with their saved state).
        configs.keys.forEach { runtime.states.remove(it) }
    }

    /** Creates an entity; returns its entity id. [platform] is recorded in the registry (`virtual`, or `plugin:<id>`). */
    fun create(input: JsonObject, platform: String = "virtual"): String {
        val domain = input.s("domain") ?: throw ConfigException("domain is required")
        if (domain !in DOMAINS) throw ConfigException("Unsupported domain $domain")
        val name = input.s("name")?.trim()?.take(64)?.takeIf { it.isNotEmpty() } ?: throw ConfigException("name is required")
        if (configs.size >= MAX_ENTITIES) throw ConfigException("Too many entities")
        var obj = slugify(input.s("id") ?: name).ifEmpty { domain }
        val base = obj; var n = 2
        while ("$domain.$obj" in configs || runtime.states["$domain.$obj"] != null) obj = "${base}_${n++}"
        val entry = runtime.registries.getOrCreateEntity(domain, platform, "virtual:$domain.$obj", obj) {
            it.copy(areaId = input.s("area_id") ?: it.areaId, originalName = name, deviceClass = input.s("device_class"))
        }
        val entityId = entry.entityId
        val stored = normalize(domain, input, entityId, platform)
        configs[entityId] = stored
        persist()
        if (scope != null) materialize(entityId, stored)
        return entityId
    }

    fun delete(entityId: String) {
        configs.remove(entityId) ?: throw ConfigException("Unknown entity $entityId")
        values.remove(entityId)
        alarms.remove(entityId)?.stop()
        sirenJobs.remove(entityId)?.cancel()
        attempts.remove(entityId)
        persist(); persistValues(); persistLockouts()
        runtime.states.remove(entityId)
        runtime.registries.removeEntity(entityId)
    }

    /** Configs without secrets: `has_code` and code names instead of hashes. */
    fun list(platform: String? = null): JsonArray = JsonArray(configs.values.filter { platform == null || it.s("platform") == platform }.map(::publicConfig))

    fun publicConfig(c: JsonObject): JsonObject = buildJsonObject {
        for ((k, v) in c) if (k != "code_hash" && k != "codes") put(k, v)
        put("has_code", c["code_hash"] != null || (c["codes"] as? JsonArray)?.isNotEmpty() == true)
        (c["codes"] as? JsonArray)?.let { arr -> put("code_names", JsonArray(arr.mapNotNull { (it as? JsonObject)?.get("name") })) }
    }

    fun alarm(entityId: String): ManualAlarm? = alarms[entityId]

    /** Admin recovery: clears the failed-code counters and lockouts of an alarm or lock. */
    fun clearLockout(entityId: String) {
        if (!configs.containsKey(entityId)) throw ConfigException("Unknown entity $entityId")
        alarms[entityId]?.clearLockout() ?: attemptsFor(entityId).clear()
        persistLockouts()
    }

    /** Adds or replaces one named alarm code (admin). The code itself is never stored. */
    fun setAlarmCode(entityId: String, name: String, code: String, userId: String?) {
        val c = configs[entityId] ?: throw ConfigException("Unknown alarm $entityId")
        validateCode(code, c.s("code_format") ?: "number")
        val cleanName = name.trim().take(40).ifEmpty { throw ConfigException("name is required") }
        val codes = (c["codes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { it.s("name") != cleanName }
        if (codes.size >= 20) throw ConfigException("At most 20 codes")
        val next = JsonObject(c + ("codes" to JsonArray(codes + buildJsonObject { put("name", cleanName); put("hash", CodeHasher.hash(code)); put("user_id", userId) })))
        configs[entityId] = next; persist()
        alarms[entityId]?.config = alarmConfig(next)
        alarms[entityId]?.publish()
    }

    /**
     * Removes one named code. The last code may only go when the panel does not need one to arm ([code_arm_required]
     * false): otherwise the panel would be armed with no code to change it, and only admins could ever act on it.
     */
    fun removeAlarmCode(entityId: String, name: String) {
        val c = configs[entityId] ?: throw ConfigException("Unknown alarm $entityId")
        val before = (c["codes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val codes = before.filter { it.s("name") != name }
        if (codes.isEmpty() && before.isNotEmpty() && c.b("code_arm_required") != false) {
            throw ConfigException("Cannot remove the last code while code_arm_required is on: set code_arm_required to false first")
        }
        val next = JsonObject(c + ("codes" to JsonArray(codes)))
        configs[entityId] = next; persist()
        alarms[entityId]?.config = alarmConfig(next)
        alarms[entityId]?.publish()
    }

    // ------------------------------------------------------------------------------------------------ config

    private fun validateCode(code: String, format: String) {
        if (code.length !in 4..32) throw ConfigException("A code has 4 to 32 characters")
        if (format == "number" && !code.all { it.isDigit() }) throw ConfigException("This code must be digits only")
    }

    private fun normalize(domain: String, input: JsonObject, entityId: String, platform: String): JsonObject {
        val m = LinkedHashMap<String, JsonElement>()
        val allowed = setOf("name", "name_ar", "area_id", "device_class", "icon", "options", "min", "max", "step", "mode", "unit_of_measurement",
            "event_types", "url", "available_tones", "fan_speed_list", "preset_modes", "available_modes", "operation_list", "pattern",
            "installed_version", "latest_version", "title", "release_url", "release_summary", "code_format", "code_arm_required",
            "arming_time", "delay_time", "trigger_time", "disarm_after_trigger", "arming_states", "max_attempts", "lockout_seconds", "supports_tilt", "speed_count",
            "min_temp", "max_temp", "min_humidity", "max_humidity")
        for ((k, v) in input) if (k in allowed) m[k] = v
        m["domain"] = JsonPrimitive(domain); m["entity_id"] = JsonPrimitive(entityId); m["platform"] = JsonPrimitive(platform)
        when (domain) {
            "select" -> if ((input["options"] as? JsonArray).isNullOrEmpty()) throw ConfigException("A select needs options")
            "number" -> { val min = input.d("min") ?: 0.0; val max = input.d("max") ?: 100.0; if (min >= max) throw ConfigException("min must be below max") }
            "lock" -> input.s("code")?.let { code -> validateCode(code, input.s("code_format") ?: "number"); m["code_hash"] = JsonPrimitive(CodeHasher.hash(code)) }
            "alarm_control_panel" -> {
                val fmt = input.s("code_format") ?: "number"
                val codes = ArrayList<JsonObject>()
                input.s("code")?.let { code -> validateCode(code, fmt); codes += buildJsonObject { put("name", "default"); put("hash", CodeHasher.hash(code)) } }
                (input["codes"] as? JsonArray)?.forEach { e ->
                    val o = e as? JsonObject ?: throw ConfigException("codes must be objects")
                    val code = o.s("code") ?: throw ConfigException("Each code needs a code")
                    validateCode(code, fmt)
                    codes += buildJsonObject { put("name", o.s("name") ?: "code ${codes.size + 1}"); put("hash", CodeHasher.hash(code)); put("user_id", o.s("user_id")) }
                }
                m["codes"] = JsonArray(codes)
                alarmConfig(JsonObject(m)) // validates
            }
        }
        return JsonObject(m)
    }

    private fun alarmConfig(c: JsonObject): AlarmConfig {
        val id = c.s("entity_id")!!.substringAfter('.')
        val base = AlarmConfig(id, c.s("name") ?: id)
        fun times(k: String, def: Map<String, Int>) = (c[k] as? JsonObject)?.mapValues { (_, v) -> ((v as? JsonPrimitive)?.doubleOrNull ?: 0.0).toInt().coerceIn(0, 3600) } ?: def
        val codes = (c["codes"] as? JsonArray).orEmpty().mapNotNull { e -> (e as? JsonObject)?.let { AlarmCode(it.s("name") ?: "", it.s("hash") ?: return@mapNotNull null, it.s("user_id")) } }
        val states = (c["arming_states"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.filter { it in AlarmConfig.ARMED } ?: base.armingStates
        if (states.isEmpty()) throw ConfigException("arming_states must list at least one armed state")
        return base.copy(
            nameAr = c.s("name_ar"), codes = codes, codeFormat = c.s("code_format") ?: "number",
            codeArmRequired = c.b("code_arm_required") ?: true,
            armingTime = times("arming_time", base.armingTime), delayTime = times("delay_time", base.delayTime),
            triggerTime = (c.d("trigger_time") ?: base.triggerTime.toDouble()).toInt().coerceIn(0, 3600),
            disarmAfterTrigger = c.b("disarm_after_trigger") ?: false, armingStates = states,
            maxAttempts = (c.d("max_attempts") ?: 5.0).toInt().coerceIn(1, 20), lockoutSeconds = (c.d("lockout_seconds") ?: 60.0).toInt().coerceIn(5, 900),
        )
    }

    // ------------------------------------------------------------------------------------------------ state

    private fun materialize(entityId: String, c: JsonObject) {
        val domain = c.s("domain") ?: return
        if (domain == "alarm_control_panel") {
            val cfg = alarmConfig(c)
            val counters = attemptsFor(entityId).also { it.policy = CodeAttempts.Policy(cfg.maxAttempts, cfg.lockoutSeconds) }
            val alarm = ManualAlarm(runtime, cfg, counters) {
                alarms[entityId]?.let { values[entityId] = it.snapshot() }
                persistValues(); persistLockouts()
            }
            alarms[entityId] = alarm
            alarm.start(scope ?: return, values[entityId])
            return
        }
        val restored = values[entityId]
        val (state, attrs) = if (restored != null) restored.s("state")!! to (restored["attributes"] as? JsonObject ?: JsonObject(emptyMap())) else initial(domain, c)
        publish(entityId, c, state, JsonObject(attrs.filterKeys { it !in STATIC_KEYS }))
    }

    /** Publishes with the static attributes from the config merged in. */
    private fun publish(entityId: String, c: JsonObject, state: String, dynamic: JsonObject) {
        values[entityId] = buildJsonObject { put("state", state); put("attributes", dynamic) }
        persistValues()
        runtime.states.set(entityId, state, buildJsonObject {
            put("friendly_name", c.s("name"))
            c.s("name_ar")?.let { put("friendly_name_ar", it) }
            c.s("device_class")?.let { put("device_class", it) }
            c.s("icon")?.let { put("icon", it) }
            staticAttributes(c).forEach { (k, v) -> put(k, v) }
            dynamic.forEach { (k, v) -> put(k, v) }
        })
    }

    private fun staticAttributes(c: JsonObject): Map<String, JsonElement> {
        val out = LinkedHashMap<String, JsonElement>()
        val domain = c.s("domain")
        fun copy(vararg keys: String) = keys.forEach { k -> c[k]?.let { out[k] = it } }
        when (domain) {
            "cover" -> out["supported_features"] = JsonPrimitive(if (c.b("supports_tilt") == true) 255 else 15)
            "fan" -> { out["supported_features"] = JsonPrimitive(1 or 2 or 4 or 16 or 32 or (if (c["preset_modes"] != null) 8 else 0)); copy("preset_modes"); out["percentage_step"] = JsonPrimitive(100.0 / ((c.d("speed_count") ?: 4.0).coerceIn(1.0, 100.0))) }
            "vacuum" -> { out["supported_features"] = JsonPrimitive(4 or 8 or 16 or 32 or 64 or 512 or 1024 or 4096 or 8192); out["fan_speed_list"] = c["fan_speed_list"] ?: JsonArray(listOf("quiet", "standard", "turbo").map(::JsonPrimitive)) }
            "valve" -> out["supported_features"] = JsonPrimitive(15)
            "humidifier" -> { out["supported_features"] = JsonPrimitive(if (c["available_modes"] != null) 1 else 0); copy("available_modes"); out["min_humidity"] = JsonPrimitive(c.d("min_humidity") ?: 30.0); out["max_humidity"] = JsonPrimitive(c.d("max_humidity") ?: 80.0) }
            "water_heater" -> { out["supported_features"] = JsonPrimitive(1 or 2 or 4 or 8); out["operation_list"] = c["operation_list"] ?: JsonArray(listOf("eco", "electric", "performance", "off").map(::JsonPrimitive)); out["min_temp"] = JsonPrimitive(c.d("min_temp") ?: 30.0); out["max_temp"] = JsonPrimitive(c.d("max_temp") ?: 75.0) }
            "select" -> copy("options")
            "number" -> { out["min"] = JsonPrimitive(c.d("min") ?: 0.0); out["max"] = JsonPrimitive(c.d("max") ?: 100.0); out["step"] = JsonPrimitive(c.d("step") ?: 1.0); out["mode"] = JsonPrimitive(c.s("mode") ?: "auto"); copy("unit_of_measurement") }
            "text" -> { out["min"] = JsonPrimitive(c.d("min") ?: 0.0); out["max"] = JsonPrimitive(c.d("max") ?: 255.0); out["mode"] = JsonPrimitive(c.s("mode") ?: "text"); copy("pattern") }
            "event" -> out["event_types"] = c["event_types"] ?: JsonArray(listOf(JsonPrimitive("pressed")))
            "image" -> c.s("url")?.let { out["url"] = JsonPrimitive(it); out["entity_picture"] = JsonPrimitive(it) }
            "siren" -> { out["supported_features"] = JsonPrimitive(1 or 2 or 8 or 16 or (if (c["available_tones"] != null) 4 else 0)); copy("available_tones") }
            "lawn_mower" -> out["supported_features"] = JsonPrimitive(7)
            "update" -> { out["supported_features"] = JsonPrimitive(1 or 16); copy("title", "release_url", "release_summary") }
            "lock" -> { if (c["code_hash"] != null) out["code_format"] = JsonPrimitive(if (c.s("code_format") == "text") ".+" else "^\\d{4,32}$"); out["supported_features"] = JsonPrimitive(1) }
        }
        return out
    }

    private fun initial(domain: String, c: JsonObject): Pair<String, JsonObject> = when (domain) {
        "cover" -> "closed" to buildJsonObject { put("current_position", 0); if (c.b("supports_tilt") == true) put("current_tilt_position", 0) }
        "fan" -> "off" to buildJsonObject { put("percentage", 0); put("oscillating", false); put("direction", "forward"); put("preset_mode", null as String?) }
        "vacuum" -> "docked" to buildJsonObject { put("fan_speed", "standard"); put("battery_level", 100) }
        "valve" -> "closed" to buildJsonObject { put("current_position", 0) }
        "humidifier" -> "off" to buildJsonObject { put("humidity", 50); put("mode", (c["available_modes"] as? JsonArray)?.firstOrNull()?.let { (it as JsonPrimitive).content }) }
        "water_heater" -> "eco" to buildJsonObject { put("temperature", 55.0); put("away_mode", "off") }
        "select" -> ((c["options"] as JsonArray).first() as JsonPrimitive).content to JsonObject(emptyMap())
        "number" -> fmt(c.d("min") ?: 0.0) to JsonObject(emptyMap())
        "text" -> "" to JsonObject(emptyMap())
        "date" -> "unknown" to JsonObject(emptyMap())
        "time" -> "unknown" to JsonObject(emptyMap())
        "datetime" -> "unknown" to JsonObject(emptyMap())
        "button", "event", "image" -> "unknown" to JsonObject(emptyMap())
        "siren" -> "off" to buildJsonObject { put("tone", null as String?); put("volume_level", 1.0) }
        "lawn_mower" -> "docked" to JsonObject(emptyMap())
        "update" -> {
            val inst = c.s("installed_version"); val latest = c.s("latest_version")
            (if (inst != null && latest != null && inst != latest) "on" else "off") to buildJsonObject {
                put("installed_version", inst); put("latest_version", latest); put("in_progress", false); put("skipped_version", null as String?); put("auto_update", false)
            }
        }
        "lock" -> "locked" to JsonObject(emptyMap())
        else -> "unknown" to JsonObject(emptyMap())
    }

    // ------------------------------------------------------------------------------------------------ services

    private fun registerServices() {
        for ((domain, services) in SERVICES) for (svc in services) {
            unregister += runtime.services.registerScoped(domain, svc, ::owns, EntityServiceHandler { call ->
                var first: Exception? = null
                for (id in call.entityIds) {
                    try { apply(id, svc, call.data, call.context) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { if (first == null) first = e }
                }
                first?.let { throw it }
                null
            })
        }
    }

    private fun apply(entityId: String, service: String, d: JsonObject, context: Context) {
        val c = configs[entityId] ?: return
        val domain = c.s("domain")!!
        if (domain == "alarm_control_panel") {
            val alarm = alarms[entityId] ?: throw ConfigException("$entityId is not running")
            val code = d.s("code")
            val caller = AlarmCaller.of(context)
            when (service) {
                "alarm_disarm" -> alarm.disarm(code, caller)
                "alarm_arm_home" -> alarm.arm(AlarmConfig.ARMED_HOME, code, caller)
                "alarm_arm_away" -> alarm.arm(AlarmConfig.ARMED_AWAY, code, caller)
                "alarm_arm_night" -> alarm.arm(AlarmConfig.ARMED_NIGHT, code, caller)
                "alarm_arm_vacation" -> alarm.arm(AlarmConfig.ARMED_VACATION, code, caller)
                "alarm_arm_custom_bypass" -> alarm.arm(AlarmConfig.ARMED_CUSTOM_BYPASS, code, caller)
                "alarm_trigger" -> alarm.trigger(code, caller)
            }
            return
        }
        val cur = runtime.states[entityId]
        var state = cur?.state ?: "unknown"
        val a = LinkedHashMap<String, JsonElement>((values[entityId]?.get("attributes") as? JsonObject) ?: JsonObject(emptyMap()))
        val now = runtime.time.now().toString()
        fun num(k: String) = d.d(k) ?: throw ConfigException("$k is required")
        fun pct(k: String) = num(k).also { if (it !in 0.0..100.0) throw ConfigException("$k must be 0 to 100") }
        when (domain) {
            "cover" -> when (service) {
                "open_cover" -> { state = "open"; a["current_position"] = JsonPrimitive(100) }
                "close_cover" -> { state = "closed"; a["current_position"] = JsonPrimitive(0) }
                "stop_cover" -> {}
                "toggle" -> { val open = state != "closed"; state = if (open) "closed" else "open"; a["current_position"] = JsonPrimitive(if (open) 0 else 100) }
                "set_cover_position" -> { val p = pct("position").toInt(); a["current_position"] = JsonPrimitive(p); state = if (p == 0) "closed" else "open" }
                "set_cover_tilt_position" -> a["current_tilt_position"] = JsonPrimitive(pct("tilt_position").toInt())
                "open_cover_tilt" -> a["current_tilt_position"] = JsonPrimitive(100)
                "close_cover_tilt" -> a["current_tilt_position"] = JsonPrimitive(0)
                "stop_cover_tilt" -> {}
                else -> unsupported(entityId, service)
            }
            "fan" -> when (service) {
                "turn_on" -> {
                    state = "on"
                    d.d("percentage")?.let { a["percentage"] = JsonPrimitive(it.coerceIn(0.0, 100.0).toInt()) }
                    d.s("preset_mode")?.let { a["preset_mode"] = JsonPrimitive(preset(c, it)) }
                    if ((a["percentage"] as? JsonPrimitive)?.doubleOrNull ?: 0.0 <= 0.0) a["percentage"] = JsonPrimitive(stepOf(c).toInt().coerceAtLeast(1))
                }
                "turn_off" -> { state = "off" }
                "toggle" -> state = if (state == "on") "off" else "on"
                "set_percentage" -> { val p = pct("percentage").toInt(); a["percentage"] = JsonPrimitive(p); state = if (p == 0) "off" else "on" }
                "increase_speed", "decrease_speed" -> {
                    val step = d.d("percentage_step") ?: stepOf(c)
                    val curP = (a["percentage"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                    val p = (if (service == "increase_speed") curP + step else curP - step).coerceIn(0.0, 100.0).toInt()
                    a["percentage"] = JsonPrimitive(p); state = if (p == 0) "off" else "on"
                }
                "oscillate" -> a["oscillating"] = JsonPrimitive(d.b("oscillating") ?: throw ConfigException("oscillating is required"))
                "set_direction" -> a["direction"] = JsonPrimitive(d.s("direction")?.takeIf { it == "forward" || it == "reverse" } ?: throw ConfigException("direction must be forward or reverse"))
                "set_preset_mode" -> { a["preset_mode"] = JsonPrimitive(preset(c, d.s("preset_mode") ?: throw ConfigException("preset_mode is required"))); state = "on" }
                else -> unsupported(entityId, service)
            }
            "vacuum" -> when (service) {
                "start" -> state = "cleaning"
                "pause" -> state = "paused"
                "stop" -> state = "idle"
                "return_to_base" -> state = "returning"
                "clean_spot" -> state = "cleaning"
                "locate" -> runtime.bus.fire("vacuum_locate", buildJsonObject { put("entity_id", entityId) })
                "set_fan_speed" -> {
                    val sp = d.s("fan_speed") ?: throw ConfigException("fan_speed is required")
                    val list = (staticAttributes(c)["fan_speed_list"] as? JsonArray)?.map { (it as JsonPrimitive).content }.orEmpty()
                    if (sp !in list) throw ConfigException("fan_speed must be one of $list")
                    a["fan_speed"] = JsonPrimitive(sp)
                }
                else -> unsupported(entityId, service)
            }
            "valve" -> when (service) {
                "open_valve" -> { state = "open"; a["current_position"] = JsonPrimitive(100) }
                "close_valve" -> { state = "closed"; a["current_position"] = JsonPrimitive(0) }
                "set_valve_position" -> { val p = pct("position").toInt(); a["current_position"] = JsonPrimitive(p); state = if (p == 0) "closed" else "open" }
                "stop_valve" -> {}
                "toggle" -> { state = if (state == "open") "closed" else "open"; a["current_position"] = JsonPrimitive(if (state == "open") 100 else 0) }
                else -> unsupported(entityId, service)
            }
            "humidifier" -> when (service) {
                "turn_on" -> state = "on"
                "turn_off" -> state = "off"
                "toggle" -> state = if (state == "on") "off" else "on"
                "set_humidity" -> {
                    val h = num("humidity"); val min = c.d("min_humidity") ?: 30.0; val max = c.d("max_humidity") ?: 80.0
                    if (h !in min..max) throw ConfigException("humidity must be between $min and $max")
                    a["humidity"] = JsonPrimitive(h.toInt())
                }
                "set_mode" -> {
                    val mode = d.s("mode") ?: throw ConfigException("mode is required")
                    val modes = (c["available_modes"] as? JsonArray)?.map { (it as JsonPrimitive).content }.orEmpty()
                    if (mode !in modes) throw ConfigException("mode must be one of $modes")
                    a["mode"] = JsonPrimitive(mode)
                }
                else -> unsupported(entityId, service)
            }
            "water_heater" -> when (service) {
                "set_temperature" -> {
                    val t = num("temperature"); val min = c.d("min_temp") ?: 30.0; val max = c.d("max_temp") ?: 75.0
                    if (t !in min..max) throw ConfigException("temperature must be between $min and $max")
                    a["temperature"] = JsonPrimitive(t); d.s("operation_mode")?.let { state = opMode(c, it) }
                }
                "set_operation_mode" -> state = opMode(c, d.s("operation_mode") ?: throw ConfigException("operation_mode is required"))
                "turn_on" -> if (state == "off") state = (staticAttributes(c)["operation_list"] as JsonArray).map { (it as JsonPrimitive).content }.first { it != "off" }
                "turn_off" -> state = "off"
                "set_away_mode" -> a["away_mode"] = JsonPrimitive(if (d.b("away_mode") == true) "on" else "off")
                else -> unsupported(entityId, service)
            }
            "select" -> {
                val options = (c["options"] as JsonArray).map { (it as JsonPrimitive).content }
                val idx = options.indexOf(state).coerceAtLeast(0)
                val cycle = d.b("cycle") ?: true
                state = when (service) {
                    "select_option" -> d.s("option")?.takeIf { it in options } ?: throw ConfigException("option must be one of $options")
                    "select_first" -> options.first()
                    "select_last" -> options.last()
                    "select_next" -> options.getOrNull(idx + 1) ?: if (cycle) options.first() else options.last()
                    "select_previous" -> options.getOrNull(idx - 1) ?: if (cycle) options.last() else options.first()
                    else -> unsupported(entityId, service)
                }
            }
            "number" -> {
                if (service != "set_value") unsupported(entityId, service)
                val v = num("value"); val min = c.d("min") ?: 0.0; val max = c.d("max") ?: 100.0
                if (v !in min..max) throw ConfigException("value must be between ${fmt(min)} and ${fmt(max)}")
                state = fmt(v)
            }
            "text" -> {
                if (service != "set_value") unsupported(entityId, service)
                val v = d.s("value") ?: throw ConfigException("value is required")
                val min = (c.d("min") ?: 0.0).toInt(); val max = (c.d("max") ?: 255.0).toInt().coerceAtMost(255)
                if (v.length !in min..max) throw ConfigException("value must be $min to $max characters")
                c.s("pattern")?.let { p -> if (p.length <= 200 && !Regex(p).matches(v)) throw ConfigException("value does not match the pattern") }
                state = v
            }
            "date" -> { state = d.s("date")?.let { runCatching { kotlinx.datetime.LocalDate.parse(it).toString() }.getOrNull() } ?: throw ConfigException("date must be YYYY-MM-DD") }
            "time" -> { state = d.s("time")?.let { runCatching { kotlinx.datetime.LocalTime.parse(it).toString().let { t -> if (t.length == 5) "$t:00" else t } }.getOrNull() } ?: throw ConfigException("time must be HH:MM[:SS]") }
            "datetime" -> { state = d.s("datetime")?.let { runCatching { kotlinx.datetime.Instant.parse(it).toString() }.getOrNull() } ?: throw ConfigException("datetime must be ISO 8601 with a zone") }
            "button" -> { state = now; runtime.bus.fire("button_pressed", buildJsonObject { put("entity_id", entityId) }) }
            "event" -> {
                val type = d.s("event_type") ?: throw ConfigException("event_type is required")
                val types = (staticAttributes(c)["event_types"] as JsonArray).map { (it as JsonPrimitive).content }
                if (type !in types) throw ConfigException("event_type must be one of $types")
                state = now; a["event_type"] = JsonPrimitive(type)
            }
            "siren" -> when (service) {
                "turn_on" -> {
                    state = "on"
                    d.s("tone")?.let { a["tone"] = JsonPrimitive(it) }
                    d.d("volume_level")?.let { a["volume_level"] = JsonPrimitive(it.coerceIn(0.0, 1.0)) }
                    sirenJobs.remove(entityId)?.cancel()
                    d.d("duration")?.takeIf { it > 0 }?.let { secs ->
                        scope?.launch { delay(secs.coerceAtMost(3600.0).seconds); sirenJobs.remove(entityId); apply(entityId, "turn_off", JsonObject(emptyMap()), Context()) }?.let { sirenJobs[entityId] = it }
                    }
                }
                "turn_off" -> { state = "off"; sirenJobs.remove(entityId)?.cancel() }
                "toggle" -> state = if (state == "on") "off" else "on"
                else -> unsupported(entityId, service)
            }
            "lawn_mower" -> state = when (service) { "start_mowing" -> "mowing"; "pause" -> "paused"; "dock" -> "docked"; else -> unsupported(entityId, service) }
            "update" -> when (service) {
                "install" -> { a["installed_version"] = d["version"]?.takeIf { it is JsonPrimitive && it.isString } ?: a["latest_version"] ?: JsonNull; state = "off" }
                "skip" -> { a["skipped_version"] = a["latest_version"] ?: JsonNull; state = "off" }
                "clear_skipped" -> { a["skipped_version"] = JsonNull; state = if (a["installed_version"] != a["latest_version"]) "on" else "off" }
                else -> unsupported(entityId, service)
            }
            "lock" -> {
                c.s("code_hash")?.let { hash ->
                    verifyLockCode(entityId, hash, d.s("code"), AlarmCaller.of(context))
                }
                state = when (service) { "lock" -> "locked"; "unlock" -> "unlocked"; "open" -> "open"; else -> unsupported(entityId, service) }
            }
        }
        publish(entityId, c, state, JsonObject(a))
    }

    /** A lock's code, counted like an alarm's: reserved before the check, lockouts escalate and survive restarts. */
    private fun verifyLockCode(entityId: String, hash: String, code: String?, caller: AlarmCaller) {
        val counters = attemptsFor(entityId)
        val now = runtime.time.now().toEpochMilliseconds()
        val attempt = when (val r = counters.begin(CodeAttempts.keysFor(caller.userId, caller.source), now)) {
            is CodeAttempts.Attempt.LockedOut -> { persistLockouts(); throw ConfigException("Too many wrong codes: locked for ${((r.untilMs - now + 999) / 1000).coerceAtLeast(1)} seconds") }
            is CodeAttempts.Attempt.Allowed -> r
        }
        val ok = code != null && code.length in 1..32 && CodeHasher.verify(code, hash)
        counters.end(attempt, ok, now)
        persistLockouts()
        if (!ok) throw ConfigException(if (counters.lockedUntil(now) != null) "Too many wrong codes" else "Invalid code")
    }

    private fun stepOf(c: JsonObject) = 100.0 / ((c.d("speed_count") ?: 4.0).coerceIn(1.0, 100.0))

    private fun preset(c: JsonObject, mode: String): String {
        val modes = (c["preset_modes"] as? JsonArray)?.map { (it as JsonPrimitive).content }.orEmpty()
        if (mode !in modes) throw ConfigException("preset_mode must be one of $modes")
        return mode
    }

    private fun opMode(c: JsonObject, mode: String): String {
        val list = (staticAttributes(c)["operation_list"] as JsonArray).map { (it as JsonPrimitive).content }
        if (mode !in list) throw ConfigException("operation_mode must be one of $list")
        return mode
    }

    private fun unsupported(entityId: String, service: String): Nothing = throw ConfigException("$service is not supported by $entityId")

    private fun persist() = docs.writeList(KEY, configs.values.toList())
    private fun persistValues() = docs.writeObject(KEY_STATE, JsonObject(values.toMap()))

    companion object {
        const val KEY = "core.virtual"
        const val KEY_STATE = "core.virtual.state"
        const val KEY_LOCKOUTS = "core.virtual.lockouts"
        const val MAX_ENTITIES = 500
        private fun fmt(v: Double) = if (v == kotlin.math.floor(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString() else v.toString()
        private val STATIC_KEYS = setOf("friendly_name", "friendly_name_ar", "supported_features")

        val SERVICES: Map<String, List<String>> = mapOf(
            "cover" to listOf("open_cover", "close_cover", "stop_cover", "toggle", "set_cover_position", "set_cover_tilt_position", "open_cover_tilt", "close_cover_tilt", "stop_cover_tilt"),
            "fan" to listOf("turn_on", "turn_off", "toggle", "set_percentage", "increase_speed", "decrease_speed", "oscillate", "set_direction", "set_preset_mode"),
            "vacuum" to listOf("start", "pause", "stop", "return_to_base", "clean_spot", "locate", "set_fan_speed"),
            "valve" to listOf("open_valve", "close_valve", "set_valve_position", "stop_valve", "toggle"),
            "humidifier" to listOf("turn_on", "turn_off", "toggle", "set_humidity", "set_mode"),
            "water_heater" to listOf("set_temperature", "set_operation_mode", "turn_on", "turn_off", "set_away_mode"),
            "select" to listOf("select_option", "select_first", "select_last", "select_next", "select_previous"),
            "number" to listOf("set_value"),
            "text" to listOf("set_value"),
            "date" to listOf("set_value"), "time" to listOf("set_value"), "datetime" to listOf("set_value"),
            "button" to listOf("press"),
            "event" to listOf("trigger"),
            "siren" to listOf("turn_on", "turn_off", "toggle"),
            "lawn_mower" to listOf("start_mowing", "pause", "dock"),
            "update" to listOf("install", "skip", "clear_skipped"),
            "lock" to listOf("lock", "unlock", "open"),
            "alarm_control_panel" to listOf("alarm_disarm", "alarm_arm_home", "alarm_arm_away", "alarm_arm_night", "alarm_arm_vacation", "alarm_arm_custom_bypass", "alarm_trigger"),
        )
        val DOMAINS: Set<String> = SERVICES.keys + "image"
    }
}

private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.d(k: String): Double? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() }
private fun JsonObject.b(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
