package com.homecore.smarthome.ui.helpers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.automation.editor.BlockField
import com.homecore.smarthome.automation.editor.BlockFieldKind
import com.homecore.smarthome.automation.editor.BlockFieldKind.BOOLEAN
import com.homecore.smarthome.automation.editor.BlockFieldKind.DURATION
import com.homecore.smarthome.automation.editor.BlockFieldKind.ENTITIES
import com.homecore.smarthome.automation.editor.BlockFieldKind.ENTITY
import com.homecore.smarthome.automation.editor.BlockFieldKind.NUMBER
import com.homecore.smarthome.automation.editor.BlockFieldKind.OBJECT
import com.homecore.smarthome.automation.editor.BlockFieldKind.SELECT
import com.homecore.smarthome.automation.editor.BlockFieldKind.STRING
import com.homecore.smarthome.automation.editor.BlockFieldKind.STRINGS
import com.homecore.smarthome.automation.editor.BlockFieldKind.TEMPLATE
import com.homecore.smarthome.automation.editor.BlockParser
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.ui.automation.BlockEditContext
import com.homecore.smarthome.ui.automation.BlockFieldEditor
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.IconTile
import com.homecore.smarthome.ui.components.PageHeader
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.dashboard.domainColor
import com.homecore.smarthome.ui.dashboard.iconFor
import com.homecore.smarthome.ui.dashboard.s
import com.homecore.smarthome.ui.editor.EditorDialog
import com.homecore.smarthome.ui.editor.YamlField
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.field
import com.homecore.smarthome.ui.strings.p3
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Form fields of each helper type (the engine validates and fills defaults on save). */
object HelperForms {
    private fun f(key: String, kind: BlockFieldKind, required: Boolean = false, options: List<String> = emptyList(), domains: Set<String> = emptySet()) =
        BlockField(key, kind, required, options, domains)
    private val common = listOf(f("name", STRING, true), f("icon", STRING))
    private val sensorDomains = setOf("sensor", "input_number", "counter", "number")

    val fields: Map<String, List<BlockField>> = mapOf(
        "input_boolean" to common + f("initial", BOOLEAN),
        "input_number" to common + listOf(f("min", NUMBER, true), f("max", NUMBER, true), f("step", NUMBER), f("initial", NUMBER), f("mode", SELECT, options = listOf("slider", "box")), f("unit_of_measurement", STRING)),
        "input_select" to common + listOf(f("options", STRINGS, true), f("initial", STRING)),
        "input_text" to common + listOf(f("min", NUMBER), f("max", NUMBER), f("pattern", STRING), f("mode", SELECT, options = listOf("text", "password")), f("initial", STRING)),
        "input_datetime" to common + listOf(f("has_date", BOOLEAN), f("has_time", BOOLEAN), f("initial", STRING)),
        "input_button" to common,
        "counter" to common + listOf(f("initial", NUMBER), f("step", NUMBER), f("minimum", NUMBER), f("maximum", NUMBER), f("restore", BOOLEAN)),
        "timer" to common + listOf(f("duration", DURATION), f("restore", BOOLEAN)),
        "schedule" to common + listOf(f("monday", OBJECT), f("tuesday", OBJECT), f("wednesday", OBJECT), f("thursday", OBJECT), f("friday", OBJECT), f("saturday", OBJECT), f("sunday", OBJECT)),
        "template" to common + listOf(f("template_type", SELECT, true, listOf("sensor", "binary_sensor")), f("state", TEMPLATE, true), f("unit_of_measurement", STRING), f("device_class", STRING), f("availability", TEMPLATE)),
        "utility_meter" to common + listOf(f("source", ENTITY, true, domains = sensorDomains), f("cycle", SELECT, options = listOf("none", "quarter-hourly", "hourly", "daily", "weekly", "monthly", "bimonthly", "quarterly", "yearly")), f("net_consumption", BOOLEAN), f("delta_values", BOOLEAN)),
        "derivative" to common + listOf(f("source", ENTITY, true, domains = sensorDomains), f("unit_time", SELECT, options = listOf("s", "min", "h", "d")), f("round", NUMBER)),
        "min_max" to common + listOf(f("entity_ids", ENTITIES, true, domains = sensorDomains), f("type", SELECT, true, listOf("min", "max", "mean", "median", "last", "range", "sum")), f("round_digits", NUMBER)),
        "threshold" to common + listOf(f("entity_id", ENTITY, true, domains = sensorDomains), f("lower", NUMBER), f("upper", NUMBER), f("hysteresis", NUMBER)),
    )

    /** Default payload of a new helper of [type]. */
    fun template(type: String): JsonObject = when (type) {
        "input_number" -> obj("name" to "", "min" to 0, "max" to 100, "step" to 1)
        "input_select" -> JsonObject(mapOf("name" to JsonPrimitive(""), "options" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))))
        "timer" -> obj("name" to "", "duration" to "0:05:00")
        "template" -> obj("name" to "", "template_type" to "sensor", "state" to "{{ 1 }}")
        "min_max" -> obj("name" to "", "type" to "max")
        "input_datetime" -> obj("name" to "", "has_date" to false, "has_time" to true)
        else -> obj("name" to "")
    }

    private fun obj(vararg p: Pair<String, Any>) = JsonObject(p.associate { (k, v) ->
        k to when (v) { is Number -> JsonPrimitive(v); is Boolean -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) }
    })
}

/** Helpers: list per type, create / edit with a form (or YAML), delete. */
@Composable
fun HelpersScreen(hub: HubApi, entities: Map<String, EntityState>, expanded: Boolean, onMessage: (String) -> Unit = {}) {
    val p3 = LocalStrings.current.p3
    val scope = rememberCoroutineScope()
    val types = remember(hub) { hub.helperTypes }
    var type by remember(hub) { mutableStateOf(types.firstOrNull() ?: "input_boolean") }
    var reload by remember { mutableIntStateOf(0) }
    var list by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<Pair<String?, JsonObject>?>(null) }
    // Non-admins on a server only read the helpers: create, edit and delete are hidden.
    var admin by remember(hub) { mutableStateOf(true) }
    LaunchedEffect(hub) { admin = runCatching { hub.isAdmin() }.getOrDefault(false) }
    LaunchedEffect(hub, type, reload) {
        runCatching { hub.listHelpers(type) }.onSuccess { list = it; error = null }.onFailure { list = emptyList(); error = it.message }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = if (expanded) 28.dp else 16.dp)) {
        PageHeader(p3.helpers, modifier = Modifier.padding(top = if (expanded) 24.dp else 12.dp)) {
            if (admin) PillButton(p3.createHelper, { editing = null to HelperForms.template(type) }, icon = Lucide.Plus, modifier = Modifier.testTag("create-helper"))
        }
        SegmentedTabs(types, type, { type = it }, { p3.helperTypes[it] ?: it }, modifier = Modifier.padding(vertical = 8.dp))
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(8.dp)) }
        if (error == null && list.isEmpty()) Text(p3.nothingHere, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(list, key = { it.s("id") ?: it.hashCode().toString() }) { h ->
                val id = h.s("id")
                val entityId = entities.values.firstOrNull { it.attributes.s("friendly_name") == h.s("name") && (it.domain == type || type !in setOf("input_boolean", "input_number", "input_select", "input_text", "input_datetime", "input_button", "counter", "timer", "schedule")) }
                GlassPanel(Modifier.fillMaxWidth(), contentPadding = 12.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconTile(iconFor(h.s("icon"), "$type.x"), domainColor(type), size = 40.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(h.s("name") ?: id ?: "?", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(listOfNotNull(entityId?.entityId, entityId?.state).joinToString(" · ").ifEmpty { id.orEmpty() }, style = MaterialTheme.typography.bodySmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (admin) {
                            IconButton({ editing = id to h }) { Icon(Lucide.Pencil, p3.edit) }
                            IconButton({ if (id != null) scope.launch { runCatching { hub.deleteHelper(type, id) }.onSuccess { reload++ }.onFailure { onMessage(it.message ?: "Error") } } }) {
                                Icon(Lucide.Trash2, p3.delete, tint = HomeColors.Coral)
                            }
                        }
                    }
                }
            }
        }
    }
    editing?.let { (id, data) ->
        HelperDialog(type, data, entities, onDismiss = { editing = null }) { payload ->
            scope.launch {
                runCatching { if (id == null) hub.createHelper(type, payload) else hub.updateHelper(type, id, JsonObject(payload - "id")) }
                    .onSuccess { editing = null; reload++ }
                    .onFailure { onMessage(it.message ?: "Error") }
            }
        }
    }
}

@Composable
private fun HelperDialog(type: String, initial: JsonObject, entities: Map<String, EntityState>, onDismiss: () -> Unit, onSave: (JsonObject) -> Unit) {
    val p3 = LocalStrings.current.p3
    var data by remember { mutableStateOf(initial) }
    var yaml by remember { mutableStateOf(false) }
    val ctx = remember(entities) { BlockEditContext(BlockParser(), entities, emptyList(), false) {} }
    EditorDialog("${p3.helperTypes[type] ?: type}", onDismiss, footer = {
        PillButton(if (yaml) p3.visual else p3.yaml, { yaml = !yaml }, style = PillStyle.Outline)
        PillButton(p3.cancel, onDismiss, style = PillStyle.Ghost)
        PillButton(p3.save, { onSave(data) }, enabled = !data.s("name").isNullOrBlank(), modifier = Modifier.testTag("helper-save"))
    }) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (yaml) YamlField(p3.yaml, data, minLines = 10) { (it as? JsonObject)?.let { o -> data = o } }
            else HelperForms.fields[type].orEmpty().forEach { f ->
                BlockFieldEditor(f, data[f.key], ctx, p3.field(f.key) + if (f.required) " *" else "") { v: JsonElement? ->
                    data = if (v == null) JsonObject(data - f.key) else JsonObject(data + (f.key to v))
                }
            }
        }
    }
}
