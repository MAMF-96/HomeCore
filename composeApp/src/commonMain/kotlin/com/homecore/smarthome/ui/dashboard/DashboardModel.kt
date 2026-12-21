package com.homecore.smarthome.ui.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.homecore.smarthome.dashboard.DashboardEditorState
import com.homecore.smarthome.dashboard.DashboardInfo
import com.homecore.smarthome.dashboard.DefaultDashboard
import com.homecore.smarthome.dashboard.EditorAction
import com.homecore.smarthome.dashboard.EditorDoc
import com.homecore.smarthome.dashboard.LovelaceConfig
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.history.Sample
import com.homecore.smarthome.hub.HubApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Dashboards screen state: the dashboards of the current hub, the shown config (saved, or generated from the entities
 * by area / domain when none was saved), the editor while in edit mode, and the in-memory numeric history the
 * sensor / history-graph cards draw.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DashboardModel(
    val hub: StateFlow<HubApi>,
    scope: CoroutineScope? = null,
) : ViewModel() {
    private val sc: CoroutineScope = scope ?: viewModelScope

    private val _dashboards = MutableStateFlow<List<DashboardInfo>>(emptyList())
    val dashboards: StateFlow<List<DashboardInfo>> = _dashboards.asStateFlow()
    /** url path of the shown dashboard; null = the default one. */
    private val _urlPath = MutableStateFlow<String?>(null)
    val urlPath: StateFlow<String?> = _urlPath.asStateFlow()
    private val _saved = MutableStateFlow<LovelaceConfig?>(null)
    /** The saved config of the shown dashboard (null = none saved: [generated] is shown). */
    val saved: StateFlow<LovelaceConfig?> = _saved.asStateFlow()
    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()
    /** The last load failed: the shown config is then the generated one, not the saved one, so it must not be edited. */
    private val _loadFailed = MutableStateFlow(false)
    val loadFailed: StateFlow<Boolean> = _loadFailed.asStateFlow()
    private val _admin = MutableStateFlow(true)
    val admin: StateFlow<Boolean> = _admin.asStateFlow()
    private val _areas = MutableStateFlow<Pair<Map<String, String>, Map<String, String>>>(emptyMap<String, String>() to emptyMap())
    private val _editor = MutableStateFlow<DashboardEditorState?>(null)
    /** Non-null in edit mode. */
    val editor: StateFlow<DashboardEditorState?> = _editor.asStateFlow()
    private val _selectedView = MutableStateFlow(0)
    val selectedView: StateFlow<Int> = _selectedView.asStateFlow()
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    val entities: StateFlow<Map<String, EntityState>> = hub.flatMapLatest { it.entities }
        .stateIn(sc, SharingStarted.Eagerly, hub.value.entities.value)

    /** Regenerated only when the set of entities (or areas) changes, so live state updates never rebuild the layout. */
    val generated: StateFlow<LovelaceConfig> = combine(
        entities.map { it.keys }.distinctUntilChanged(), _areas,
    ) { _, areas -> generate(areas) }.stateIn(sc, SharingStarted.Eagerly, generate(_areas.value))

    /** What view mode renders, with stable card keys. */
    val shown: StateFlow<EditorDoc> = combine(_saved, generated) { s, g -> DashboardEditorState.of(s ?: g).doc }
        .stateIn(sc, SharingStarted.Eagerly, DashboardEditorState.of(generated.value).doc)

    val history = HistoryBuffer()
    private var loadJob: Job? = null

    init {
        sc.launch { hub.collect { reload() } }
        // The hub came back (the server reconnected): load what could not be read while it was down.
        sc.launch {
            hub.flatMapLatest { it.connected }.distinctUntilChanged().drop(1).collect { if (it) reload() }
        }
        sc.launch { entities.collect { history.record(it) } }
    }

    private fun generate(areas: Pair<Map<String, String>, Map<String, String>>): LovelaceConfig =
        DefaultDashboard.generate(entities.value, areaOf = { areas.second[it] }, areaNames = areas.first)

    fun reload() {
        loadJob?.cancel()
        loadJob = sc.launch {
            _loading.value = true
            val api = hub.value
            runCatching {
                _admin.value = runCatching { api.isAdmin() }.getOrDefault(false)
                _areas.value = runCatching { api.areas() }.getOrDefault(_areas.value)
                _dashboards.value = api.dashboards()
                if (_urlPath.value != null && _dashboards.value.none { it.urlPath == _urlPath.value }) _urlPath.value = null
                _saved.value = api.dashboardConfig(_urlPath.value)
                _selectedView.update { it.coerceIn(0, (shown.value.views.size - 1).coerceAtLeast(0)) }
                _loadFailed.value = false
            }.onFailure { _saved.value = null; _loadFailed.value = true; say(it) }
            _loading.value = false
        }
    }

    fun selectDashboard(urlPath: String?) {
        if (_editor.value != null) return
        _urlPath.value = urlPath
        // The previous dashboard's config must not be shown or saved over the new one while this one loads.
        _saved.value = null
        _selectedView.value = 0
        reload()
    }

    fun selectView(index: Int) {
        _selectedView.value = index
        _editor.update { it?.reduce(EditorAction.SelectView(index)) }
    }

    // ------------------------------------------------------------------ edit mode

    /** Editing needs the config that was actually loaded: not while loading and not after a failed load. */
    private fun editable(): Boolean = !_loading.value && !_loadFailed.value

    fun startEditing() {
        if (!editable()) return
        _editor.value = DashboardEditorState.of(_saved.value ?: generated.value).reduce(EditorAction.SelectView(_selectedView.value))
    }

    fun dispatch(action: EditorAction) {
        _editor.update { it?.reduce(action) }
        if (action is EditorAction.SelectView) _selectedView.value = action.index
        _editor.value?.let { _selectedView.value = it.selectedView }
    }

    fun cancelEditing() { _editor.value = null }

    fun save(close: Boolean = true) {
        val ed = _editor.value ?: return
        if (!editable()) return
        val config = ed.config
        val savedDoc = ed.doc
        val path = _urlPath.value
        sc.launch {
            runCatching { hub.value.saveDashboardConfig(path, config) }
                .onSuccess {
                    if (_urlPath.value == path) _saved.value = config
                    // Edits made while the save was in flight stay dirty: only [savedDoc] is marked clean.
                    _editor.update { cur -> if (close) null else cur?.reduce(EditorAction.MarkSaved(savedDoc)) }
                }
                .onFailure(::say)
        }
    }

    // ------------------------------------------------------------------ dashboards

    fun createDashboard(urlPath: String, title: String, icon: String?, personal: Boolean) {
        sc.launch {
            runCatching { hub.value.createDashboard(urlPath, title, icon, personal) }
                .onSuccess { _urlPath.value = it.urlPath; reload() }
                .onFailure(::say)
        }
    }

    fun deleteDashboard(info: DashboardInfo) {
        sc.launch {
            runCatching { hub.value.deleteDashboard(info.id) }
                .onSuccess { if (_urlPath.value == info.urlPath) _urlPath.value = null; reload() }
                .onFailure(::say)
        }
    }

    // ------------------------------------------------------------------ card actions

    fun callService(domain: String, service: String, data: JsonObject) {
        sc.launch { runCatching { hub.value.callService(domain, service, data) }.onFailure(::say) }
    }

    fun toggle(entityId: String) {
        val domain = entityId.substringBefore('.')
        val (d, s) = when (domain) {
            "scene" -> "scene" to "turn_on"
            "script" -> "script" to "turn_on"
            "button", "input_button" -> domain to "press"
            "lock" -> "lock" to if (entities.value[entityId]?.state == "locked") "unlock" else "lock"
            "cover" -> "cover" to "toggle"
            "automation" -> "automation" to "toggle"
            else -> (if (domain in TOGGLE_DOMAINS) domain else "homeassistant") to "toggle"
        }
        callService(d, s, JsonObject(mapOf("entity_id" to JsonPrimitive(entityId))))
    }

    private fun say(e: Throwable) { _messages.tryEmit(e.message ?: e::class.simpleName ?: "Error") }

    companion object {
        val TOGGLE_DOMAINS = setOf("light", "switch", "fan", "input_boolean", "media_player", "climate", "humidifier", "siren", "valve")
    }
}

/** Recent numeric states per entity (for sensor / history-graph cards), capped per entity. */
class HistoryBuffer(private val max: Int = 240) {
    private val _samples = MutableStateFlow<Map<String, List<Sample>>>(emptyMap())
    val samples: StateFlow<Map<String, List<Sample>>> = _samples.asStateFlow()
    private val last = HashMap<String, EntityState>()

    fun record(states: Map<String, EntityState>) {
        var changed: MutableMap<String, List<Sample>>? = null
        for ((id, st) in states) {
            if (last[id] === st) continue
            last[id] = st
            val v = st.state.toFloatOrNull() ?: continue
            val map = changed ?: _samples.value.toMutableMap().also { changed = it }
            val list = map[id].orEmpty()
            map[id] = (list + Sample(st.lastUpdated.toEpochMilliseconds(), v)).takeLast(max)
        }
        changed?.let { _samples.value = it }
    }
}
