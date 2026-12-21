package com.homecore.smarthome.hub

import com.homecore.smarthome.automation.AutomationSystem
import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.dashboard.DashboardInfo
import com.homecore.smarthome.dashboard.DashboardStore
import com.homecore.smarthome.dashboard.LovelaceConfig
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.template.jsonToValue
import com.homecore.smarthome.template.pyStr
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * [HubApi] on an in-process entity layer: the app's embedded hub (or a test). Without an [automation] system the
 * automation and helper calls fail with a clear message.
 */
class LocalHubApi(
    val runtime: EntityRuntime,
    val automation: AutomationSystem?,
    val dashboardStore: DashboardStore,
) : HubApi {
    override val kind: String = "local"
    override val entities: StateFlow<Map<String, EntityState>> = runtime.states.states

    override suspend fun isAdmin(): Boolean = true

    override suspend fun command(type: String, body: JsonObject): JsonElement {
        val api = automation?.systemApi ?: throw com.homecore.smarthome.model.CommandFailedException("Not available without a HomeCore server")
        return try {
            automation.features.handle(type, body, com.homecore.smarthome.system.Caller(isAdmin = true))?.let { return it }
            api.handle(type, body, com.homecore.smarthome.system.Caller(isAdmin = true)) ?: throw com.homecore.smarthome.model.CommandFailedException("Needs a HomeCore server")
        } catch (e: com.homecore.smarthome.system.SystemApiException) {
            throw com.homecore.smarthome.model.CommandFailedException(e.message ?: e.code)
        }
    }

    private fun sys(): AutomationSystem = automation ?: throw ConfigException("Automations are not available on this hub")

    override suspend fun services(): Map<String, Set<String>> = runtime.services.services.value

    override suspend fun callService(domain: String, service: String, data: JsonObject, returnResponse: Boolean): JsonElement? =
        runtime.services.callWithResponse(domain, service, data).getOrThrow()

    override suspend fun setState(entityId: String, state: String, attributes: JsonObject) {
        runtime.states.set(entityId, state, attributes)
    }

    override suspend fun fireEvent(type: String, data: JsonObject) {
        require(type.isNotBlank() && type.length <= 64) { "event_type is required" }
        runtime.bus.fire(type, data)
    }

    override fun events(type: String?): Flow<HubEvent> = runtime.bus.events
        .filter { type.isNullOrBlank() || it.type == type }
        .map { HubEvent(it.type, it.data, it.timeFired.toString()) }

    override suspend fun renderTemplate(template: String, variables: JsonObject): String {
        val vars = variables.mapValues { jsonToValue(it.value) }
        val info = automation?.renderTemplate(template, vars)
            ?: com.homecore.smarthome.template.Template(template).renderWithInfo(statesHost, vars)
        return info.value as? String ?: pyStr(info.value)
    }

    /** Rendered on the device with the same engine (and the same limits) as the automations. */
    override suspend fun renderTemplateWithListeners(template: String): TemplateRender {
        val info = automation?.renderTemplate(template, emptyMap())
            ?: com.homecore.smarthome.template.Template(template).renderWithInfo(statesHost, emptyMap())
        return TemplateRender(
            text = info.value as? String ?: pyStr(info.value),
            entities = info.entities, domains = info.domains, allStates = info.allStates, usesNow = info.usesNow,
        )
    }

    private val statesHost = object : com.homecore.smarthome.template.TemplateHost {
        override fun state(entityId: String) = runtime.states[entityId]
        override fun allStates() = runtime.states.states.value.values
        override fun now() = runtime.time.now()
        override val timeZone = kotlinx.datetime.TimeZone.currentSystemDefault()
    }

    override suspend fun areas(): Pair<Map<String, String>, Map<String, String>> {
        val reg = runtime.registries
        val names = reg.areas.value.mapValues { it.value.name }
        val map = runtime.states.states.value.keys.mapNotNull { id -> reg.areaOf(id)?.let { id to it } }.toMap()
        return names to map
    }

    // ---------------------------------------------------------------- dashboards

    override suspend fun dashboards(): List<DashboardInfo> = dashboardStore.list()
    override suspend fun createDashboard(urlPath: String, title: String, icon: String?, personal: Boolean): DashboardInfo =
        dashboardStore.create(urlPath, title, icon)
    override suspend fun updateDashboard(id: String, patch: JsonObject): DashboardInfo = dashboardStore.update(id, patch)
    override suspend fun deleteDashboard(id: String) = dashboardStore.delete(id)
    override suspend fun dashboardConfig(urlPath: String?): LovelaceConfig? = dashboardStore.config(urlPath)
    override suspend fun saveDashboardConfig(urlPath: String?, config: LovelaceConfig) = dashboardStore.saveConfig(urlPath, config)

    // ---------------------------------------------------------------- automations, scripts, scenes

    override suspend fun listConfigs(domain: String): List<ConfigItem> {
        val s = sys()
        val states = runtime.states.states.value
        return when (domain) {
            "automation" -> s.automations.instances.value.values.map { inst ->
                val st = states[inst.entityId]
                ConfigItem(
                    id = inst.id, entityId = inst.entityId,
                    name = inst.config?.alias ?: (inst.raw["alias"] as? JsonPrimitive)?.content ?: inst.id,
                    state = st?.state, source = inst.source.takeIf { it != "user" }, error = inst.error,
                    lastTriggered = (st?.attributes?.get("last_triggered") as? JsonPrimitive)?.takeIf { it.isString }?.content,
                )
            }
            "script" -> s.scripts.instances.value.values.map { inst ->
                ConfigItem(inst.id, inst.entityId, inst.config?.alias ?: inst.id, states[inst.entityId]?.state, null, inst.error)
            }
            "scene" -> s.scenes.configs().map { c ->
                val id = (c["id"] as? JsonPrimitive)?.content.orEmpty()
                ConfigItem(id, s.scenes.entityIdOf(id), (c["name"] as? JsonPrimitive)?.content ?: id)
            }
            else -> throw ConfigException("Unknown domain '$domain'")
        }.sortedBy { it.name.lowercase() }
    }

    override suspend fun getConfig(domain: String, id: String): JsonObject? = when (domain) {
        "automation" -> sys().automations.config(id)
        "script" -> sys().scripts.config(id)
        "scene" -> sys().scenes.config(id)
        else -> throw ConfigException("Unknown domain '$domain'")
    }

    override suspend fun saveConfig(domain: String, id: String, config: JsonObject) {
        when (domain) {
            "automation" -> {
                if (sys().automations.sourceOf(id).let { it != null && it != "user" }) throw ConfigException("This automation is read-only")
                sys().automations.save(id, config)
            }
            "script" -> sys().scripts.save(id, config)
            "scene" -> sys().scenes.save(id, config)
            else -> throw ConfigException("Unknown domain '$domain'")
        }
    }

    override suspend fun deleteConfig(domain: String, id: String) {
        when (domain) {
            "automation" -> sys().automations.delete(id)
            "script" -> sys().scripts.delete(id)
            "scene" -> sys().scenes.delete(id)
            else -> throw ConfigException("Unknown domain '$domain'")
        }
    }

    override suspend fun traces(domain: String, id: String): List<JsonObject> = sys().traces.list(domain, id).map { it.summary() }
    override suspend fun trace(domain: String, id: String, runId: String): JsonObject? = sys().traces.get(domain, id, runId)?.full()

    override suspend fun blueprints(domain: String): List<BlueprintInfo> = sys().blueprints.list(domain).map { bp ->
        BlueprintInfo(bp.path, bp.name, bp.domain, (bp.header["description"] as? JsonPrimitive)?.content, bp.inputs)
    }

    override suspend fun captureScene(entityIds: List<String>): JsonObject = sys().scenes.capture(entityIds)

    // ---------------------------------------------------------------- helpers

    override val helperTypes: List<String> get() = automation?.helpers?.types?.keys?.toList() ?: HubApi.HELPER_TYPES
    override suspend fun listHelpers(type: String): List<JsonObject> = sys().helpers.list(type)
    override suspend fun createHelper(type: String, data: JsonObject): JsonObject = sys().helpers.create(type, data)
    override suspend fun updateHelper(type: String, id: String, data: JsonObject): JsonObject = sys().helpers.update(type, id, data)
    override suspend fun deleteHelper(type: String, id: String) = sys().helpers.delete(type, id)
}

/** Blueprint inputs as given by `blueprint/list` (`metadata.input`, sections flattened). */
internal fun flattenBlueprintInputs(o: JsonObject?): Map<String, JsonObject> {
    val out = LinkedHashMap<String, JsonObject>()
    for ((k, v) in o ?: return out) {
        val spec = v as? JsonObject ?: JsonObject(emptyMap())
        val nested = spec["input"] as? JsonObject
        if (nested != null) out += flattenBlueprintInputs(nested) else out[k] = spec
    }
    return out
}

internal fun JsonElement?.strings(): List<String> = when (this) {
    is JsonArray -> mapNotNull { (it as? JsonPrimitive)?.content }
    is JsonPrimitive -> listOf(content)
    else -> emptyList()
}
