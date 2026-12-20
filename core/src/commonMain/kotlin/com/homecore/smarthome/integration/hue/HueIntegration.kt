package com.homecore.smarthome.integration.hue

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.EntityServiceHandler
import com.homecore.smarthome.entity.EventTypes
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.net.NetHttp
import com.homecore.smarthome.integration.net.TlsPinPolicy
import com.homecore.smarthome.integration.net.insecureTestAllowed
import com.homecore.smarthome.integration.net.normalizeFingerprint
import com.homecore.smarthome.integration.net.pinnedNetHttp
import com.homecore.smarthome.integration.str
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/**
 * Philips Hue bridge over CLIP v2: lights, rooms / zones (grouped lights), scenes, motion / temperature / light-level
 * sensors and buttons (`event` entities and `hue_event` bus events). State is pushed by the SSE stream
 * (`/eventstream/clip/v2`); a full refresh runs on connect and every [REFRESH_MS].
 * The bridge certificate is pinned: `options["fingerprint"]` (SHA-256), recorded on first pairing.
 */
class HueIntegration(
    config: IntegrationConfig,
    logger: DebugLogger,
    /** Builds the HTTP layer; the policy pins the bridge certificate. Tests pass a fake. */
    private val httpFactory: (TlsPinPolicy) -> NetHttp = ::pinnedNetHttp,
    /** Called with the fingerprint seen when none was stored (trust on first use), so the hub can persist it. */
    private val onFingerprint: (String) -> Unit = {},
    private val clock: Clock = Clock.System,
    private val commandGapMs: Long = 100,
    /** Whether plain-http bridges (simulator) may be used at all: debug builds / `HOMECORE_ALLOW_INSECURE_TEST=1` only. */
    private val allowInsecure: Boolean = insecureTestAllowed(),
) : EntityIntegration(config, logger) {

    private val model = HueProtocol.Model()
    private var sync: HueSync? = null
    private val sceneActivated = HashMap<String, String>()
    private val sendLock = Mutex()
    private var client: HueClient? = null
    private var http: NetHttp? = null

    /** `http` only for the simulator: the option AND the build / environment flag must both allow it. */
    private val scheme get() = if (config.options["scheme"] == "http" && allowInsecure && config.options["allow_insecure_test"] == "true") "http" else "https"

    override fun registerServices() {
        publisher.service("light", "turn_on") { call -> lightCall(call) { _, _ -> true }; null }
        publisher.service("light", "turn_off") { call -> lightCall(call) { _, _ -> false }; null }
        publisher.service("light", "toggle") { call -> lightCall(call) { _, on -> !on }; null }
        publisher.service("scene", "turn_on", EntityServiceHandler { call -> activateScenes(call); null })
    }

    override suspend fun CoroutineScope.run() {
        val key = config.password
        if (key.isBlank()) throw HueUnauthorizedException()
        var announced: String? = config.options["fingerprint"]?.ifBlank { null }
        val policy = TlsPinPolicy(expected = announced, trustOnFirstUse = true)
        val h = httpFactory(policy).also { http = it }
        val c = HueClient(h, config.host, config.port, scheme, key).also { client = it }
        var failures = 0
        while (isActive) {
            try {
                refresh(c)
                val seen = policy.observed
                if (seen != null) {
                    val pinned = announced
                    if (pinned == null) { announced = seen; onFingerprint(seen) }
                    else if (normalizeFingerprint(pinned) != normalizeFingerprint(seen)) throw HueException("The bridge certificate does not match the pinned fingerprint")
                }
                _health.value = IntegrationHealth.Online
                failures = 0
                val refreshJob = launch { while (isActive) { delay(REFRESH_MS); runCatching { refresh(c) } } }
                try {
                    c.events(onOpen = { log("${config.name} event stream open") }) { payload -> onStreamData(payload) }
                } finally {
                    refreshJob.cancel()
                }
                throw HueException("Event stream closed")
            } catch (e: CancellationException) {
                throw e
            } catch (e: HueUnauthorizedException) {
                throw e
            } catch (e: Throwable) {
                failures++
                _health.value = IntegrationHealth.Failed(describe(e))
                publisher.markUnavailable()
                delay((1_000L shl failures.coerceAtMost(5)).coerceAtMost(30_000))
            }
        }
    }

    private fun describe(e: Throwable): String {
        val m = safeMessage(e)
        return if (m.contains("pinned", ignoreCase = true) || m.contains("certificate", ignoreCase = true)) "The bridge certificate changed (does not match the pinned fingerprint)" else m
    }

    private suspend fun refresh(c: HueClient) {
        model.replaceAll(c.resources())
        rebuild()
    }

    private fun rebuild() {
        val s = HueEntities.build(model, sceneActivated)
        sync = s
        publisher.sync(s.specs)
    }

    private suspend fun onStreamData(payload: String) {
        val events = HueProtocol.parseStreamEvents(payload)
        var changed = false
        for (e in events) {
            val touched = model.apply(e.type, e.data)
            if (touched.isNotEmpty()) changed = true
            for (t in touched) {
                when (t.str("type")) {
                    "button" -> if (e.type == "update") fireButton(t)
                    "scene" -> {
                        val active = (t["status"] as? JsonObject)?.str("active")
                        if (e.type == "update" && active != null && active != "inactive") t.str("id")?.let { sceneActivated[it] = clock.now().toString() }
                    }
                }
            }
        }
        if (changed) rebuild()
    }

    private fun fireButton(b: JsonObject) {
        val event = ((b["button"] as? JsonObject)?.get("button_report") as? JsonObject)?.str("event") ?: (b["button"] as? JsonObject)?.str("last_event") ?: return
        val ownerId = (b["owner"] as? JsonObject)?.str("rid") ?: return
        val control = ((b["metadata"] as? JsonObject)?.get("control_id") as? JsonPrimitive)?.content ?: b.str("id")?.take(8) ?: return
        val entityId = publisher.entityIdOf("sensor-$ownerId", "button-$control") ?: return
        val now = clock.now().toString()
        val prev = publisher.runtime.states[entityId]
        publisher.runtime.states.set(entityId, now, JsonObject((prev?.attributes ?: JsonObject(emptyMap())) + ("event_type" to JsonPrimitive(event))), forceUpdate = true)
        publisher.runtime.bus.fire("hue_event", buildJsonObject {
            put("entity_id", entityId); put("type", event); put("subtype", control); put("device_id", ownerId); put("id", b.str("id") ?: "")
        })
    }

    // ------------------------------------------------------------------ services

    private suspend fun lightCall(call: ServiceCall, wantOn: (JsonObject, Boolean) -> Boolean) {
        val s = sync ?: throw CommandFailedException("Hue bridge not ready")
        var first: Throwable? = null
        for (entityId in call.entityIds) {
            val r = runCatching {
                val (localId, _) = publisher.refOf(entityId) ?: throw CommandFailedException("$entityId is not a Hue light")
                val target = s.lights[localId] ?: throw CommandFailedException("$entityId is not a Hue light")
                val state = publisher.runtime.states[entityId] ?: throw CommandFailedException("$entityId is unknown")
                if (state.state == States.UNAVAILABLE) throw CommandFailedException("${state.attributes.str("friendly_name") ?: entityId} is unreachable")
                val on = wantOn(call.data, state.state == States.ON)
                val cmd = if (on) lightOnCommand(call.data, state.attributes, target) else HueProtocol.LightCommand(on = false, transitionMs = transition(call.data))
                put(target.type, target.id, HueProtocol.lightBody(cmd, target.effectsV2, target.mirekMin, target.mirekMax))
            }.exceptionOrNull()
            if (r is CancellationException) throw r
            if (r != null && first == null) first = r
        }
        first?.let { throw it }
    }

    private fun transition(d: JsonObject): Int? = (d["transition"] as? JsonPrimitive)?.doubleOrNull?.let { (it * 1000).roundToInt() }

    /** `light.turn_on` data (HA names) → a Hue command. */
    internal fun lightOnCommand(d: JsonObject, current: JsonObject, target: HueTarget): HueProtocol.LightCommand {
        fun num(k: String) = (d[k] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() }
        fun list(k: String) = (d[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.let { p -> p.doubleOrNull ?: p.content.toDoubleOrNull() } }
        var pct = num("brightness_pct") ?: num("brightness")?.let { it * 100 / 255.0 }
        val step = num("brightness_step_pct") ?: num("brightness_step")?.let { it * 100 / 255.0 }
        if (step != null) {
            val cur = ((current["brightness"] as? JsonPrimitive)?.doubleOrNull ?: 0.0) * 100 / 255.0
            pct = (cur + step).coerceIn(0.0, 100.0)
        }
        var xy: Pair<Double, Double>? = null
        var mirek: Int? = null
        list("xy_color")?.takeIf { it.size == 2 }?.let { xy = it[0] to it[1] }
        list("rgb_color")?.takeIf { it.size == 3 }?.let { xy = HueProtocol.rgbToXy(it[0].toInt(), it[1].toInt(), it[2].toInt()) }
        list("hs_color")?.takeIf { it.size == 2 }?.let { (h, s) -> val (r, g, b) = hsToRgb(h, s / 100.0); xy = HueProtocol.rgbToXy(r, g, b) }
        num("color_temp_kelvin")?.let { mirek = HueProtocol.kelvinToMirek(it.roundToInt()) }
        num("kelvin")?.let { mirek = HueProtocol.kelvinToMirek(it.roundToInt()) }
        num("color_temp")?.let { mirek = it.roundToInt() }
        if (xy != null) mirek = null
        val effect = d.str("effect")?.let { if (it.equals("none", true)) "no_effect" else it }
        val flash = d.str("flash") != null
        return HueProtocol.LightCommand(on = true, brightnessPct = pct, mirek = mirek, xy = xy, effect = effect, transitionMs = transition(d), flash = flash)
    }

    private fun hsToRgb(h: Double, s: Double): Triple<Int, Int, Int> {
        val c = s; val hh = (h % 360) / 60.0; val x = c * (1 - kotlin.math.abs(hh % 2 - 1)); val m = 1 - c
        val (r, g, b) = when (hh.toInt()) { 0 -> Triple(c, x, 0.0); 1 -> Triple(x, c, 0.0); 2 -> Triple(0.0, c, x); 3 -> Triple(0.0, x, c); 4 -> Triple(x, 0.0, c); else -> Triple(c, 0.0, x) }
        return Triple(((r + m) * 255).roundToInt(), ((g + m) * 255).roundToInt(), ((b + m) * 255).roundToInt())
    }

    private suspend fun activateScenes(call: ServiceCall) {
        val s = sync ?: throw CommandFailedException("Hue bridge not ready")
        val dynamic = (call.data["dynamic"] as? JsonPrimitive)?.booleanOrNull == true
        var first: Throwable? = null
        for (entityId in call.entityIds) {
            val r = runCatching {
                val (localId, key) = publisher.refOf(entityId) ?: throw CommandFailedException("$entityId is not a Hue scene")
                val sceneId = s.scenes["$localId#$key"] ?: throw CommandFailedException("$entityId is not a Hue scene")
                put("scene", sceneId, HueProtocol.sceneRecallBody(dynamic))
                sceneActivated[sceneId] = clock.now().toString()
                rebuild()
            }.exceptionOrNull()
            if (r is CancellationException) throw r
            if (r != null && first == null) first = r
        }
        first?.let { throw it }
    }

    /** Sends [body] (spacing commands as Hue asks) and applies it locally so state follows at once; the event stream corrects it. */
    private suspend fun put(type: String, id: String, body: JsonObject) {
        val c = client ?: throw CommandFailedException("Hue bridge not connected")
        sendLock.withLock {
            c.put(type, id, body)
            delay(commandGapMs)
        }
        val patch = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(body)
        patch["type"] = JsonPrimitive(type); patch["id"] = JsonPrimitive(id)
        (body["color_temperature"] as? JsonObject)?.let { patch["color_temperature"] = JsonObject(it + ("mirek_valid" to JsonPrimitive(true))) }
        if ("color" in body && model.get(type, id)?.get("color_temperature") != null) patch["color_temperature"] = buildJsonObject { put("mirek_valid", false) }
        model.apply("update", listOf(JsonObject(patch)))
        rebuild()
    }

    override suspend fun onStop() {
        http?.close(); http = null; client = null
    }

    companion object {
        const val REFRESH_MS = 300_000L
    }
}
