package com.homecore.smarthome.ui.automation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.automation.editor.BlockKind
import com.homecore.smarthome.automation.editor.BlockTree
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.hub.BlueprintInfo
import com.homecore.smarthome.hub.ConfigItem
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.IconTile
import com.homecore.smarthome.ui.components.PageHeader
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.components.Switch
import com.homecore.smarthome.ui.dashboard.name
import com.homecore.smarthome.ui.dashboard.s
import com.homecore.smarthome.ui.editor.EditorDialog
import com.homecore.smarthome.ui.editor.EntityPickerDialog
import com.homecore.smarthome.ui.editor.SelectField
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.editor.YamlField
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.field
import com.homecore.smarthome.ui.strings.p3
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Automations, scripts and scenes of the current hub (HA-style, engine-backed), with their visual editors. */
@Composable
fun AutomationsScreen(model: AutomationsModel, entities: Map<String, EntityState>, expanded: Boolean, onMessage: (String) -> Unit = {}) {
    val p3 = LocalStrings.current.p3
    val domain by model.domain.collectAsState()
    val items by model.items.collectAsState()
    val error by model.error.collectAsState()
    val editor by model.editor.collectAsState()
    /** Non-admins on a server only read: the edit affordances are hidden (the server refuses the writes anyway). */
    val admin by model.admin.collectAsState()
    LaunchedEffect(model) { model.messages.collect(onMessage) }
    val draft by com.homecore.smarthome.ui.assist.AutomationDrafts.pending.collectAsState()
    LaunchedEffect(draft) { draft?.let { model.openDraft(it); com.homecore.smarthome.ui.assist.AutomationDrafts.pending.value = null } }
    val pad = if (expanded) 28.dp else 16.dp

    editor?.let { e ->
        Box(Modifier.fillMaxSize().padding(horizontal = pad)) { ConfigEditorView(model, e, entities, expanded) }
        return
    }

    var newDialog by remember { mutableStateOf(false) }
    var blueprintDialog by remember { mutableStateOf(false) }
    var traces by remember { mutableStateOf<ConfigItem?>(null) }
    Column(Modifier.fillMaxSize().padding(horizontal = pad)) {
        PageHeader(p3.automationsTitle, modifier = Modifier.padding(top = if (expanded) 24.dp else 12.dp)) {
            if (admin && domain != "scene") PillButton(p3.fromBlueprint, { model.loadBlueprints(); blueprintDialog = true }, icon = Lucide.FileCode2, style = PillStyle.Outline)
            if (admin) PillButton(when (domain) { "automation" -> p3.newAutomation; "script" -> p3.newScript; else -> p3.newScene }, { newDialog = true }, icon = Lucide.Plus, modifier = Modifier.testTag("new-config"))
        }
        SegmentedTabs(listOf("automation", "script", "scene"), domain, model::selectDomain, {
            when (it) { "automation" -> p3.automationsTitle; "script" -> p3.scripts; else -> p3.scenesTitle }
        }, modifier = Modifier.padding(vertical = 8.dp), icon = { when (it) { "automation" -> Lucide.Workflow; "script" -> Lucide.ScrollText; else -> Lucide.Sparkles } })
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(8.dp)) }
        if (error == null && items.isEmpty()) Text(p3.nothingHere, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items, key = { it.id }) { item -> ConfigRow(model, domain, item, admin = admin, onTraces = { traces = item }) }
        }
    }
    if (newDialog) NameDialog(p3.create, { newDialog = false }) { newDialog = false; model.newItem(it) }
    if (blueprintDialog) BlueprintPicker(model, { blueprintDialog = false }) { bp, name -> blueprintDialog = false; model.newFromBlueprint(bp, name) }
    traces?.let { TraceDialog(model, it) { traces = null } }
}

@Composable
private fun ConfigRow(model: AutomationsModel, domain: String, item: ConfigItem, admin: Boolean, onTraces: () -> Unit) {
    val p3 = LocalStrings.current.p3
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(when (domain) { "automation" -> Lucide.Workflow; "script" -> Lucide.ScrollText; else -> Lucide.Sparkles }, if (item.error != null) HomeColors.Coral else HomeColors.Cyan, size = 40.dp, active = item.state != "off")
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, enabled = !item.readOnly && admin) { model.open(item) }) {
                Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    item.error ?: listOfNotNull(item.entityId, item.lastTriggered?.let { "${p3.lastTriggered}: ${it.take(19).replace('T', ' ')}" }, if (item.readOnly) p3.readOnly else null).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = if (item.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            if (domain == "automation" && item.entityId != null) Switch(item.state == "on", { model.setEnabled(item, it) }, enabled = item.state != "unavailable")
            IconButton({ model.run(item) }, enabled = item.entityId != null) { Icon(Lucide.Play, p3.run) }
            if (domain != "scene") IconButton(onTraces) { Icon(Lucide.History, p3.traces) }
            if (!item.readOnly && admin) {
                IconButton({ model.open(item) }) { Icon(Lucide.Pencil, p3.edit) }
                IconButton({ model.delete(item) }) { Icon(Lucide.Trash2, p3.delete, tint = HomeColors.Coral) }
            }
        }
    }
}

@Composable
private fun NameDialog(title: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    val p3 = LocalStrings.current.p3
    var name by remember { mutableStateOf("") }
    EditorDialog(title, onDismiss, footer = {
        PillButton(p3.cancel, onDismiss, style = PillStyle.Ghost)
        PillButton(p3.create, { onOk(name.trim()) }, enabled = name.isNotBlank(), modifier = Modifier.testTag("name-ok"))
    }) { TextFieldRow(p3.alias, name, Modifier.fillMaxWidth().testTag("name-field")) { name = it } }
}

// ---------------------------------------------------------------------- editor

@Composable
private fun ConfigEditorView(model: AutomationsModel, e: ConfigEditor, entities: Map<String, EntityState>, expanded: Boolean) {
    val p3 = LocalStrings.current.p3
    val services by model.services.collectAsState()
    var yaml by remember(e.domain, e.id) { mutableStateOf(false) }
    var yamlKey by remember { mutableIntStateOf(0) }
    val config = model.configOf(e)
    val title = config.s("alias") ?: config.s("name") ?: e.id
    val dirty = when (e) { is ConfigEditor.Blocks -> e.state.dirty || e.isNew; else -> true }
    Column(Modifier.fillMaxSize()) {
        PageHeader(title, subtitle = "${e.domain} · ${e.id}", modifier = Modifier.padding(top = if (expanded) 24.dp else 12.dp)) {
            IconButton(model::close) { Icon(Lucide.ArrowLeft, p3.close) }
            if (e is ConfigEditor.Blocks) {
                IconButton({ model.undo(); yamlKey++ }, enabled = e.state.canUndo) { Icon(Lucide.Undo2, p3.undo) }
                IconButton({ model.redo(); yamlKey++ }, enabled = e.state.canRedo) { Icon(Lucide.Redo2, p3.redo) }
            }
            PillButton(if (yaml) p3.visual else p3.yaml, { yaml = !yaml; yamlKey++ }, icon = Lucide.Braces, style = PillStyle.Outline, modifier = Modifier.testTag("yaml-toggle"))
            PillButton(p3.save, { model.save() }, icon = Lucide.Save, enabled = dirty, modifier = Modifier.testTag("config-save"))
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (yaml) {
                YamlField(p3.yaml, config, Modifier.fillMaxWidth(), minLines = 18, resetKey = yamlKey) { v -> (v as? JsonObject)?.let(model::replaceConfig) }
            } else when (e) {
                is ConfigEditor.Blocks -> {
                    val ctx = BlockEditContext(e.parser, entities, services, readOnly = false, edit = model::edit)
                    val root = e.state.root
                    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 12.dp) {
                        Column {
                            fun set(k: String, v: JsonElement?) = model.edit { r -> BlockTree.setField(r, k, v) }
                            TextFieldRow(p3.alias, root.fields.s("alias").orEmpty(), Modifier.fillMaxWidth().testTag("alias")) { set("alias", JsonPrimitive(it)) }
                            TextFieldRow(p3.description, root.fields.s("description").orEmpty(), multiline = true) { set("description", it.ifEmpty { null }?.let(::JsonPrimitive)) }
                            SelectField(p3.mode, listOf("single", "restart", "queued", "parallel"), root.fields.s("mode") ?: "single", { it }) { set("mode", JsonPrimitive(it)) }
                        }
                    }
                    root.slots.forEach { slot -> SlotEditor(root, slot, ctx) }
                }
                is ConfigEditor.FromBlueprint -> BlueprintInputsForm(model, e, entities)
                is ConfigEditor.Scene -> SceneEditor(model, e, entities)
            }
        }
    }
}

@Composable
private fun BlueprintInputsForm(model: AutomationsModel, e: ConfigEditor.FromBlueprint, entities: Map<String, EntityState>) {
    val p3 = LocalStrings.current.p3
    val use = e.config["use_blueprint"] as? JsonObject ?: JsonObject(emptyMap())
    val input = use["input"] as? JsonObject ?: JsonObject(emptyMap())
    fun setInput(k: String, v: JsonElement?) {
        val ni = if (v == null) JsonObject(input - k) else JsonObject(input + (k to v))
        model.replaceConfig(JsonObject(e.config + ("use_blueprint" to JsonObject(use + ("input" to ni)))))
    }
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 12.dp) {
        Column {
            TextFieldRow(p3.alias, e.config.s("alias").orEmpty()) { model.replaceConfig(JsonObject(e.config + ("alias" to JsonPrimitive(it)))) }
            Text("${e.blueprint?.name ?: use.s("path")}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 10.dp))
            e.blueprint?.description?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Text(p3.inputs, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 10.dp))
            val specs = e.blueprint?.inputs ?: input.keys.associateWith { JsonObject(emptyMap()) }
            specs.forEach { (key, spec) -> BlueprintInput(key, spec, input[key], entities) { setInput(key, it) } }
        }
    }
}

/** One blueprint input by its HA selector: entity, number, boolean, select, text, time; anything else as YAML. */
@Composable
private fun BlueprintInput(key: String, spec: JsonObject, value: JsonElement?, entities: Map<String, EntityState>, onChange: (JsonElement?) -> Unit) {
    val label = (spec.s("name") ?: key) + if (spec["default"] == null) " *" else ""
    val selector = spec["selector"] as? JsonObject
    val kind = selector?.keys?.firstOrNull()
    val sel = selector?.get(kind ?: "") as? JsonObject
    val ctx = remember(entities) { BlockEditContext(com.homecore.smarthome.automation.editor.BlockParser(), entities, emptyList(), false) {} }
    val field = when (kind) {
        "entity" -> {
            val domains = when (val d = (sel?.get("filter") as? JsonObject)?.get("domain") ?: sel?.get("domain")) {
                is JsonPrimitive -> setOf(d.content)
                is JsonArray -> d.mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
                else -> emptySet()
            }
            com.homecore.smarthome.automation.editor.BlockField(key, if (sel?.get("multiple")?.toString() == "true") com.homecore.smarthome.automation.editor.BlockFieldKind.ENTITIES else com.homecore.smarthome.automation.editor.BlockFieldKind.ENTITY, domains = domains)
        }
        "number" -> com.homecore.smarthome.automation.editor.BlockField(key, com.homecore.smarthome.automation.editor.BlockFieldKind.NUMBER)
        "boolean" -> com.homecore.smarthome.automation.editor.BlockField(key, com.homecore.smarthome.automation.editor.BlockFieldKind.BOOLEAN)
        "time" -> com.homecore.smarthome.automation.editor.BlockField(key, com.homecore.smarthome.automation.editor.BlockFieldKind.TIME)
        "duration" -> com.homecore.smarthome.automation.editor.BlockField(key, com.homecore.smarthome.automation.editor.BlockFieldKind.OBJECT)
        "text", "template" -> com.homecore.smarthome.automation.editor.BlockField(key, com.homecore.smarthome.automation.editor.BlockFieldKind.STRING)
        "select" -> com.homecore.smarthome.automation.editor.BlockField(key, com.homecore.smarthome.automation.editor.BlockFieldKind.SELECT,
            options = (sel?.get("options") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content ?: (it as? JsonObject)?.s("value") }.orEmpty())
        else -> com.homecore.smarthome.automation.editor.BlockField(key, com.homecore.smarthome.automation.editor.BlockFieldKind.OBJECT)
    }
    BlockFieldEditor(field, value, ctx, label, onChange)
    spec.s("description")?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

@Composable
private fun SceneEditor(model: AutomationsModel, e: ConfigEditor.Scene, entities: Map<String, EntityState>) {
    val p3 = LocalStrings.current.p3
    val ents = e.config["entities"] as? JsonObject ?: JsonObject(emptyMap())
    var picker by remember { mutableStateOf(false) }
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 12.dp) {
        Column {
            TextFieldRow(p3.alias, e.config.s("name").orEmpty(), Modifier.fillMaxWidth().testTag("scene-name")) { model.replaceConfig(JsonObject(e.config + ("name" to JsonPrimitive(it)))) }
            Text(p3.sceneEntities, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 10.dp))
            ents.forEach { (id, v) ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(entities[id]?.name() ?: id, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            when (v) { is JsonPrimitive -> v.content; is JsonObject -> v.entries.joinToString(", ") { "${it.key}: ${it.value}" }; else -> v.toString() },
                            style = MaterialTheme.typography.bodySmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton({ model.replaceConfig(JsonObject(e.config + ("entities" to JsonObject(ents - id)))) }) { Icon(Lucide.X, p3.delete) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                PillButton(p3.add, { picker = true }, icon = Lucide.Plus, style = PillStyle.Outline)
                PillButton(p3.captureStates, { model.captureScene(ents.keys.toList()) }, icon = Lucide.Camera, enabled = ents.isNotEmpty())
            }
        }
    }
    if (picker) EntityPickerDialog(entities, onDismiss = { picker = false }) { id ->
        picker = false
        val st = entities[id]
        model.replaceConfig(JsonObject(e.config + ("entities" to JsonObject(ents + (id to JsonPrimitive(st?.state ?: "on"))))))
        model.captureScene((ents.keys + id).toList())
    }
}

// ---------------------------------------------------------------------- blueprints & traces

@Composable
private fun BlueprintPicker(model: AutomationsModel, onDismiss: () -> Unit, onPick: (BlueprintInfo, String) -> Unit) {
    val p3 = LocalStrings.current.p3
    val bps by model.blueprints.collectAsState()
    var chosen by remember { mutableStateOf<BlueprintInfo?>(null) }
    var name by remember { mutableStateOf("") }
    EditorDialog(p3.chooseBlueprint, onDismiss, footer = {
        PillButton(p3.cancel, onDismiss, style = PillStyle.Ghost)
        PillButton(p3.create, { chosen?.let { onPick(it, name.ifBlank { it.name }) } }, enabled = chosen != null)
    }) {
        Column {
            if (bps.isEmpty()) Text(p3.nothingHere, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(bps, key = { it.path }) { bp ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { chosen = bp; if (name.isBlank()) name = bp.name }.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (chosen == bp) Lucide.Check else Lucide.FileCode2, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(bp.name, style = MaterialTheme.typography.bodyMedium)
                            Text(bp.path, style = MaterialTheme.typography.labelSmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            TextFieldRow(p3.alias, name) { name = it }
        }
    }
}

/** Runs of one automation / script and, for the chosen run, its steps as a timeline. */
@Composable
private fun TraceDialog(model: AutomationsModel, item: ConfigItem, onDismiss: () -> Unit) {
    val p3 = LocalStrings.current.p3
    var runs by remember { mutableStateOf<List<JsonObject>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(item) { runs = model.traces(item).sortedByDescending { (it["timestamp"] as? JsonObject)?.s("start") }; selected = runs?.firstOrNull()?.s("run_id") }
    LaunchedEffect(selected) { detail = selected?.let { model.trace(item, it) } }
    EditorDialog("${p3.traces} · ${item.name}", onDismiss, wide = true) {
        Row {
            LazyColumn(Modifier.widthIn(max = 240.dp).heightIn(max = 560.dp)) {
                val list = runs.orEmpty()
                if (runs != null && list.isEmpty()) item { Text(p3.noTraces, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(list, key = { it.s("run_id") ?: it.hashCode().toString() }) { r ->
                    val id = r.s("run_id")
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { selected = id }
                            .padding(8.dp),
                    ) {
                        Text(((r["timestamp"] as? JsonObject)?.s("start") ?: "").take(19).replace('T', ' '), style = MaterialTheme.typography.bodySmall, fontFamily = mono, color = if (id == selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                        Text(listOfNotNull(r.s("script_execution"), r.s("error")).joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = if (r.s("error") != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                val d = detail
                if (d == null) Text("—", color = MaterialTheme.colorScheme.onSurfaceVariant) else TraceTimeline(d)
            }
        }
    }
}

@Composable
fun TraceTimeline(trace: JsonObject) {
    val p3 = LocalStrings.current.p3
    val steps = (trace["trace"] as? JsonObject)?.values?.flatMap { (it as? JsonArray)?.mapNotNull { s -> s as? JsonObject }.orEmpty() }.orEmpty()
        .sortedBy { it.s("timestamp") }
    val t0 = steps.firstOrNull()?.s("timestamp")?.let { runCatching { kotlinx.datetime.Instant.parse(it) }.getOrNull() }
    trace.s("error")?.let { Text("${p3.error}: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    steps.forEachIndexed { i, s ->
        val path = s.s("path").orEmpty()
        val color = when { path.startsWith("trigger") -> HomeColors.Amber; path.startsWith("condition") -> HomeColors.Violet; else -> HomeColors.Cyan }
        val at = s.s("timestamp")?.let { runCatching { kotlinx.datetime.Instant.parse(it) }.getOrNull() }
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(24.dp)) {
                Box(Modifier.size(12.dp).clip(RoundedCornerShape(6.dp)).then(Modifier.padding(0.dp))) {
                    androidx.compose.foundation.Canvas(Modifier.size(12.dp)) { drawCircle(if (s["error"] != null) HomeColors.Coral else color) }
                }
                if (i < steps.size - 1) androidx.compose.foundation.Canvas(Modifier.width(2.dp).heightIn(min = 28.dp)) { drawRect(color.copy(alpha = 0.4f)) }
            }
            Column(Modifier.weight(1f)) {
                Row {
                    Text(path, style = MaterialTheme.typography.bodyMedium, fontFamily = mono, modifier = Modifier.weight(1f))
                    if (t0 != null && at != null) Text("+${(at - t0).inWholeMilliseconds} ms", style = MaterialTheme.typography.labelSmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                s["result"]?.let { Text("${p3.result}: ${compact(it)}", style = MaterialTheme.typography.bodySmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                s["changed_variables"]?.let { Text("${p3.changedVariables}: ${compact(it)}", style = MaterialTheme.typography.bodySmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                s["error"]?.let { Text("${p3.error}: ${compact(it)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

private fun compact(e: JsonElement): String = e.toString().let { if (it.length > 300) it.take(300) + "…" else it }

@Suppress("unused")
private fun unusedKinds() = BlockKind.ROOT
