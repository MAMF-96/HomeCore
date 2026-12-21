package com.homecore.smarthome.hub

import com.homecore.smarthome.dashboard.DashboardInfo
import com.homecore.smarthome.dashboard.LovelaceConfig
import com.homecore.smarthome.entity.EntityState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** One automation / script / scene in a list. */
data class ConfigItem(
    val id: String,
    val entityId: String?,
    val name: String,
    val state: String? = null,
    /** `legacy` for the app's own rules (read-only), null for configs edited here. */
    val source: String? = null,
    val error: String? = null,
    val lastTriggered: String? = null,
) {
    val readOnly: Boolean get() = source != null && source != "user"
}

/** An event seen on the bus (Developer Tools → Events). */
data class HubEvent(val type: String, val data: JsonObject, val timeFired: String)

/**
 * A rendered template and what it reads: a change of [entities] or of a state in [domains] may change the text.
 * [allStates] / [usesNow] mean any change may (the template reads every state, or the clock).
 */
data class TemplateRender(
    val text: String,
    val entities: Set<String>,
    val domains: Set<String>,
    val allStates: Boolean,
    val usesNow: Boolean,
) {
    /** True when a change of [entityId] may change the rendered text. */
    fun dependsOn(entityId: String): Boolean = allStates || usesNow || entityId in entities || entityId.substringBefore('.') in domains
}

/** A blueprint: path, name, domain and its input specs (HA selectors). */
data class BlueprintInfo(val path: String, val name: String, val domain: String, val description: String?, val inputs: Map<String, JsonObject>)

/**
 * What the dashboard, automation, helper and developer-tools screens need from a hub, whichever it is: the app's
 * embedded entity layer ([LocalHubApi]) or a HomeCore server over its WebSocket API ([ServerHubApi]).
 * Failures surface as exceptions with a user-readable message.
 */
interface HubApi {
    /** `local` or `server`. */
    val kind: String
    val entities: StateFlow<Map<String, EntityState>>
    /** True when the signed-in user may change configuration (always true locally). */
    suspend fun isAdmin(): Boolean
    /** Whether the hub can be used right now; screens reload their data when it turns true again. Always true locally. */
    val connected: Flow<Boolean> get() = kotlinx.coroutines.flow.flowOf(true)

    /**
     * A raw hub command by its WebSocket type (`config/area_registry/update`, `backup/list`, `logbook/get_events`, …).
     * The embedded hub implements the registry, zone and person commands; the others need a HomeCore server and fail
     * with a [com.homecore.smarthome.model.CommandFailedException] saying so.
     */
    suspend fun command(type: String, body: JsonObject = JsonObject(emptyMap())): JsonElement

    /** A subscribing server command (`logbook/subscribe`, ...): the pushed events. Empty on a hub that has no server. */
    fun subscribe(type: String, body: JsonObject = JsonObject(emptyMap())): Flow<JsonObject> = kotlinx.coroutines.flow.emptyFlow()

    // ---------------------------------------------------------------- core
    suspend fun services(): Map<String, Set<String>>
    suspend fun callService(domain: String, service: String, data: JsonObject = JsonObject(emptyMap()), returnResponse: Boolean = false): JsonElement?
    /** Developer Tools: overrides an entity's state in the state machine (until its integration updates it). */
    suspend fun setState(entityId: String, state: String, attributes: JsonObject)
    suspend fun fireEvent(type: String, data: JsonObject)
    /** Live events ([type] null = all), as long as the flow is collected. */
    fun events(type: String?): Flow<HubEvent>
    suspend fun renderTemplate(template: String, variables: JsonObject = JsonObject(emptyMap())): String
    /** [renderTemplate] plus what the template reads, so a card can re-render only when that changes. */
    suspend fun renderTemplateWithListeners(template: String): TemplateRender =
        TemplateRender(renderTemplate(template), emptySet(), emptySet(), allStates = true, usesNow = true)
    /** Area id → name, and entity id → area id (entity's own, else its device's). */
    suspend fun areas(): Pair<Map<String, String>, Map<String, String>>

    // ---------------------------------------------------------------- dashboards
    suspend fun dashboards(): List<DashboardInfo>
    suspend fun createDashboard(urlPath: String, title: String, icon: String?, personal: Boolean): DashboardInfo
    suspend fun updateDashboard(id: String, patch: JsonObject): DashboardInfo
    suspend fun deleteDashboard(id: String)
    /** Saved config of [urlPath] (null = default dashboard); null when none was saved. */
    suspend fun dashboardConfig(urlPath: String?): LovelaceConfig?
    suspend fun saveDashboardConfig(urlPath: String?, config: LovelaceConfig)

    // ---------------------------------------------------------------- automations, scripts, scenes
    /** [domain] is `automation`, `script` or `scene`. */
    suspend fun listConfigs(domain: String): List<ConfigItem>
    suspend fun getConfig(domain: String, id: String): JsonObject?
    suspend fun saveConfig(domain: String, id: String, config: JsonObject)
    suspend fun deleteConfig(domain: String, id: String)
    suspend fun traces(domain: String, id: String): List<JsonObject>
    suspend fun trace(domain: String, id: String, runId: String): JsonObject?
    suspend fun blueprints(domain: String): List<BlueprintInfo>
    suspend fun captureScene(entityIds: List<String>): JsonObject

    // ---------------------------------------------------------------- helpers
    val helperTypes: List<String>
    suspend fun listHelpers(type: String): List<JsonObject>
    suspend fun createHelper(type: String, data: JsonObject): JsonObject
    suspend fun updateHelper(type: String, id: String, data: JsonObject): JsonObject
    suspend fun deleteHelper(type: String, id: String)

    companion object {
        val HELPER_TYPES = listOf(
            "input_boolean", "input_number", "input_select", "input_text", "input_datetime", "input_button",
            "counter", "timer", "schedule", "template", "utility_meter", "derivative", "min_max", "threshold",
        )
    }
}
