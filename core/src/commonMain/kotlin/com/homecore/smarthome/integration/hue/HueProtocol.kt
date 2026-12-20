package com.homecore.smarthome.integration.hue

import com.homecore.smarthome.integration.arr
import com.homecore.smarthome.integration.bool
import com.homecore.smarthome.integration.int
import com.homecore.smarthome.integration.num
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Philips Hue CLIP v2 parsing and request building (pure functions, no I/O). docs/INTEGRATIONS.md. */
object HueProtocol {
    const val APP_NAME = "homecore#hub"
    const val MAX_RESOURCES = 5_000
    private val json = Json { ignoreUnknownKeys = true }

    /** `GET /clip/v2/resource` (or one type) → resources. Errors listed in `errors` raise [HueException]. */
    fun parseResources(body: String): List<JsonObject> {
        val root = parse(body) as? JsonObject ?: throw HueException("Unexpected Hue answer")
        checkErrors(root)
        val data = root.arr("data") ?: return emptyList()
        if (data.size > MAX_RESOURCES) throw HueException("Hue bridge sent too many resources")
        return data.filterIsInstance<JsonObject>()
    }

    private fun checkErrors(root: JsonObject) {
        val errors = root.arr("errors")?.filterIsInstance<JsonObject>().orEmpty()
        if (errors.isNotEmpty()) throw HueException(errors.joinToString("; ") { it.str("description") ?: "error" })
    }

    private fun parse(body: String): JsonElement = try { json.parseToJsonElement(body) } catch (e: Exception) { throw HueException("The bridge did not answer with JSON") }

    /** Result of `POST /api` (link-button pairing). */
    sealed interface Pairing {
        data class Success(val appKey: String, val clientKey: String?) : Pairing
        /** The link button was not pressed yet (error type 101). */
        data object LinkButtonNotPressed : Pairing
        data class Failed(val message: String) : Pairing
    }

    fun pairingRequest(): String = buildJsonObject { put("devicetype", APP_NAME); put("generateclientkey", true) }.toString()

    fun parsePairing(body: String): Pairing {
        val arr = parse(body) as? JsonArray ?: return Pairing.Failed("Unexpected answer")
        val first = arr.firstOrNull() as? JsonObject ?: return Pairing.Failed("Empty answer")
        first.obj("success")?.let { s ->
            val key = s.str("username") ?: return Pairing.Failed("The bridge sent no key")
            return Pairing.Success(key, s.str("clientkey"))
        }
        val err = first.obj("error")
        return if (err?.int("type") == 101) Pairing.LinkButtonNotPressed else Pairing.Failed(err?.str("description") ?: "Pairing failed")
    }

    /** `GET /api/config` (no auth): name, bridge id, model, software version. */
    class BridgeInfo(val name: String, val bridgeId: String, val model: String?, val swVersion: String?, val apiVersion: String?)

    fun parseBridgeConfig(body: String): BridgeInfo {
        val o = parse(body) as? JsonObject ?: throw HueException("Not a Hue bridge")
        val id = o.str("bridgeid") ?: throw HueException("Not a Hue bridge")
        return BridgeInfo(o.str("name") ?: "Hue Bridge", id.uppercase(), o.str("modelid"), o.str("swversion"), o.str("apiversion"))
    }

    // ------------------------------------------------------------------ the resource model

    /** All resources by `type/id`. Updates merge partial objects as the event stream sends them. */
    class Model {
        private val items = LinkedHashMap<String, JsonObject>()

        val size: Int get() = items.size
        fun get(type: String, id: String): JsonObject? = items["$type/$id"]
        fun ofType(type: String): List<JsonObject> = items.values.filter { it.str("type") == type }
        fun replaceAll(list: List<JsonObject>) { items.clear(); list.forEach(::put) }
        fun put(o: JsonObject) {
            val type = o.str("type") ?: return
            val id = o.str("id") ?: return
            if (items.size >= MAX_RESOURCES && "$type/$id" !in items) return
            items["$type/$id"] = o
        }
        fun remove(type: String, id: String) { items.remove("$type/$id") }

        /** Applies one `data` array of an event-stream message. Returns the resources it touched. */
        fun apply(eventType: String, data: List<JsonObject>): List<JsonObject> = data.mapNotNull { d ->
            val type = d.str("type") ?: return@mapNotNull null
            val id = d.str("id") ?: return@mapNotNull null
            when (eventType) {
                "delete" -> { remove(type, id); d }
                "add" -> { put(d); d }
                "update" -> { val merged = (items["$type/$id"]?.let { deepMerge(it, d) } ?: d) as JsonObject; items["$type/$id"] = merged; merged }
                else -> null
            }
        }
    }

    /** Recursively merges [patch] over [base]; arrays and primitives in [patch] replace. */
    fun deepMerge(base: JsonElement, patch: JsonElement): JsonElement =
        if (base is JsonObject && patch is JsonObject) {
            val out = LinkedHashMap(base)
            for ((k, v) in patch) out[k] = out[k]?.let { deepMerge(it, v) } ?: v
            JsonObject(out)
        } else patch

    class StreamEvent(val type: String, val data: List<JsonObject>)

    /** One `data:` payload of `/eventstream/clip/v2`: an array of `{type: update|add|delete|error, data: [...]}`. */
    fun parseStreamEvents(payload: String): List<StreamEvent> {
        val arr = try { json.parseToJsonElement(payload) as? JsonArray } catch (e: Exception) { null } ?: return emptyList()
        return arr.filterIsInstance<JsonObject>().map { StreamEvent(it.str("type") ?: "", it.arr("data")?.filterIsInstance<JsonObject>().orEmpty()) }
    }

    // ------------------------------------------------------------------ colours

    /** Hue colour temperature range (mirek) when the bulb reports none. */
    const val MIREK_MIN = 153
    const val MIREK_MAX = 500

    fun mirekToKelvin(mirek: Int): Int = (1_000_000.0 / mirek.coerceAtLeast(1)).roundToInt()
    fun kelvinToMirek(kelvin: Int): Int = (1_000_000.0 / kelvin.coerceAtLeast(1000)).roundToInt()

    /** Wide-gamut RGB (0-255) → CIE xy, using Philips' documented gamma and matrix. */
    fun rgbToXy(r: Int, g: Int, b: Int): Pair<Double, Double> {
        fun lin(c: Int): Double { val v = c.coerceIn(0, 255) / 255.0; return if (v > 0.04045) ((v + 0.055) / 1.055).pow(2.4) else v / 12.92 }
        val rl = lin(r); val gl = lin(g); val bl = lin(b)
        val x = rl * 0.664511 + gl * 0.154324 + bl * 0.162028
        val y = rl * 0.283881 + gl * 0.668433 + bl * 0.047685
        val z = rl * 0.000088 + gl * 0.072310 + bl * 0.986039
        val sum = x + y + z
        return if (sum == 0.0) 0.3127 to 0.3290 else (x / sum) to (y / sum)
    }

    /** CIE xy (+ brightness 0..1) → RGB 0-255, inverse of [rgbToXy]. */
    fun xyToRgb(x: Double, y: Double, brightness: Double = 1.0): Triple<Int, Int, Int> {
        if (y <= 0.0) return Triple(0, 0, 0)
        val z = 1.0 - x - y
        val yy = brightness; val xx = (yy / y) * x; val zz = (yy / y) * z
        var r = xx * 1.656492 - yy * 0.354851 - zz * 0.255038
        var g = -xx * 0.707196 + yy * 1.655397 + zz * 0.036152
        var b = xx * 0.051713 - yy * 0.121364 + zz * 1.011530
        fun gamma(c: Double) = if (c <= 0.0031308) 12.92 * c else 1.055 * c.coerceAtLeast(0.0).pow(1 / 2.4) - 0.055
        r = gamma(r.coerceAtLeast(0.0)); g = gamma(g.coerceAtLeast(0.0)); b = gamma(b.coerceAtLeast(0.0))
        val m = max(r, max(g, b))
        if (m > 1.0) { r /= m; g /= m; b /= m }
        fun to8(c: Double) = (min(max(c, 0.0), 1.0) * 255).roundToInt()
        return Triple(to8(r), to8(g), to8(b))
    }

    /** Hue lux from the `light_level` value (`10^((v-1)/10000)`). */
    fun lux(lightLevel: Int): Double = 10.0.pow((lightLevel - 1) / 10000.0)

    // ------------------------------------------------------------------ light state → HA attributes

    class LightView(
        val on: Boolean, val brightnessPct: Double?, val mirek: Int?, val mirekMin: Int, val mirekMax: Int,
        val xy: Pair<Double, Double>?, val hasColor: Boolean, val hasCt: Boolean, val hasDimming: Boolean,
        val effects: List<String>, val effect: String?, val colorMode: String,
    ) {
        /** HA `brightness` 0-255. */
        val brightness255: Int? get() = brightnessPct?.let { (it * 255 / 100.0).roundToInt().coerceIn(if (on) 1 else 0, 255) }
    }

    fun lightView(o: JsonObject): LightView {
        val hasCt = o.obj("color_temperature") != null
        val hasColor = o.obj("color") != null
        val hasDim = o.obj("dimming") != null
        val mirek = o.obj("color_temperature")?.let { if (it.bool("mirek_valid") == false) null else it.int("mirek") }
        val xy = o.obj("color")?.obj("xy")?.let { (it.num("x") ?: return@let null) to (it.num("y") ?: return@let null) }
        val schema = o.obj("color_temperature")?.obj("mirek_schema")
        val effV2 = o.obj("effects_v2")
        val effV1 = o.obj("effects")
        val effectList = (effV2?.obj("action")?.arr("effect_values") ?: effV1?.arr("status_values"))?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
        val effect = (effV2?.obj("status")?.str("effect") ?: effV1?.str("status"))?.takeIf { it != "no_effect" }
        val colorMode = when {
            hasCt && mirek != null -> "color_temp"
            hasColor && xy != null -> "xy"
            hasCt -> "color_temp"
            hasDim -> "brightness"
            else -> "onoff"
        }
        return LightView(
            on = o.obj("on")?.bool("on") == true,
            brightnessPct = o.obj("dimming")?.num("brightness"),
            mirek = mirek, mirekMin = schema?.int("mirek_minimum") ?: MIREK_MIN, mirekMax = schema?.int("mirek_maximum") ?: MIREK_MAX,
            xy = xy, hasColor = hasColor, hasCt = hasCt, hasDimming = hasDim,
            effects = effectList.filter { it != "no_effect" }, effect = effect, colorMode = colorMode,
        )
    }

    // ------------------------------------------------------------------ request bodies

    /** What `light.turn_on` / `light.turn_off` asked for. */
    class LightCommand(
        val on: Boolean? = null,
        val brightnessPct: Double? = null,
        val mirek: Int? = null,
        val xy: Pair<Double, Double>? = null,
        val effect: String? = null,
        val transitionMs: Int? = null,
        val flash: Boolean = false,
    )

    /**
     * CLIP v2 body for a light or grouped_light. A colour or a temperature, never both; brightness 0 means off.
     * [effectsV2] chooses `effects_v2.action.effect` over the older `effects.effect`.
     */
    fun lightBody(c: LightCommand, effectsV2: Boolean = true, minMirek: Int = MIREK_MIN, maxMirek: Int = MIREK_MAX): JsonObject = buildJsonObject {
        val offByBrightness = c.brightnessPct != null && c.brightnessPct <= 0.0
        val on = c.on ?: if (c.brightnessPct != null || c.mirek != null || c.xy != null || c.effect != null) !offByBrightness else null
        if (on != null) put("on", buildJsonObject { put("on", on && !offByBrightness) })
        if (c.brightnessPct != null && !offByBrightness) put("dimming", buildJsonObject { put("brightness", c.brightnessPct.coerceIn(1.0, 100.0)) })
        when {
            c.xy != null -> put("color", buildJsonObject { put("xy", buildJsonObject { put("x", c.xy.first.coerceIn(0.0, 1.0)); put("y", c.xy.second.coerceIn(0.0, 1.0)) }) })
            c.mirek != null -> put("color_temperature", buildJsonObject { put("mirek", c.mirek.coerceIn(minMirek, maxMirek)) })
        }
        c.effect?.let { e ->
            if (effectsV2) put("effects_v2", buildJsonObject { put("action", buildJsonObject { put("effect", e) }) })
            else put("effects", buildJsonObject { put("effect", e) })
        }
        c.transitionMs?.let { put("dynamics", buildJsonObject { put("duration", it.coerceIn(0, 6_000_000)) }) }
        if (c.flash) put("alert", buildJsonObject { put("action", "breathe") })
    }

    fun sceneRecallBody(dynamic: Boolean = false): JsonObject =
        buildJsonObject { put("recall", buildJsonObject { put("action", if (dynamic) "dynamic_palette" else "active") }) }

    fun resourcePath(type: String, id: String) = "/clip/v2/resource/$type/$id"

    /** True when [id] is safe to put into a request path (UUIDs only; never trust bridge data in URLs). */
    fun isSafeId(id: String): Boolean = id.length in 1..64 && id.all { it.isLetterOrDigit() || it == '-' }
}

class HueException(message: String) : Exception(message)

