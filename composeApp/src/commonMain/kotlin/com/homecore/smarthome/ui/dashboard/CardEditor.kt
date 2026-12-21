package com.homecore.smarthome.ui.dashboard

import com.homecore.smarthome.dashboard.DashboardStore
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.dashboard.CardField
import com.homecore.smarthome.dashboard.CardIssue
import com.homecore.smarthome.dashboard.CardSchemas
import com.homecore.smarthome.dashboard.FieldKind
import com.homecore.smarthome.dashboard.Lovelace
import com.homecore.smarthome.dashboard.LovelaceConfig
import com.homecore.smarthome.dashboard.ViewTypes
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.ui.components.CardTitle
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.editor.EditorDialog
import com.homecore.smarthome.ui.editor.EntitiesField
import com.homecore.smarthome.ui.editor.EntityField
import com.homecore.smarthome.ui.editor.SelectField
import com.homecore.smarthome.ui.editor.SwitchRow
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.editor.YamlField
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.field
import com.homecore.smarthome.ui.strings.p3
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.mono
import com.homecore.smarthome.yaml.Yaml
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Card picker: every card type, grouped by category, each with a live preview on the current entities. */
@Composable
fun CardPickerDialog(entities: Map<String, EntityState>, onDismiss: () -> Unit, onPick: (JsonObject) -> Unit) {
    val p3 = LocalStrings.current.p3
    val samples = remember(entities.keys) {
        CardSchemas.types.associate { t ->
            val ids = entities.values.filter { t.suggestedDomains.isEmpty() || it.domain in t.suggestedDomains }.sortedBy { it.entityId }.map { it.entityId }
            t.type to CardSchemas.newCard(t.type, ids.take(if (t.type in setOf("entities", "glance", "history-graph", "map", "calendar")) 3 else 1))
        }
    }
    var category by remember { mutableStateOf(CardSchemas.categories.first()) }
    EditorDialog(p3.chooseCard, onDismiss, wide = true) {
        Column {
            SegmentedTabs(CardSchemas.categories, category, { category = it }, { p3.cardCategories[it] ?: it })
            LazyVerticalGrid(GridCells.Adaptive(220.dp), Modifier.heightIn(max = 640.dp).padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(CardSchemas.types.filter { it.category == category }, key = { it.type }) { t ->
                    val card = samples.getValue(t.type)
                    val label = cardTypeLabel(t.type)
                    Column(
                        Modifier.clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClickLabel = label) { onPick(card) }
                            .semantics { contentDescription = label }.testTag("pick-${t.type}").padding(6.dp),
                    ) {
                        Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 6.dp))
                        // Live preview, non-interactive.
                        CompositionLocalProvider(LocalEditing provides true) {
                            Box(Modifier.heightIn(max = 220.dp)) { LovelaceCard(card) }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Card editor: preview, a form generated from the card's schema (or YAML), validation issues, and Apply. Edits stay
 * local until applied (one undo step per apply).
 */
@Composable
fun CardEditorDialog(
    initial: JsonObject,
    entities: Map<String, EntityState>,
    onDismiss: () -> Unit,
    onApply: (JsonObject) -> Unit,
) {
    val p3 = LocalStrings.current.p3
    var card by remember { mutableStateOf(initial) }
    var yamlMode by remember { mutableStateOf(CardSchemas.forType(initial.s("type")) == null) }
    var yamlKey by remember { mutableIntStateOf(0) }
    val issues = remember(card, entities.keys) { CardSchemas.validate(card, entities.keys) }
    val errors = issues.filter { it.severity == CardIssue.Severity.ERROR }
    EditorDialog(
        "${p3.cardSettings} · ${cardTypeLabel(card.s("type"))}", onDismiss, wide = true,
        footer = {
            PillButton(p3.cancel, onDismiss, style = PillStyle.Ghost)
            PillButton(p3.apply, { onApply(card) }, enabled = errors.isEmpty(), modifier = Modifier.testTag("card-apply"))
        },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            SegmentedTabs(listOf(false, true), yamlMode, { yamlMode = it; yamlKey++ }, { if (it) p3.codeEditor else p3.visualEditor })
            Text(p3.preview, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
            CompositionLocalProvider(LocalEditing provides true) { LovelaceCard(card) }
            if (issues.isNotEmpty()) Column(Modifier.padding(top = 10.dp)) {
                issues.forEach { i ->
                    Text(
                        "${if (i.severity == CardIssue.Severity.ERROR) "✕" else "!"} ${i.path.ifEmpty { "card" }}: ${i.message}",
                        color = if (i.severity == CardIssue.Severity.ERROR) MaterialTheme.colorScheme.error else HomeColors.Amber,
                        style = MaterialTheme.typography.bodySmall, fontFamily = mono,
                    )
                }
            }
            if (yamlMode) YamlField(p3.codeEditor, card, Modifier.fillMaxWidth().padding(top = 10.dp), minLines = 10, resetKey = yamlKey) { e ->
                (e as? JsonObject)?.let { card = it }
            } else CardForm(card, entities) { card = it }
        }
    }
}

/** The schema-generated form for [card]. */
@Composable
fun CardForm(card: JsonObject, entities: Map<String, EntityState>, onChange: (JsonObject) -> Unit) {
    val p3 = LocalStrings.current.p3
    val type = CardSchemas.forType(card.s("type")) ?: return
    fun set(key: String, v: JsonElement?) = onChange(JsonObject(if (v == null) card - key else card + (key to v)))
    Column(Modifier.padding(top = 10.dp)) {
        type.fields.forEach { f -> CardFieldEditor(f, card[f.key], entities, p3.field(f.key) + if (f.required) " *" else "") { set(f.key, it) } }
        val cols = CardSchemas.columnsOf(card)
        SelectField(p3.width, listOf(3, 4, 6, 8, 9, 12), cols, { "$it / 12" }) { onChange(CardSchemas.withColumns(card, it)) }
    }
}

@Composable
private fun CardFieldEditor(f: CardField, value: JsonElement?, entities: Map<String, EntityState>, label: String, onChange: (JsonElement?) -> Unit) {
    val prim = value as? JsonPrimitive
    when (f.kind) {
        FieldKind.ENTITY -> EntityField(label, prim?.content, entities, f.domains, Modifier.fillMaxWidth()) { onChange(it?.let(::JsonPrimitive)) }
        FieldKind.ENTITIES -> {
            val list = (value as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content ?: (it as? JsonObject)?.s("entity") }.orEmpty()
            // Keeps per-row options of entries that stay.
            val rows = (value as? JsonArray).orEmpty().associateBy { (it as? JsonPrimitive)?.content ?: (it as? JsonObject)?.s("entity") }
            EntitiesField(label, list, entities, f.domains) { ids -> onChange(if (ids.isEmpty()) null else JsonArray(ids.map { rows[it] ?: JsonPrimitive(it) })) }
        }
        FieldKind.STRING, FieldKind.ICON -> TextFieldRow(label, prim?.content.orEmpty()) { onChange(it.ifEmpty { null }?.let(::JsonPrimitive)) }
        FieldKind.TEMPLATE -> TextFieldRow(label, prim?.content.orEmpty(), multiline = true) { onChange(it.ifEmpty { null }?.let(::JsonPrimitive)) }
        FieldKind.NUMBER -> {
            var text by remember(f.key) { mutableStateOf(prim?.content.orEmpty()) }
            TextFieldRow(label, text, number = true, isError = text.isNotEmpty() && text.toDoubleOrNull() == null) {
                text = it
                if (it.isEmpty()) onChange(null) else it.toDoubleOrNull()?.let { d -> onChange(if (d == kotlin.math.floor(d) && kotlin.math.abs(d) < 1e12) JsonPrimitive(d.toLong()) else JsonPrimitive(d)) }
            }
        }
        FieldKind.BOOLEAN -> SwitchRow(label, prim?.content?.toBooleanStrictOrNull() ?: (f.default as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false) { onChange(JsonPrimitive(it)) }
        FieldKind.SELECT -> SelectField(label, f.options, prim?.content ?: (f.default as? JsonPrimitive)?.content, { it.replace('_', ' ') }) { onChange(JsonPrimitive(it)) }
        FieldKind.CARDS, FieldKind.CARD, FieldKind.YAML -> YamlField(label, value, Modifier.fillMaxWidth().padding(top = 6.dp)) { onChange(it) }
    }
}

private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

/** View settings: title, path, icon, layout; delete. */
@Composable
fun ViewDialog(
    title: String?, path: String?, icon: String?, type: String, canDelete: Boolean,
    onDismiss: () -> Unit, onDelete: () -> Unit, onSave: (title: String, path: String?, icon: String?, type: String) -> Unit,
) {
    val p3 = LocalStrings.current.p3
    var t by remember { mutableStateOf(title.orEmpty()) }
    var p by remember { mutableStateOf(path.orEmpty()) }
    var i by remember { mutableStateOf(icon.orEmpty()) }
    var ty by remember { mutableStateOf(type) }
    EditorDialog(p3.editView, onDismiss, footer = {
        if (canDelete) PillButton(p3.deleteView, onDelete, style = PillStyle.Danger)
        PillButton(p3.cancel, onDismiss, style = PillStyle.Ghost)
        PillButton(p3.save, { onSave(t, p.ifBlank { null }, i.ifBlank { null }, ty) })
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TextFieldRow(p3.viewTitle, t) { t = it }
            TextFieldRow(p3.path, p) { p = it.lowercase().filter { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }
            TextFieldRow("${p3.icon} (mdi:…)", i) { i = it }
            SelectField(p3.layout, listOf(ViewTypes.MASONRY, ViewTypes.SECTIONS, ViewTypes.PANEL, ViewTypes.SIDEBAR), ty, { p3.viewLayouts[it] ?: it }) { ty = it }
        }
    }
}

/** The whole dashboard as YAML (import / export); validated before it replaces the editor content. */
@OptIn(kotlinx.coroutines.FlowPreview::class)
@Composable
fun DashboardYamlDialog(config: LovelaceConfig, entities: Set<String>, onDismiss: () -> Unit, onApply: (LovelaceConfig) -> Unit) {
    val p3 = LocalStrings.current.p3
    var text by remember { mutableStateOf(config.toYaml()) }
    // Parsing and validating a large config is kept off the main thread; typing waits 300 ms before it is checked.
    var parsed by remember { mutableStateOf<Result<Lovelace.ParseResult>?>(null) }
    var issues by remember { mutableStateOf<List<CardIssue>>(emptyList()) }
    LaunchedEffect(entities) {
        snapshotFlow { text }.debounce(300).collectLatest { t ->
            val (result, found) = withContext(Dispatchers.Default) {
                val r = runCatching { Lovelace.fromYaml(t) }
                r to (r.getOrNull()?.let { CardSchemas.validate(it.config, entities) }.orEmpty())
            }
            parsed = result
            issues = found
        }
    }
    val errors = issues.filter { it.severity == CardIssue.Severity.ERROR }
    val valid = parsed?.isSuccess == true && errors.isEmpty()
    EditorDialog(p3.codeEditor, onDismiss, wide = true, footer = {
        PillButton(p3.cancel, onDismiss, style = PillStyle.Ghost)
        PillButton(p3.apply, { parsed?.getOrNull()?.let { onApply(it.config) } }, enabled = valid)
    }) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            androidx.compose.material3.OutlinedTextField(
                text, { text = it }, Modifier.fillMaxWidth().testTag("dashboard-yaml"), minLines = 16,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = mono), isError = parsed?.isFailure == true || errors.isNotEmpty(),
            )
            parsed?.exceptionOrNull()?.let { Text(it.message ?: "Invalid", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            (parsed?.getOrNull()?.warnings.orEmpty().map { "! $it" } + issues.map { "${if (it.severity == CardIssue.Severity.ERROR) "✕" else "!"} ${it.path}: ${it.message}" })
                .take(40).forEach { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = mono, color = if (it.startsWith("✕")) MaterialTheme.colorScheme.error else HomeColors.Amber) }
        }
    }
}

@Composable
fun NewDashboardDialog(allowPersonal: Boolean, onDismiss: () -> Unit, onCreate: (urlPath: String, title: String, icon: String?, personal: Boolean) -> Unit) {
    val p3 = LocalStrings.current.p3
    var title by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    var icon by remember { mutableStateOf("mdi:view-dashboard") }
    var personal by remember { mutableStateOf(false) }
    val newNumber = remember { kotlin.random.Random.nextInt(1, 100_000) }
    // Ascii letters and digits only, joined by single dashes: the same rule the server applies to url_path.
    val slug = title.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("")
        .split('-').filter { it.isNotEmpty() }.joinToString("-").take(40).trimEnd('-')
    val autoPath = if (slug.isEmpty()) "dashboard-new-$newNumber" else "dashboard-$slug"
    val effective = path.ifBlank { autoPath }
    // The server's own check (DashboardStore.checkUrlPath): the same rules, and the reason it refuses a path.
    val pathError = runCatching { DashboardStore.checkUrlPath(effective) }.exceptionOrNull()?.message
    val valid = title.isNotBlank() && pathError == null
    EditorDialog(p3.newDashboard, onDismiss, footer = {
        PillButton(p3.cancel, onDismiss, style = PillStyle.Ghost)
        PillButton(p3.create, { onCreate(effective, title.trim(), icon.ifBlank { null }, personal) }, enabled = valid)
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TextFieldRow(p3.title, title) { title = it }
            TextFieldRow(p3.urlPath, path, isError = path.isNotEmpty() && runCatching { DashboardStore.checkUrlPath(path) }.isFailure) { path = it.lowercase() }
            Text(effective, style = MaterialTheme.typography.bodySmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (pathError != null) Text(pathError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            TextFieldRow("${p3.icon} (mdi:…)", icon) { icon = it }
            if (allowPersonal) SwitchRow(p3.personal, personal) { personal = it }
        }
    }
}

@Composable
internal fun SectionTitle(text: String) = CardTitle(text, Modifier.padding(top = 8.dp))
