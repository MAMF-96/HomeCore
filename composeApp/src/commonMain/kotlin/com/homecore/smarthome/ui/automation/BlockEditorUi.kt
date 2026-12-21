package com.homecore.smarthome.ui.automation

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.automation.editor.Block
import com.homecore.smarthome.automation.editor.BlockCatalog
import com.homecore.smarthome.automation.editor.BlockField
import com.homecore.smarthome.automation.editor.BlockFieldKind
import com.homecore.smarthome.automation.editor.BlockKind
import com.homecore.smarthome.automation.editor.BlockParser
import com.homecore.smarthome.automation.editor.BlockTree
import com.homecore.smarthome.automation.editor.Slot
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.ui.components.Switch
import com.homecore.smarthome.ui.components.ToggleChip
import com.homecore.smarthome.ui.editor.EntitiesField
import com.homecore.smarthome.ui.editor.EntityField
import com.homecore.smarthome.ui.editor.FieldLabel
import com.homecore.smarthome.ui.editor.SelectField
import com.homecore.smarthome.ui.editor.SwitchRow
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.editor.YamlField
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.P3Strings
import com.homecore.smarthome.ui.strings.field
import com.homecore.smarthome.ui.strings.p3
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Everything a block form needs: the tree edit callback, the parser for new blocks, entity and service lists. */
class BlockEditContext(
    val parser: BlockParser,
    val entities: Map<String, EntityState>,
    val services: List<String>,
    val readOnly: Boolean,
    /** Applies one edit to the root (one undo step). */
    val edit: ((Block) -> Block) -> Unit,
)

fun P3Strings.typeLabel(kind: BlockKind, type: String): String = when (kind) {
    BlockKind.TRIGGER -> triggerTypes[type]
    BlockKind.CONDITION -> conditionTypes[type]
    BlockKind.ACTION -> actionTypes[type]
    BlockKind.OPTION -> option
    BlockKind.ROOT -> null
} ?: type.replace('_', ' ')

fun P3Strings.slotLabel(key: String): String = when (key) {
    "triggers", "trigger" -> triggers
    "conditions", "condition" -> conditions
    "actions", "action" -> actions
    "sequence", "repeat.sequence" -> sequence
    "then" -> then
    "else" -> otherwise
    "if" -> ifLabel
    "choose" -> option
    "default" -> default
    "parallel" -> branches
    "wait_for_trigger" -> waitTriggers
    else -> field(key)
}

private fun kindColor(kind: BlockKind): Color = when (kind) {
    BlockKind.TRIGGER -> HomeColors.Amber
    BlockKind.CONDITION -> HomeColors.Violet
    BlockKind.ACTION -> HomeColors.Cyan
    else -> HomeColors.Mint
}

private fun kindIcon(kind: BlockKind, type: String): ImageVector = when {
    kind == BlockKind.TRIGGER -> Lucide.Zap
    kind == BlockKind.CONDITION -> Lucide.Filter
    kind == BlockKind.OPTION -> Lucide.GitBranch
    type == "delay" || type.startsWith("wait") -> Lucide.Hourglass
    type == "choose" || type == "if" -> Lucide.GitBranch
    type == "repeat" -> Lucide.Repeat
    type == "parallel" -> Lucide.Columns2
    type == "sequence" -> Lucide.Rows2
    type == "variables" -> Lucide.Braces
    type == "stop" -> Lucide.Square
    type == "event" -> Lucide.Send
    type == "scene" -> Lucide.Sparkles
    type == "condition" -> Lucide.Filter
    else -> Lucide.Play
}

/** One slot of [owner]: its blocks and an "add" menu. */
@Composable
fun SlotEditor(owner: Block, slot: Slot, ctx: BlockEditContext, depth: Int = 0, showLabel: Boolean = true) {
    val p3 = LocalStrings.current.p3
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        if (showLabel) Text(p3.slotLabel(slot.key), style = MaterialTheme.typography.labelLarge, color = kindColor(slot.kind), modifier = Modifier.padding(bottom = 4.dp))
        // Keyed by block id: a removed or moved block must not hand its field text and expansion state to its neighbour.
        slot.blocks.forEachIndexed { i, b -> key(b.id) { BlockCard(b, ctx, depth, first = i == 0, last = i == slot.blocks.size - 1) } }
        if (!ctx.readOnly && !(slot.single && slot.blocks.isNotEmpty())) AddBlockButton(slot.kind, Modifier.testTag("add-${slot.key}-${owner.id}")) { type ->
            ctx.edit { root -> BlockTree.insert(root, owner.id, slot.key, BlockCatalog.newBlock(ctx.parser, slot.kind, type)) }
        }
    }
}

@Composable
private fun AddBlockButton(kind: BlockKind, modifier: Modifier, onAdd: (String) -> Unit) {
    val p3 = LocalStrings.current.p3
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { if (kind == BlockKind.OPTION) onAdd("option") else open = true }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Lucide.Plus, null, Modifier.size(16.dp), tint = kindColor(kind))
            Spacer(Modifier.width(6.dp))
            Text(p3.add + " · " + when (kind) { BlockKind.TRIGGER -> p3.triggers; BlockKind.CONDITION -> p3.conditions; BlockKind.OPTION -> p3.option; else -> p3.actions }.substringBefore(" ("),
                style = MaterialTheme.typography.labelLarge, color = kindColor(kind))
        }
        DropdownMenu(open, { open = false }) {
            BlockCatalog.types(kind).forEach { t ->
                DropdownMenuItem(
                    text = { Text(p3.typeLabel(kind, t.type)) }, onClick = { open = false; onAdd(t.type) },
                    leadingIcon = { Icon(kindIcon(kind, t.type), null, Modifier.size(16.dp)) },
                )
            }
        }
    }
}

/** A block: header (type, summary, enabled, menu), and when expanded its form and nested slots. */
@Composable
fun BlockCard(block: Block, ctx: BlockEditContext, depth: Int, first: Boolean, last: Boolean) {
    val p3 = LocalStrings.current.p3
    var expanded by rememberSaveable(block.id) { mutableStateOf(depth == 0 && block.kind != BlockKind.OPTION || block.kind == BlockKind.OPTION) }
    var yaml by remember(block.id) { mutableStateOf(block.type == "unknown") }
    var menu by remember { mutableStateOf(false) }
    val color = kindColor(block.kind)
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp))
            .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
            .alpha(if (block.enabled) 1f else 0.55f).testTag("block-${block.id}"),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }.semantics { stateDescription = if (expanded) "expanded" else "collapsed" }
                .padding(start = 10.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(kindIcon(block.kind, block.type), null, Modifier.size(18.dp), tint = color)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(block.alias ?: p3.typeLabel(block.kind, block.type), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val summary = block.summary()
                if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.bodySmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (block.kind != BlockKind.OPTION && !ctx.readOnly) Switch(block.enabled, { on -> ctx.edit { r -> BlockTree.update(r, block.id) { BlockTree.setField(it, "enabled", if (on) null else JsonPrimitive(false)) } } })
            Icon(if (expanded) Lucide.ChevronUp else Lucide.ChevronDown, null, Modifier.padding(horizontal = 6.dp).size(18.dp))
            if (!ctx.readOnly) Box {
                IconButton({ menu = true }) { Icon(Lucide.Ellipsis, p3.more) }
                DropdownMenu(menu, { menu = false }) {
                    if (!first) DropdownMenuItem(text = { Text(p3.moveUp) }, onClick = { menu = false; ctx.edit { BlockTree.move(it, block.id, -1) } }, leadingIcon = { Icon(Lucide.ArrowUp, null) })
                    if (!last) DropdownMenuItem(text = { Text(p3.moveDown) }, onClick = { menu = false; ctx.edit { BlockTree.move(it, block.id, 1) } }, leadingIcon = { Icon(Lucide.ArrowDown, null) })
                    DropdownMenuItem(text = { Text(if (yaml) p3.visual else p3.yaml) }, onClick = { menu = false; yaml = !yaml; expanded = true }, leadingIcon = { Icon(Lucide.Braces, null) })
                    DropdownMenuItem(text = { Text(p3.duplicate) }, onClick = {
                        menu = false
                        ctx.edit { root ->
                            val (owner, slot) = BlockTree.parentOf(root, block.id) ?: return@edit root
                            val copy = ctx.parser.block(block.toJson(), block.kind)
                            BlockTree.insert(root, owner.id, slot.key, copy, slot.blocks.indexOfFirst { it.id == block.id } + 1)
                        }
                    }, leadingIcon = { Icon(Lucide.Copy, null) })
                    DropdownMenuItem(text = { Text(p3.delete, color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; ctx.edit { BlockTree.remove(it, block.id) } }, leadingIcon = { Icon(Lucide.Trash2, null) })
                }
            }
        }
        if (expanded) Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
            if (yaml) {
                YamlField(p3.yaml, block.toJson(), minLines = 3) { e ->
                    ctx.edit { r -> BlockTree.update(r, block.id) { ctx.parser.block(e, block.kind).copy(id = block.id) } }
                }
            } else {
                BlockFields(block, ctx)
                block.slots.forEach { s -> if (s.present || s.kind == BlockKind.ACTION || s.kind == BlockKind.OPTION) SlotEditor(block, s, ctx, depth + 1) }
                if (block.type == "choose") {
                    // The `choose` options and the optional `default` branch are slots; nothing else to show here.
                }
            }
        }
    }
}

@Composable
private fun BlockFields(block: Block, ctx: BlockEditContext) {
    val p3 = LocalStrings.current.p3
    fun set(key: String, v: JsonElement?) = ctx.edit { r -> BlockTree.update(r, block.id) { BlockTree.setField(it, key, v) } }
    if (block.type == "repeat") {
        val mode = BlockCatalog.repeatMode(block)
        SelectField(p3.repeatMode, BlockCatalog.REPEAT_MODES, mode, { p3.field("repeat.$it") }) { m ->
            ctx.edit { r -> BlockTree.update(r, block.id) { BlockCatalog.setRepeatMode(ctx.parser, it, m) } }
        }
    }
    BlockCatalog.fieldsOf(block).forEach { f ->
        // The text states inside a field are remembered per (block, field), so they follow the block they belong to.
        key(block.id, f.key) {
            BlockFieldEditor(f, BlockTree.field(block, f.key), ctx, p3.field(f.key) + if (f.required) " *" else "") { set(f.key, it) }
        }
    }
}

private fun JsonElement?.text(): String = when (this) {
    null -> ""
    is JsonPrimitive -> content
    is JsonArray -> joinToString(", ") { (it as? JsonPrimitive)?.content ?: it.toString() }
    else -> toString()
}

private fun JsonElement?.strings(): List<String> = when (this) {
    is JsonArray -> mapNotNull { (it as? JsonPrimitive)?.content }
    is JsonPrimitive -> listOf(content).filter { it.isNotEmpty() }
    else -> emptyList()
}

private fun listOrOne(values: List<String>): JsonElement? = when (values.size) {
    0 -> null
    1 -> JsonPrimitive(values[0])
    else -> JsonArray(values.map(::JsonPrimitive))
}

private val WEEKDAYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")
private val DURATION = Regex("^-?\\d{1,3}:[0-5]?\\d(:[0-5]?\\d(\\.\\d+)?)?$")
private val TIME = Regex("^([01]?\\d|2[0-3]):[0-5]\\d(:[0-5]\\d)?$")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BlockFieldEditor(f: BlockField, value: JsonElement?, ctx: BlockEditContext, label: String, onChange: (JsonElement?) -> Unit) {
    val ro = ctx.readOnly
    when (f.kind) {
        BlockFieldKind.ENTITY -> if (value is JsonArray) EntitiesField(label, value.strings(), ctx.entities, f.domains) { onChange(listOrOne(it)) }
            else EntityField(label, (value as? JsonPrimitive)?.content, ctx.entities, f.domains, Modifier.fillMaxWidth()) { onChange(it?.let(::JsonPrimitive)) }
        BlockFieldKind.ENTITIES -> EntitiesField(label, value.strings(), ctx.entities, f.domains) { onChange(listOrOne(it)) }
        BlockFieldKind.STRING -> TextFieldRow(label, value.text()) { onChange(it.ifEmpty { null }?.let(::JsonPrimitive)) }
        BlockFieldKind.STRINGS, BlockFieldKind.TIMES -> {
            var text by remember(f.key) { mutableStateOf(value.text()) }
            val parts = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val bad = f.kind == BlockFieldKind.TIMES && parts.any { !TIME.matches(it) && !it.contains('.') }
            TextFieldRow(label, text, isError = bad) { t ->
                text = t
                val p = t.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                onChange(if (f.kind == BlockFieldKind.TIMES) listOrOne(p) else if (p.isEmpty()) null else JsonArray(p.map(::JsonPrimitive)))
            }
        }
        BlockFieldKind.TEMPLATE -> TextFieldRow(label, value.text(), multiline = true) { onChange(it.ifEmpty { null }?.let(::JsonPrimitive)) }
        BlockFieldKind.NUMBER, BlockFieldKind.NUMBER_OR_ENTITY -> {
            var text by remember(f.key) { mutableStateOf(value.text()) }
            TextFieldRow(label, text, number = f.kind == BlockFieldKind.NUMBER, isError = f.kind == BlockFieldKind.NUMBER && text.isNotEmpty() && text.toDoubleOrNull() == null) { t ->
                text = t
                val d = t.toDoubleOrNull()
                onChange(when {
                    t.isBlank() -> null
                    d != null -> if (d == kotlin.math.floor(d) && kotlin.math.abs(d) < 1e12) JsonPrimitive(d.toLong()) else JsonPrimitive(d)
                    f.kind == BlockFieldKind.NUMBER_OR_ENTITY -> JsonPrimitive(t.trim())
                    else -> return@TextFieldRow
                })
            }
        }
        BlockFieldKind.BOOLEAN -> SwitchRow(label, (value as? JsonPrimitive)?.content == "true") { onChange(if (it) JsonPrimitive(true) else null) }
        BlockFieldKind.SELECT -> SelectField(label, f.options, (value as? JsonPrimitive)?.content, { it.replace('_', ' ') }) { onChange(JsonPrimitive(it)) }
        BlockFieldKind.DURATION -> if (value is JsonObject) YamlField(label, value, minLines = 2) { onChange(it) } else {
            var text by remember(f.key) { mutableStateOf(value.text()) }
            TextFieldRow("$label (HH:MM:SS)", text, isError = text.isNotEmpty() && !DURATION.matches(text) && text.toDoubleOrNull() == null && !text.contains("{{")) { t ->
                text = t
                onChange(when { t.isBlank() -> null; t.toDoubleOrNull() != null -> JsonPrimitive(t.toDouble().toLong()); else -> JsonPrimitive(t) })
            }
        }
        BlockFieldKind.TIME -> {
            var text by remember(f.key) { mutableStateOf(value.text()) }
            TextFieldRow("$label (HH:MM)", text, isError = text.isNotEmpty() && !TIME.matches(text) && !text.contains('.')) { t -> text = t; onChange(t.ifBlank { null }?.let(::JsonPrimitive)) }
        }
        BlockFieldKind.WEEKDAYS -> Column {
            FieldLabel(label)
            val days = value.strings()
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                WEEKDAYS.forEach { d ->
                    ToggleChip(d, d in days, { onChange(listOrOne(if (d in days) days - d else WEEKDAYS.filter { it in days || it == d })) }, enabled = !ro)
                }
            }
        }
        BlockFieldKind.SERVICE -> ServiceField(label, value.text(), ctx.services) { onChange(it.ifBlank { null }?.let(::JsonPrimitive)) }
        BlockFieldKind.TARGET -> {
            val o = value as? JsonObject ?: JsonObject(emptyMap())
            EntitiesField(label, o["entity_id"].strings(), ctx.entities) { ids ->
                val next = listOrOne(ids)?.let { JsonObject(o + ("entity_id" to it)) } ?: JsonObject(o - "entity_id")
                onChange(if (next.isEmpty()) null else next)
            }
        }
        BlockFieldKind.OBJECT -> YamlField(label, value, minLines = 2) { onChange(it) }
    }
}

/** `domain.service` text with suggestions from the hub's services. */
@Composable
fun ServiceField(label: String, value: String, services: List<String>, onChange: (String) -> Unit) {
    // Follows the incoming value (undo, another block): the text is what the model holds, not a stale copy.
    var text by remember(value) { mutableStateOf(value) }
    var open by remember { mutableStateOf(false) }
    val matches = remember(text, services) { services.filter { it.contains(text.trim(), ignoreCase = true) }.take(25) }
    Box {
        TextFieldRow(label, text, isError = text.isNotEmpty() && !text.contains('.')) { text = it; open = true; onChange(it) }
        DropdownMenu(open && matches.isNotEmpty() && text !in services, { open = false }, properties = androidx.compose.ui.window.PopupProperties(focusable = false)) {
            matches.forEach { s -> DropdownMenuItem(text = { Text(s, fontFamily = mono) }, onClick = { text = s; open = false; onChange(s) }) }
        }
    }
}
