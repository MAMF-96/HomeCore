package com.homecore.smarthome.ui.automation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.homecore.smarthome.automation.editor.Block
import com.homecore.smarthome.automation.editor.BlockEditorState
import com.homecore.smarthome.automation.editor.BlockParser
import com.homecore.smarthome.hub.BlueprintInfo
import com.homecore.smarthome.hub.ConfigItem
import com.homecore.smarthome.hub.HubApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What the automation / script / scene editor is editing. */
sealed interface ConfigEditor {
    val domain: String
    val id: String
    val isNew: Boolean

    /** Block editor for automations and scripts. */
    data class Blocks(
        override val domain: String, override val id: String, override val isNew: Boolean,
        val parser: BlockParser, val state: BlockEditorState,
    ) : ConfigEditor

    /** An automation / script made from a blueprint: its `use_blueprint` inputs. */
    data class FromBlueprint(
        override val domain: String, override val id: String, override val isNew: Boolean,
        val config: JsonObject, val blueprint: BlueprintInfo?,
    ) : ConfigEditor

    data class Scene(
        override val domain: String, override val id: String, override val isNew: Boolean,
        val config: JsonObject,
    ) : ConfigEditor
}

/**
 * Automations, scripts and scenes of the current hub: lists, enable / run, the editors, traces and blueprints.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutomationsModel(val hub: StateFlow<HubApi>, scope: CoroutineScope? = null) : ViewModel() {
    private val sc = scope ?: viewModelScope
    private val _admin = MutableStateFlow(true)
    /** False when the signed-in user may only read (a non-admin on a server): the edit affordances are then hidden. */
    val admin: StateFlow<Boolean> = _admin.asStateFlow()
    private var refreshJob: Job? = null
    private val _domain = MutableStateFlow("automation")
    val domain: StateFlow<String> = _domain.asStateFlow()
    private val _items = MutableStateFlow<List<ConfigItem>>(emptyList())
    val items: StateFlow<List<ConfigItem>> = _items.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    /** Why the list could not be loaded (e.g. no automation engine on this hub). */
    val error: StateFlow<String?> = _error.asStateFlow()
    private val _editor = MutableStateFlow<ConfigEditor?>(null)
    val editor: StateFlow<ConfigEditor?> = _editor.asStateFlow()
    private val _blueprints = MutableStateFlow<List<BlueprintInfo>>(emptyList())
    val blueprints: StateFlow<List<BlueprintInfo>> = _blueprints.asStateFlow()
    private val _services = MutableStateFlow<List<String>>(emptyList())
    val services: StateFlow<List<String>> = _services.asStateFlow()
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init {
        sc.launch { hub.collect { refresh() } }
        // The hub came back (the server reconnected): load the lists that could not be read while it was down.
        sc.launch { hub.flatMapLatest { it.connected }.distinctUntilChanged().drop(1).collect { if (it) refresh() } }
    }

    fun selectDomain(d: String) { _domain.value = d; _editor.value = null; refresh() }

    /** Reloads the list (a newer call cancels one still running, so a slow answer never overwrites a newer one). */
    fun refresh() {
        refreshJob?.cancel()
        refreshJob = sc.launch {
            val api = hub.value
            _admin.value = runCatching { api.isAdmin() }.getOrDefault(false)
            runCatching { api.listConfigs(_domain.value) }
                .onSuccess { _items.value = it; _error.value = null }
                .onFailure { _items.value = emptyList(); _error.value = it.message }
            if (_services.value.isEmpty()) runCatching { api.services() }.onSuccess { m ->
                _services.value = m.flatMap { (d, s) -> s.map { "$d.$it" } }.sorted()
            }
        }
    }

    fun loadBlueprints() {
        sc.launch { runCatching { hub.value.blueprints(_domain.value) }.onSuccess { _blueprints.value = it }.onFailure(::say) }
    }

    // ------------------------------------------------------------------ list actions

    fun setEnabled(item: ConfigItem, on: Boolean) = call("automation", if (on) "turn_on" else "turn_off", item.entityId)

    fun run(item: ConfigItem) = when (_domain.value) {
        "automation" -> call("automation", "trigger", item.entityId, JsonObject(mapOf("skip_condition" to JsonPrimitive(true))))
        "script" -> call("script", "turn_on", item.entityId)
        else -> call("scene", "turn_on", item.entityId)
    }

    private fun call(domain: String, service: String, entityId: String?, extra: JsonObject = JsonObject(emptyMap())) {
        entityId ?: return
        sc.launch {
            runCatching { hub.value.callService(domain, service, JsonObject(extra + ("entity_id" to JsonPrimitive(entityId)))) }
                .onSuccess { refresh() }.onFailure(::say)
        }
    }

    fun delete(item: ConfigItem) {
        sc.launch { runCatching { hub.value.deleteConfig(_domain.value, item.id) }.onSuccess { refresh() }.onFailure(::say) }
    }

    // ------------------------------------------------------------------ editors

    fun open(item: ConfigItem) {
        val d = _domain.value
        sc.launch {
            runCatching { hub.value.getConfig(d, item.id) }
                .onSuccess { c -> if (c == null) say(IllegalStateException("${item.name}: not found")) else _editor.value = editorFor(d, item.id, c, isNew = false) }
                .onFailure(::say)
        }
    }

    /** A free id for a new item: the base id, or the base with `_2`, `_3`, … when the domain already has it. */
    private fun freeId(domain: String, name: String): String = uniqueId(newId(domain, name), _items.value.map { it.id }.toSet())

    fun newItem(name: String) {
        val d = _domain.value
        val id = freeId(d, name)
        val c = when (d) {
            "automation" -> obj("alias" to JsonPrimitive(name), "description" to JsonPrimitive(""), "triggers" to JsonArray(emptyList()), "conditions" to JsonArray(emptyList()), "actions" to JsonArray(emptyList()), "mode" to JsonPrimitive("single"))
            "script" -> obj("alias" to JsonPrimitive(name), "sequence" to JsonArray(emptyList()), "mode" to JsonPrimitive("single"))
            else -> obj("name" to JsonPrimitive(name), "entities" to JsonObject(emptyMap()))
        }
        _editor.value = editorFor(d, id, c, isNew = true)
    }

    /** Opens an automation drafted elsewhere (Assist, suggestions) as a new, unsaved automation. */
    fun openDraft(config: JsonObject) {
        _domain.value = "automation"
        val name = (config["alias"] as? JsonPrimitive)?.content ?: "Automation"
        _editor.value = editorFor("automation", freeId("automation", name), config, isNew = true)
    }

    fun newFromBlueprint(bp: BlueprintInfo, name: String) {
        val d = _domain.value
        val c = obj("alias" to JsonPrimitive(name), "use_blueprint" to obj("path" to JsonPrimitive(bp.path), "input" to JsonObject(emptyMap())))
        _editor.value = ConfigEditor.FromBlueprint(d, freeId(d, name), true, c, bp)
    }

    private fun editorFor(domain: String, id: String, c: JsonObject, isNew: Boolean): ConfigEditor = when {
        domain == "scene" -> ConfigEditor.Scene(domain, id, isNew, c)
        c["use_blueprint"] is JsonObject -> {
            val path = ((c["use_blueprint"] as JsonObject)["path"] as? JsonPrimitive)?.content
            if (_blueprints.value.isEmpty()) loadBlueprints()
            ConfigEditor.FromBlueprint(domain, id, isNew, c, _blueprints.value.firstOrNull { it.path == path })
        }
        else -> {
            val parser = BlockParser()
            val root = if (domain == "script") parser.script(c) else parser.automation(c)
            ConfigEditor.Blocks(domain, id, isNew, parser, BlockEditorState(root))
        }
    }

    /** Applies one undoable edit to the block editor. */
    fun edit(f: (Block) -> Block) = _editor.update { e -> if (e is ConfigEditor.Blocks) e.copy(state = e.state.edit(f)) else e }
    fun undo() = _editor.update { e -> if (e is ConfigEditor.Blocks) e.copy(state = e.state.undo()) else e }
    fun redo() = _editor.update { e -> if (e is ConfigEditor.Blocks) e.copy(state = e.state.redo()) else e }
    fun replaceConfig(c: JsonObject) = _editor.update { e ->
        when (e) {
            is ConfigEditor.Blocks -> e.copy(state = e.state.edit { r -> (if (e.domain == "script") e.parser.script(c) else e.parser.automation(c)).copy(id = r.id) })
            is ConfigEditor.FromBlueprint -> e.copy(config = c)
            is ConfigEditor.Scene -> e.copy(config = c)
            null -> null
        }
    }

    fun close() { _editor.value = null }

    fun configOf(e: ConfigEditor): JsonObject = when (e) {
        is ConfigEditor.Blocks -> e.state.root.toJson() as JsonObject
        is ConfigEditor.FromBlueprint -> e.config
        is ConfigEditor.Scene -> e.config
    }

    fun save(close: Boolean = true) {
        val e = _editor.value ?: return
        val config = configOf(e)
        val savedRoot = (e as? ConfigEditor.Blocks)?.state?.root
        sc.launch {
            runCatching { hub.value.saveConfig(e.domain, e.id, config) }
                .onSuccess {
                    // Update the editor that is open now (edits made during the save are kept); only what was saved is clean.
                    _editor.update { cur ->
                        when {
                            cur == null || cur.domain != e.domain || cur.id != e.id -> cur
                            close -> null
                            cur is ConfigEditor.Blocks -> cur.copy(isNew = false, state = cur.state.markSaved(savedRoot ?: cur.state.root))
                            cur is ConfigEditor.FromBlueprint -> cur.copy(isNew = false)
                            cur is ConfigEditor.Scene -> cur.copy(isNew = false)
                            else -> cur
                        }
                    }
                    refresh()
                }
                .onFailure(::say)
        }
    }

    /** Scene editor: replaces the scene's entities with their current states. */
    fun captureScene(entityIds: List<String>) {
        val e = _editor.value as? ConfigEditor.Scene ?: return
        sc.launch {
            runCatching { hub.value.captureScene(entityIds) }
                .onSuccess { ents -> _editor.update { (it as? ConfigEditor.Scene)?.copy(config = JsonObject(e.config + ("entities" to ents))) ?: it } }
                .onFailure(::say)
        }
    }

    // ------------------------------------------------------------------ traces

    suspend fun traces(item: ConfigItem): List<JsonObject> = runCatching { hub.value.traces(_domain.value, item.id) }.onFailure(::say).getOrDefault(emptyList())
    suspend fun trace(item: ConfigItem, runId: String): JsonObject? = runCatching { hub.value.trace(_domain.value, item.id, runId) }.onFailure(::say).getOrNull()

    private fun say(e: Throwable) { _messages.tryEmit(e.message ?: e::class.simpleName ?: "Error") }

    companion object {
        private fun obj(vararg p: Pair<String, kotlinx.serialization.json.JsonElement>) = JsonObject(mapOf(*p))

        /** [base] when it is free, else `base_2`, `base_3`, … (the first one not in [taken]). */
        fun uniqueId(base: String, taken: Set<String>): String {
            if (base !in taken) return base
            var n = 2
            while ("${base}_$n" in taken) n++
            return "${base}_$n"
        }

        /** Automations get a time-based id (as HA's editor); scripts and scenes a slug of the name. */
        fun newId(domain: String, name: String): String {
            val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
            if (domain == "automation") return now.toString()
            val slug = name.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '_' }.joinToString("").trim('_').replace(Regex("_+"), "_")
            return slug.ifEmpty { "${domain}_$now" }
        }
    }
}
