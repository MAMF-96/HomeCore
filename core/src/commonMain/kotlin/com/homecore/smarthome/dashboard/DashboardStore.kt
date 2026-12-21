package com.homecore.smarthome.dashboard

import com.homecore.smarthome.automation.JsonDocStore
import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject

/**
 * A dashboard entry (HA `lovelace/dashboards/list`). The default dashboard has no entry: its config is stored under
 * [DashboardStore.DEFAULT_URL_PATH]. [userId] is a HomeCore extension: a personal dashboard, listed only for that user.
 */
@Serializable
data class DashboardInfo(
    val id: String,
    @SerialName("url_path") val urlPath: String,
    val title: String,
    val icon: String? = null,
    @SerialName("show_in_sidebar") val showInSidebar: Boolean = true,
    @SerialName("require_admin") val requireAdmin: Boolean = false,
    val mode: String = "storage",
    @SerialName("user_id") val userId: String? = null,
)

/**
 * Dashboards and their configs, persisted through a [KeyValueStore] (`core.lovelace.dashboards`, and
 * `core.lovelace.config.<url_path>` per dashboard; the default one is `core.lovelace.config.lovelace`). Used by the
 * server (the `lovelace` WebSocket commands) and by the app's local hub.
 */
class DashboardStore(store: KeyValueStore?, onWarning: (String) -> Unit = {}) {
    private val docs = JsonDocStore(store, onWarning)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _dashboards = MutableStateFlow(
        docs.readList(KEY_LIST).mapNotNull { runCatching { json.decodeFromJsonElement(DashboardInfo.serializer(), it) }.getOrNull() }
    )
    val dashboards: StateFlow<List<DashboardInfo>> = _dashboards.asStateFlow()

    private val _revision = MutableStateFlow(0L)
    /** Bumped on every change (list or any config), for observers that reload. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun list(): List<DashboardInfo> = _dashboards.value

    /** Dashboards a user may see: shared ones (admin-only ones for admins) and their own personal ones. */
    fun visibleTo(userId: String?, isAdmin: Boolean): List<DashboardInfo> = _dashboards.value.filter { d ->
        (d.userId == null || d.userId == userId) && (!d.requireAdmin || isAdmin)
    }

    fun get(urlPath: String): DashboardInfo? = _dashboards.value.firstOrNull { it.urlPath == urlPath }

    fun byId(id: String): DashboardInfo? = _dashboards.value.firstOrNull { it.id == id }

    fun create(
        urlPath: String,
        title: String,
        icon: String? = null,
        showInSidebar: Boolean = true,
        requireAdmin: Boolean = false,
        userId: String? = null,
    ): DashboardInfo {
        checkUrlPath(urlPath)
        if (title.isBlank() || title.length > 100) throw DashboardException("title is required (at most 100 characters)")
        val info = DashboardInfo(
            id = urlPath.replace('-', '_'), urlPath = urlPath, title = title.trim(), icon = icon?.takeIf { it.isNotBlank() },
            showInSidebar = showInSidebar, requireAdmin = requireAdmin, userId = userId,
        )
        var clash = false
        _dashboards.update { list ->
            if (list.any { it.urlPath == urlPath || it.id == info.id }) { clash = true; list } else list + info
        }
        if (clash) throw DashboardException("A dashboard with url_path '$urlPath' already exists")
        if (_dashboards.value.size > MAX_DASHBOARDS) {
            _dashboards.update { it - info }
            throw DashboardException("At most $MAX_DASHBOARDS dashboards")
        }
        persistList()
        return info
    }

    /** Updates title, icon, show_in_sidebar and require_admin of dashboard [id] from [patch] (absent keys stay). */
    fun update(id: String, patch: JsonObject): DashboardInfo {
        var result: DashboardInfo? = null
        _dashboards.update { list ->
            list.map { d ->
                if (d.id != id) d else d.copy(
                    title = patch.text("title")?.also { if (it.isBlank() || it.length > 100) throw DashboardException("Invalid title") }?.trim() ?: d.title,
                    icon = if ("icon" in patch) patch.text("icon")?.takeIf { it.isNotBlank() } else d.icon,
                    showInSidebar = patch.flag("show_in_sidebar") ?: d.showInSidebar,
                    requireAdmin = patch.flag("require_admin") ?: d.requireAdmin,
                ).also { result = it }
            }
        }
        val r = result ?: throw DashboardException("Dashboard '$id' not found")
        persistList()
        return r
    }

    fun delete(id: String) {
        val d = byId(id) ?: throw DashboardException("Dashboard '$id' not found")
        _dashboards.update { list -> list.filterNot { it.id == id } }
        persistList()
        docs.writeObject(configKey(d.urlPath), JsonObject(emptyMap()))
    }

    /** The saved config of [urlPath] (null = the default dashboard), or null when none was saved. */
    fun config(urlPath: String?): LovelaceConfig? {
        val key = configKey(urlPath ?: DEFAULT_URL_PATH)
        val data = docs.readObject(key) ?: return null
        val cfg = data["config"] as? JsonObject ?: return null
        return runCatching { Lovelace.parse(cfg).config }.getOrNull()
    }

    /** Raw saved JSON of [urlPath] (null = default), untouched. */
    fun rawConfig(urlPath: String?): JsonObject? =
        docs.readObject(configKey(urlPath ?: DEFAULT_URL_PATH))?.get("config") as? JsonObject

    fun saveConfig(urlPath: String?, config: LovelaceConfig) {
        val path = urlPath ?: DEFAULT_URL_PATH
        if (path != DEFAULT_URL_PATH && get(path) == null) throw DashboardException("Dashboard '$path' not found")
        val encoded = config.toJson()
        if (json.encodeToString(JsonElement.serializer(), encoded).length > MAX_CONFIG_CHARS) throw DashboardException("Dashboard config is too large")
        docs.writeObject(configKey(path), JsonObject(mapOf("config" to encoded)))
        _revision.update { it + 1 }
    }

    fun deleteConfig(urlPath: String?) {
        docs.writeObject(configKey(urlPath ?: DEFAULT_URL_PATH), JsonObject(emptyMap()))
        _revision.update { it + 1 }
    }

    private fun persistList() {
        docs.writeList(KEY_LIST, _dashboards.value.map { json.encodeToJsonElement(DashboardInfo.serializer(), it).jsonObject })
        _revision.update { it + 1 }
    }

    private fun configKey(urlPath: String) = "$KEY_CONFIG_PREFIX$urlPath"

    private fun JsonObject.text(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString && it !is JsonNull }?.content
    private fun JsonObject.flag(k: String): Boolean? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    companion object {
        const val DEFAULT_URL_PATH = "lovelace"
        const val KEY_LIST = "core.lovelace.dashboards"
        const val KEY_CONFIG_PREFIX = "core.lovelace.config."
        const val MAX_DASHBOARDS = 100
        const val MAX_CONFIG_CHARS = 1_000_000
        private val URL_PATH = Regex("^[a-z0-9]+(?:[-_][a-z0-9]+)*$")
        private val RESERVED = setOf(DEFAULT_URL_PATH, "api", "auth", "config", "developer-tools", "profile", "map", "logbook", "history", "energy")

        /** HA's rule: lower-case letters, digits and dashes (we also allow `_`), with at least one dash; not a reserved panel. */
        fun checkUrlPath(urlPath: String) {
            if (urlPath.length > 64 || !URL_PATH.matches(urlPath)) throw DashboardException("url_path must be lower-case letters, digits and dashes")
            if ('-' !in urlPath) throw DashboardException("url_path must contain a dash (e.g. 'dashboard-kitchen')")
            if (urlPath in RESERVED) throw DashboardException("url_path '$urlPath' is reserved")
        }
    }
}
