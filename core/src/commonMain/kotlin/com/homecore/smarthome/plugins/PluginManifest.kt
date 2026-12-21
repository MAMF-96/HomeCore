package com.homecore.smarthome.plugins

import com.homecore.smarthome.yaml.Yaml
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** A plugin could not be read or is not allowed. [code] is the WebSocket error code. */
class PluginException(val code: String, message: String) : Exception(message)

/**
 * Permissions a plugin asks for. Every section of the manifest needs its permission; the admin sees them before
 * installing. There is no code-loading permission: plugins are declarative data, never JVM code.
 */
object PluginPermissions {
    const val BLUEPRINTS = "blueprints"
    const val DASHBOARDS = "dashboards"
    const val CARDS = "cards"
    const val TEMPLATE_ENTITIES = "template_entities"
    const val VIRTUAL_ENTITIES = "virtual_entities"
    const val WYOMING = "wyoming"
    /** `rest:<host>`: HTTP polling of that host only. */
    const val REST_PREFIX = "rest:"
    /** Runs commands on the server: off unless the server operator enables it, admin-only. */
    const val COMMAND_LINE = "command_line"
    const val SENTENCES = "sentences"

    val SIMPLE = setOf(BLUEPRINTS, DASHBOARDS, CARDS, TEMPLATE_ENTITIES, VIRTUAL_ENTITIES, WYOMING, COMMAND_LINE, SENTENCES)

    fun isValid(p: String): Boolean = p in SIMPLE || (p.startsWith(REST_PREFIX) && HOST.matches(p.removePrefix(REST_PREFIX)))

    private val HOST = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+(:[0-9]{1,5})?$")
}

/**
 * A declarative plugin (`plugin.yaml` / JSON): metadata, the permissions it needs and its content sections
 * (`blueprints`, `dashboards`, `cards`, `template_entities`, `virtual_entities`, `rest_sensors`, `command_line_sensors`,
 * `wyoming`, `sentences`). [validate] checks everything a plugin could do wrong before anything is installed.
 */
data class PluginManifest(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    val homecoreMin: String?,
    val permissions: List<String>,
    val raw: JsonObject,
) {
    fun section(key: String): List<JsonObject> = (raw[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    /** Hosts the plugin may poll (`rest:<host>` permissions). */
    val restHosts: Set<String> get() = permissions.filter { it.startsWith(PluginPermissions.REST_PREFIX) }.map { it.removePrefix(PluginPermissions.REST_PREFIX) }.toSet()

    companion object {
        const val MAX_TEXT = 512 * 1024
        /** A plugin id: no `__`, which separates the plugin id from the rest of a sensor id. */
        val ID = Regex("^[a-z](?!.*__)[a-z0-9_]{2,40}$")
        private val VERSION = Regex("^(0|[1-9][0-9]{0,4})\\.(0|[1-9][0-9]{0,4})\\.(0|[1-9][0-9]{0,4})(-[0-9A-Za-z.-]{1,20})?$")
        private val SECTIONS = mapOf(
            "blueprints" to PluginPermissions.BLUEPRINTS, "dashboards" to PluginPermissions.DASHBOARDS, "cards" to PluginPermissions.CARDS,
            "template_entities" to PluginPermissions.TEMPLATE_ENTITIES, "virtual_entities" to PluginPermissions.VIRTUAL_ENTITIES,
            "wyoming" to PluginPermissions.WYOMING, "command_line_sensors" to PluginPermissions.COMMAND_LINE, "sentences" to PluginPermissions.SENTENCES,
            "rest_sensors" to "rest",
        )
        private val META = setOf("id", "name", "version", "author", "description", "homecore_min", "permissions", "homepage", "icon", "name_ar", "description_ar")
        private val json = Json { ignoreUnknownKeys = true }

        /** Parses YAML or JSON text. */
        fun parse(text: String): PluginManifest {
            if (text.length > MAX_TEXT) throw PluginException("too_large", "Plugin is larger than ${MAX_TEXT / 1024} KiB")
            val el = runCatching { if (text.trimStart().startsWith("{")) json.parseToJsonElement(text) else Yaml.parse(text) }.getOrElse {
                throw PluginException("invalid_format", "Plugin is not valid YAML or JSON: ${it.message?.take(120)}")
            }
            return fromJson(el as? JsonObject ?: throw PluginException("invalid_format", "Plugin must be a mapping"))
        }

        fun fromJson(o: JsonObject): PluginManifest {
            fun s(k: String, required: Boolean = true, max: Int = 200): String? {
                val v = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (v == null && required) throw PluginException("invalid_format", "$k is required")
                if (v != null && v.length > max) throw PluginException("invalid_format", "$k is too long")
                return v
            }
            val m = PluginManifest(
                id = s("id")!!, name = s("name", max = 80)!!, version = s("version", max = 40)!!, author = s("author", max = 80)!!,
                description = s("description", required = false, max = 2000).orEmpty(), homecoreMin = s("homecore_min", required = false, max = 40),
                permissions = (o["permissions"] as? JsonArray)?.map { (it as? JsonPrimitive)?.content ?: throw PluginException("invalid_format", "permissions must be strings") }.orEmpty(),
                raw = o,
            )
            m.validate()
            return m
        }

        /** True when [a] < [b] (semantic versions; pre-releases sort before releases). */
        fun older(a: String, b: String): Boolean = compare(a, b) < 0

        fun compare(a: String, b: String): Int {
            fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val pa = parts(a); val pb = parts(b)
            for (i in 0 until 3) { val c = (pa.getOrElse(i) { 0 }).compareTo(pb.getOrElse(i) { 0 }); if (c != 0) return c }
            val ra = a.substringAfter('-', ""); val rb = b.substringAfter('-', "")
            return when { ra == rb -> 0; ra.isEmpty() -> 1; rb.isEmpty() -> -1; else -> ra.compareTo(rb) }
        }
    }

    /** Checks ids, versions, sizes, unknown keys and that every section is covered by a requested permission. */
    fun validate() {
        fun bad(msg: String): Nothing = throw PluginException("invalid_format", msg)
        if (!ID.matches(id)) bad("id must be 3-41 lower-case letters, digits or _ and start with a letter")
        if (!VERSION.matches(version)) bad("version must be semantic (1.2.3)")
        homecoreMin?.let { if (!VERSION.matches(it)) bad("homecore_min must be semantic") }
        if (permissions.size > 30) bad("Too many permissions")
        permissions.forEach { if (!PluginPermissions.isValid(it)) bad("Unknown permission '$it'") }
        for (k in raw.keys) if (k !in META && k !in SECTIONS) bad("Unknown key '$k'")
        for ((section, perm) in SECTIONS) {
            val v = raw[section] ?: continue
            val list = v as? JsonArray ?: bad("$section must be a list")
            if (list.size > 50) bad("$section: at most 50 items")
            if (list.any { it !is JsonObject }) bad("$section items must be mappings")
            if (list.isEmpty()) continue
            if (perm == "rest") { if (restHosts.isEmpty()) bad("rest_sensors need a rest:<host> permission") }
            else if (perm !in permissions) bad("$section needs the '$perm' permission")
        }
        section("blueprints").forEach { b -> if ((b["yaml"] as? JsonPrimitive)?.isString != true && b["blueprint"] !is JsonObject) bad("A blueprint needs yaml text or a blueprint mapping") }
        section("dashboards").forEach { d ->
            val path = (d["url_path"] as? JsonPrimitive)?.content ?: bad("A dashboard needs url_path")
            if (!path.startsWith("plugin-")) bad("Plugin dashboards' url_path must start with plugin-")
            if (d["config"] !is JsonObject) bad("A dashboard needs a config mapping")
        }
        section("cards").forEach { c -> if ((c["name"] as? JsonPrimitive)?.content.isNullOrBlank() || c["config"] !is JsonObject) bad("A card needs name and config") }
        section("template_entities").forEach { t -> if ((t["name"] as? JsonPrimitive)?.content.isNullOrBlank() || (t["state"] as? JsonPrimitive)?.isString != true) bad("A template entity needs name and state") }
        section("virtual_entities").forEach { v ->
            val d = (v["domain"] as? JsonPrimitive)?.content ?: bad("A virtual entity needs domain")
            if (d == "alarm_control_panel" || d == "lock") bad("Plugins cannot create $d entities")
            if (v["code"] != null || v["codes"] != null) bad("Plugins cannot set codes")
        }
        section("rest_sensors").forEach { r ->
            val url = (r["resource"] as? JsonPrimitive)?.content ?: bad("A REST sensor needs resource")
            val host = hostOf(url) ?: bad("resource must be an https:// URL")
            if (host !in restHosts) bad("resource host $host is not in the plugin's rest: permissions")
            val method = (r["method"] as? JsonPrimitive)?.content ?: "GET"
            if (method != "GET") bad("Only GET is allowed")
            val interval = (r["scan_interval"] as? JsonPrimitive)?.intOrNull ?: 300
            if (interval < 30) bad("scan_interval must be at least 30 seconds")
            if ((r["name"] as? JsonPrimitive)?.content.isNullOrBlank()) bad("A REST sensor needs name")
        }
        section("command_line_sensors").forEach { c ->
            val cmd = c["command"] as? JsonArray ?: bad("command must be a list (argv); no shell")
            if (cmd.isEmpty() || cmd.size > 20 || cmd.any { (it as? JsonPrimitive)?.isString != true }) bad("command must be 1-20 strings")
            if ((c["name"] as? JsonPrimitive)?.content.isNullOrBlank()) bad("A command line sensor needs name")
        }
        section("wyoming").forEach { w ->
            if ((w["kind"] as? JsonPrimitive)?.content !in setOf("stt", "tts")) bad("wyoming kind must be stt or tts")
            if ((w["host"] as? JsonPrimitive)?.content.isNullOrBlank() || (w["port"] as? JsonPrimitive)?.intOrNull !in 1..65535) bad("wyoming needs host and port")
        }
        section("sentences").forEach { s ->
            if ((s["intent"] as? JsonPrimitive)?.content.isNullOrBlank() || (s["sentences"] as? JsonArray).isNullOrEmpty()) bad("sentences need intent and sentences")
        }
    }

    /** Lower-case host (with port) of an https URL, or null. */
    private fun hostOf(url: String): String? {
        if (!url.startsWith("https://")) return null
        val rest = url.removePrefix("https://")
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || '@' in authority) return null
        return authority.lowercase().removeSuffix(":443")
    }

    /** A summary for listings. */
    fun summary(): Map<String, JsonElement> = mapOf(
        "id" to JsonPrimitive(id), "name" to JsonPrimitive(name), "version" to JsonPrimitive(version), "author" to JsonPrimitive(author),
        "description" to JsonPrimitive(description), "permissions" to JsonArray(permissions.map(::JsonPrimitive)),
        "name_ar" to (raw["name_ar"] ?: JsonNull), "description_ar" to (raw["description_ar"] ?: JsonNull),
        "contents" to JsonObject(SECTIONS.keys.associateWith { JsonPrimitive(section(it).size) }.filterValues { it.content != "0" }),
    )
}
