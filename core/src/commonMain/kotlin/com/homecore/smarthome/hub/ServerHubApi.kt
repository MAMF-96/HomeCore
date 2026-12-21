package com.homecore.smarthome.hub

import com.homecore.smarthome.dashboard.DashboardInfo
import com.homecore.smarthome.dashboard.Lovelace
import com.homecore.smarthome.dashboard.LovelaceConfig
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.repository.ServerSmartHomeRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** [HubApi] over a HomeCore server's WebSocket API (the app in server client mode). */
class ServerHubApi(private val repo: ServerSmartHomeRepository) : HubApi {
    override val kind: String = "server"
    override val entities: StateFlow<Map<String, EntityState>> = repo.entities
    private val json = Json { ignoreUnknownKeys = true }
    /** The admin answer of one session ([ServerSmartHomeRepository.sessionEpoch]); only successful answers are kept. */
    private var admin: Pair<Long, Boolean>? = null

    override suspend fun command(type: String, body: JsonObject): JsonElement = repo.command(type, body)

    override fun subscribe(type: String, body: JsonObject): kotlinx.coroutines.flow.Flow<JsonObject> = repo.subscribe(type, body)

    private suspend fun cmd(type: String, body: JsonObject = JsonObject(emptyMap())): JsonElement = repo.command(type, body)
    private fun obj(vararg p: Pair<String, JsonElement?>) = JsonObject(p.filter { it.second != null }.associate { it.first to it.second!! })
    private fun s(v: String?) = v?.let(::JsonPrimitive)

    override val connected: Flow<Boolean> get() = repo.connectionState
        .map { it is com.homecore.smarthome.model.ConnectionState.Connected }
        .distinctUntilChanged()

    /**
     * Cached per session: a reconnect or another user's token starts a new session and asks again. A failed lookup
     * (offline, not yet authenticated) answers false without being cached, so the next call asks the server.
     */
    override suspend fun isAdmin(): Boolean {
        val epoch = repo.sessionEpoch
        admin?.takeIf { it.first == epoch }?.let { return it.second }
        val answer = runCatching {
            ((cmd("auth/current_user") as? JsonObject)?.get("is_admin") as? JsonPrimitive)?.booleanOrNull ?: false
        }.getOrElse { return false }
        // Only cache when the session did not change while asking.
        if (repo.sessionEpoch == epoch) admin = epoch to answer
        return answer
    }

    override suspend fun services(): Map<String, Set<String>> {
        val r = cmd("get_services") as? JsonObject ?: return emptyMap()
        return r.mapValues { (_, v) -> (v as? JsonObject)?.keys ?: emptySet() }
    }

    override suspend fun callService(domain: String, service: String, data: JsonObject, returnResponse: Boolean): JsonElement? {
        val r = cmd("call_service", obj("domain" to s(domain), "service" to s(service), "service_data" to data, "return_response" to JsonPrimitive(returnResponse)))
        return (r as? JsonObject)?.get("response")
    }

    override suspend fun setState(entityId: String, state: String, attributes: JsonObject) {
        cmd("homecore/states/set", obj("entity_id" to s(entityId), "state" to s(state), "attributes" to attributes))
    }

    override suspend fun fireEvent(type: String, data: JsonObject) {
        cmd("fire_event", obj("event_type" to s(type), "event_data" to data))
    }

    override fun events(type: String?): Flow<HubEvent> = repo.subscribeEvents(type).map { ev ->
        HubEvent(
            (ev["event_type"] as? JsonPrimitive)?.content.orEmpty(),
            ev["data"] as? JsonObject ?: JsonObject(emptyMap()),
            (ev["time_fired"] as? JsonPrimitive)?.content.orEmpty(),
        )
    }

    override suspend fun renderTemplate(template: String, variables: JsonObject): String {
        val r = cmd("render_template", obj("template" to s(template), "variables" to variables)) as? JsonObject
        return when (val v = r?.get("result")) {
            null, JsonNull -> "None"
            is JsonPrimitive -> v.content
            else -> v.toString()
        }
    }

    /** The server renders (read-only, rate-limited per connection) and says which entities the template reads. */
    override suspend fun renderTemplateWithListeners(template: String): TemplateRender {
        val r = cmd("render_template", obj("template" to s(template))) as? JsonObject
        val text = when (val v = r?.get("result")) {
            null, JsonNull -> "None"
            is JsonPrimitive -> v.content
            else -> v.toString()
        }
        val listeners = r?.get("listeners") as? JsonObject
        fun strings(key: String): Set<String> = (listeners?.get(key) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
        fun flag(key: String): Boolean = (listeners?.get(key) as? JsonPrimitive)?.booleanOrNull ?: true
        return TemplateRender(text, strings("entities"), strings("domains"), allStates = flag("all"), usesNow = flag("time"))
    }

    override suspend fun areas(): Pair<Map<String, String>, Map<String, String>> {
        val areas = (cmd("config/area_registry/list") as? JsonArray).orEmpty().mapNotNull { a ->
            val o = a as? JsonObject ?: return@mapNotNull null
            val id = (o["area_id"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            id to ((o["name"] as? JsonPrimitive)?.content ?: id)
        }.toMap()
        val devices = (cmd("config/device_registry/list") as? JsonArray).orEmpty().mapNotNull { d ->
            val o = d as? JsonObject ?: return@mapNotNull null
            val id = (o["id"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            id to (o["area_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }.toMap()
        val entityAreas = (cmd("config/entity_registry/list") as? JsonArray).orEmpty().mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = (o["entity_id"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val area = (o["area_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: (o["device_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { devices[it] }
            area?.let { id to it }
        }.toMap()
        return areas to entityAreas
    }

    // ---------------------------------------------------------------- dashboards

    override suspend fun dashboards(): List<DashboardInfo> = (cmd("lovelace/dashboards/list") as? JsonArray).orEmpty().mapNotNull {
        runCatching { json.decodeFromJsonElement(DashboardInfo.serializer(), it) }.getOrNull()
    }

    override suspend fun createDashboard(urlPath: String, title: String, icon: String?, personal: Boolean): DashboardInfo =
        json.decodeFromJsonElement(DashboardInfo.serializer(), cmd("lovelace/dashboards/create", obj(
            "url_path" to s(urlPath), "title" to s(title), "icon" to s(icon), "personal" to JsonPrimitive(personal),
        )))

    override suspend fun updateDashboard(id: String, patch: JsonObject): DashboardInfo =
        json.decodeFromJsonElement(DashboardInfo.serializer(), cmd("lovelace/dashboards/update", JsonObject(patch + ("dashboard_id" to JsonPrimitive(id)))))

    override suspend fun deleteDashboard(id: String) { cmd("lovelace/dashboards/delete", obj("dashboard_id" to s(id))) }

    /** Null only when the server reports `config_not_found` (no saved config); any other failure is thrown. */
    override suspend fun dashboardConfig(urlPath: String?): LovelaceConfig? = try {
        val r = cmd("lovelace/config", obj("url_path" to s(urlPath)))
        (r as? JsonObject)?.let { Lovelace.parse(it).config }
    } catch (e: CommandFailedException) {
        if (e.code == "config_not_found") null else throw e
    }

    override suspend fun saveDashboardConfig(urlPath: String?, config: LovelaceConfig) {
        cmd("lovelace/config/save", obj("url_path" to s(urlPath), "config" to config.toJson()))
    }

    // ---------------------------------------------------------------- automations, scripts, scenes

    override suspend fun listConfigs(domain: String): List<ConfigItem> {
        val r = (cmd("config/$domain/list") as? JsonArray).orEmpty()
        return r.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            fun t(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val id = t("id") ?: return@mapNotNull null
            ConfigItem(id, t("entity_id"), t("alias") ?: t("name") ?: id, t("state"), t("source")?.takeIf { it != "user" }, t("error"), t("last_triggered"))
        }.sortedBy { it.name.lowercase() }
    }

    override suspend fun getConfig(domain: String, id: String): JsonObject? = runCatching {
        cmd("config/$domain/config/get", obj("${domain}_id" to s(id))) as? JsonObject
    }.getOrNull()

    override suspend fun saveConfig(domain: String, id: String, config: JsonObject) {
        cmd("config/$domain/config/set", obj("${domain}_id" to s(id), "config" to config))
    }

    override suspend fun deleteConfig(domain: String, id: String) {
        cmd("config/$domain/config/delete", obj("${domain}_id" to s(id)))
    }

    override suspend fun traces(domain: String, id: String): List<JsonObject> =
        (cmd("trace/list", obj("domain" to s(domain), "item_id" to s(id))) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    override suspend fun trace(domain: String, id: String, runId: String): JsonObject? =
        cmd("trace/get", obj("domain" to s(domain), "item_id" to s(id), "run_id" to s(runId))) as? JsonObject

    override suspend fun blueprints(domain: String): List<BlueprintInfo> {
        val r = cmd("blueprint/list", obj("domain" to s(domain))) as? JsonObject ?: return emptyList()
        return r.mapNotNull { (path, v) ->
            val meta = (v as? JsonObject)?.get("metadata") as? JsonObject ?: return@mapNotNull null
            BlueprintInfo(
                path, (meta["name"] as? JsonPrimitive)?.content ?: path, (meta["domain"] as? JsonPrimitive)?.content ?: domain,
                (meta["description"] as? JsonPrimitive)?.content, flattenBlueprintInputs(meta["input"] as? JsonObject),
            )
        }
    }

    override suspend fun captureScene(entityIds: List<String>): JsonObject =
        cmd("scene/capture", obj("entity_ids" to JsonArray(entityIds.map(::JsonPrimitive)))) as? JsonObject ?: JsonObject(emptyMap())

    // ---------------------------------------------------------------- helpers

    override val helperTypes: List<String> = HubApi.HELPER_TYPES
    override suspend fun listHelpers(type: String): List<JsonObject> = (cmd("$type/list") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    override suspend fun createHelper(type: String, data: JsonObject): JsonObject = cmd("$type/create", data) as? JsonObject ?: JsonObject(emptyMap())
    override suspend fun updateHelper(type: String, id: String, data: JsonObject): JsonObject =
        cmd("$type/update", JsonObject(data + ("${type}_id" to JsonPrimitive(id)))) as? JsonObject ?: JsonObject(emptyMap())
    override suspend fun deleteHelper(type: String, id: String) { cmd("$type/delete", buildJsonObject { put("${type}_id", id) }) }

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
}
