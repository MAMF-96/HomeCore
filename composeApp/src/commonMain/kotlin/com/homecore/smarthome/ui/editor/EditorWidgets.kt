package com.homecore.smarthome.ui.editor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.IconTile
import com.homecore.smarthome.ui.components.OutlinedButton
import com.homecore.smarthome.ui.components.Switch
import com.homecore.smarthome.ui.dashboard.domainColor
import com.homecore.smarthome.ui.dashboard.iconFor
import com.homecore.smarthome.ui.dashboard.name
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p3
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.display
import com.homecore.smarthome.ui.theme.mono
import com.homecore.smarthome.yaml.Yaml
import kotlinx.serialization.json.JsonElement

/** A modal sheet in the app's glass look: title row with close, scrollable body, optional footer. */
@Composable
fun EditorDialog(
    title: String,
    onDismiss: () -> Unit,
    wide: Boolean = false,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassPanel(
            Modifier.padding(16.dp).widthIn(max = if (wide) 980.dp else 620.dp).fillMaxWidth().heightIn(max = 860.dp),
            opaque = true, shape = RoundedCornerShape(20.dp), contentPadding = 18.dp,
        ) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, fontFamily = display, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, modifier = Modifier.weight(1f))
                    IconButton(onDismiss) { Icon(Lucide.X, LocalStrings.current.p3.close) }
                }
                Box(Modifier.weight(1f, fill = false).padding(vertical = 8.dp)) { content() }
                footer?.let { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) { it() } }
            }
        }
    }
}

/** Searchable entity list (optionally limited to [domains]). */
@Composable
fun EntityPickerDialog(
    entities: Map<String, EntityState>,
    domains: Set<String> = emptySet(),
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val p3 = LocalStrings.current.p3
    var query by remember { mutableStateOf("") }
    val filtered = remember(entities.keys, query, domains) {
        val q = query.trim().lowercase()
        entities.values
            .filter { domains.isEmpty() || it.domain in domains }
            .filter { q.isEmpty() || it.entityId.contains(q) || it.name().lowercase().contains(q) }
            .sortedBy { it.name().lowercase() }
            .take(300)
    }
    EditorDialog(p3.searchEntities, onDismiss) {
        Column {
            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth().testTag("entity-search"), singleLine = true,
                leadingIcon = { Icon(Lucide.Search, null) }, placeholder = { Text(p3.searchEntities) },
            )
            if (filtered.isEmpty()) Text(p3.noEntities, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyColumn(Modifier.heightIn(max = 520.dp).padding(top = 8.dp)) {
                items(filtered, key = { it.entityId }) { st ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { onPick(st.entityId) }.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconTile(iconFor(st.attributes["icon"]?.toString()?.trim('"'), st.entityId), domainColor(st.domain), size = 32.dp, iconSize = 16.dp, radius = 9.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(st.name(), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(st.entityId, style = MaterialTheme.typography.labelSmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                        Text(st.state, style = MaterialTheme.typography.labelSmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/** A field that holds one entity id: opens [EntityPickerDialog]. */
@Composable
fun EntityField(label: String, value: String?, entities: Map<String, EntityState>, domains: Set<String> = emptySet(), modifier: Modifier = Modifier, onChange: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(modifier) {
        FieldLabel(label)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton({ open = true }, Modifier.weight(1f)) {
                val st = value?.let { entities[it] }
                Text(st?.let { "${it.name()}  ·  ${it.entityId}" } ?: value ?: "—", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Icon(Lucide.ChevronDown, null, Modifier.size(16.dp))
            }
            if (value != null) IconButton({ onChange(null) }) { Icon(Lucide.X, LocalStrings.current.p3.delete) }
        }
    }
    if (open) EntityPickerDialog(entities, domains, { open = false }) { open = false; onChange(it) }
}

/** A list of entity ids with add / remove. */
@Composable
fun EntitiesField(label: String, values: List<String>, entities: Map<String, EntityState>, domains: Set<String> = emptySet(), onChange: (List<String>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        FieldLabel(label)
        values.forEachIndexed { i, id ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(entities[id]?.let { "${it.name()}  ·  $id" } ?: id, Modifier.weight(1f).padding(vertical = 4.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton({ if (i > 0) onChange(values.toMutableList().apply { add(i - 1, removeAt(i)) }) }, enabled = i > 0) { Icon(Lucide.ChevronUp, LocalStrings.current.p3.moveUp) }
                IconButton({ onChange(values.filterIndexed { j, _ -> j != i }) }) { Icon(Lucide.X, LocalStrings.current.p3.delete) }
            }
        }
        OutlinedButton({ open = true }) { Icon(Lucide.Plus, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text(LocalStrings.current.p3.add) }
    }
    if (open) EntityPickerDialog(entities, domains, { open = false }) { open = false; onChange(values + it) }
}

@Composable
fun FieldLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
}

@Composable
fun TextFieldRow(label: String, value: String, modifier: Modifier = Modifier.fillMaxWidth(), multiline: Boolean = false, number: Boolean = false, isError: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange, modifier, label = { Text(label) }, singleLine = !multiline, minLines = if (multiline) 3 else 1, isError = isError,
        textStyle = if (multiline) MaterialTheme.typography.bodyMedium.copy(fontFamily = mono) else MaterialTheme.typography.bodyLarge,
        keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Decimal) else KeyboardOptions.Default,
    )
}

@Composable
fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, onChange)
    }
}

@Composable
fun <T> SelectField(label: String, options: List<T>, selected: T?, optionLabel: (T) -> String, modifier: Modifier = Modifier.fillMaxWidth(), onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(modifier) {
        FieldLabel(label)
        Box {
            OutlinedButton({ open = true }, Modifier.fillMaxWidth()) {
                Text(selected?.let(optionLabel) ?: "—", Modifier.weight(1f), maxLines = 1)
                Icon(Lucide.ChevronDown, null, Modifier.size(16.dp))
            }
            DropdownMenu(open, { open = false }) {
                options.forEach { o -> DropdownMenuItem(text = { Text(optionLabel(o)) }, onClick = { open = false; onSelect(o) }) }
            }
        }
    }
}

/**
 * YAML text editor bound to a JSON value: edits are parsed as you type; [onValid] gets each valid value, and the
 * parse error (with its line) is shown under the field.
 */
@Composable
fun YamlField(
    label: String,
    value: JsonElement?,
    modifier: Modifier = Modifier.fillMaxWidth(),
    minLines: Int = 4,
    /** Change to reload the text from [value] (e.g. after undo); otherwise the text stays as typed. */
    resetKey: Any? = Unit,
    onValid: (JsonElement) -> Unit,
) {
    val initial = remember(resetKey) { value?.let { Yaml.encode(it) }.orEmpty() }
    var text by remember(initial) { mutableStateOf(initial) }
    var error by remember(initial) { mutableStateOf<String?>(null) }
    Column(modifier) {
        OutlinedTextField(
            text,
            { t ->
                text = t
                runCatching { Yaml.parseAny(t) }
                    .onSuccess { error = null; onValid(it) }
                    .onFailure { error = it.message }
            },
            Modifier.fillMaxWidth().testTag("yaml-$label"), label = { Text(label) }, minLines = minLines, isError = error != null,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = mono, fontSize = 13.sp),
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}
