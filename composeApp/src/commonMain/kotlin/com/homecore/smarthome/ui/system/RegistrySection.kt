package com.homecore.smarthome.ui.system

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.system.RegArea
import com.homecore.smarthome.system.RegDevice
import com.homecore.smarthome.system.RegEntity
import com.homecore.smarthome.system.RegFloor
import com.homecore.smarthome.system.RegLabel
import com.homecore.smarthome.system.SystemClient
import com.homecore.smarthome.ui.components.HairlineDivider
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.components.Switch
import com.homecore.smarthome.ui.editor.EditorDialog
import com.homecore.smarthome.ui.editor.SelectField
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import kotlinx.coroutines.launch

private enum class RegTab { ENTITIES, DEVICES, AREAS, FLOORS, LABELS }

/** Entities, devices, areas, floors and labels: rename, icon, area, labels, hide or disable. Admins edit; everybody else reads. */
@Composable
fun RegistrySection(client: SystemClient, entities: Map<String, EntityState>, admin: Boolean, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(RegTab.ENTITIES) }
    var filter by remember { mutableStateOf("") }
    val ents = rememberLoader(client, emptyList<RegEntity>()) { client.entities() }
    val devs = rememberLoader(client, emptyList<RegDevice>()) { client.devices() }
    val areas = rememberLoader(client, emptyList<RegArea>()) { client.areas() }
    val floors = rememberLoader(client, emptyList<RegFloor>()) { client.floors() }
    val labels = rememberLoader(client, emptyList<RegLabel>()) { client.labels() }
    var editEntity by remember { mutableStateOf<RegEntity?>(null) }
    var editDevice by remember { mutableStateOf<RegDevice?>(null) }
    var adding by remember { mutableStateOf(false) }
    fun reloadAll() { ents.reload(); devs.reload(); areas.reload(); floors.reload(); labels.reload() }
    fun fail(e: Throwable) = onMessage(e.message ?: "")

    Block(t["registry"], Lucide.FolderTree, actions = {
        if (admin && tab in setOf(RegTab.AREAS, RegTab.FLOORS, RegTab.LABELS)) PillButton(t["add"], { adding = true }, icon = Lucide.Plus)
    }) {
        SegmentedTabs(RegTab.entries, tab, { tab = it }, { t["reg_${it.name.lowercase()}"] })
        if (tab == RegTab.ENTITIES || tab == RegTab.DEVICES) TextFieldRow(t["filter"], filter) { filter = it }
        if (!admin) Muted(t["read_only_admin"])
        val needle = filter.trim()
        when (tab) {
            RegTab.ENTITIES -> {
                ErrorText(ents.error)
                val shown = ents.value.filter { needle.isEmpty() || it.entityId.contains(needle, true) || it.label.contains(needle, true) }.sortedBy { it.entityId }
                shown.take(120).forEach { e ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = admin) { editEntity = e }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(e.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                            Text(e.entityId + (e.areaId?.let { id -> areas.value.firstOrNull { it.id == id }?.name?.let { " · $it" } } ?: ""), fontFamily = mono, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (e.hidden) Text(t["hidden"], style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (e.disabled) Text(t["disabled"], style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                    HairlineDivider()
                }
                if (shown.size > 120) Muted(t["more_results"])
            }
            RegTab.DEVICES -> {
                ErrorText(devs.error)
                devs.value.filter { needle.isEmpty() || it.label.contains(needle, true) || (it.model ?: "").contains(needle, true) }.forEach { d ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = admin) { editDevice = d }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(d.label, style = MaterialTheme.typography.bodyMedium)
                            Text(listOfNotNull(d.manufacturer, d.model, d.areaId?.let { id -> areas.value.firstOrNull { it.id == id }?.name }).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (d.disabled) Text(t["disabled"], style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                    HairlineDivider()
                }
            }
            RegTab.AREAS -> areas.value.forEach { a ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(a.name, style = MaterialTheme.typography.bodyMedium)
                        a.floorId?.let { f -> floors.value.firstOrNull { it.id == f }?.let { Text(it.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
                    }
                    if (admin) {
                        SelectField(t["floor"], listOf("") + floors.value.map { it.id }, a.floorId ?: "", { id -> floors.value.firstOrNull { it.id == id }?.name ?: "—" }, Modifier.weight(1f)) { f ->
                            scope.launch { runCatching { client.updateArea(a.id, SystemClient.patch("floor_id" to f.ifEmpty { null })) }.onSuccess { areas.reload() }.onFailure(::fail) }
                        }
                        PillButton(t["delete"], { scope.launch { runCatching { client.deleteArea(a.id) }.onSuccess { reloadAll() }.onFailure(::fail) } }, style = PillStyle.Danger)
                    }
                }
            }
            RegTab.FLOORS -> floors.value.sortedBy { it.level ?: 0 }.forEach { f ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${f.name}${f.level?.let { " ($it)" } ?: ""}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    if (admin) PillButton(t["delete"], { scope.launch { runCatching { client.deleteFloor(f.id) }.onSuccess { reloadAll() }.onFailure(::fail) } }, style = PillStyle.Danger)
                }
            }
            RegTab.LABELS -> labels.value.forEach { l ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(l.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    if (admin) PillButton(t["delete"], { scope.launch { runCatching { client.deleteLabel(l.id) }.onSuccess { reloadAll() }.onFailure(::fail) } }, style = PillStyle.Danger)
                }
            }
        }
    }

    if (adding) NameDialog(t[when (tab) { RegTab.AREAS -> "new_area"; RegTab.FLOORS -> "new_floor"; else -> "new_label" }], onDismiss = { adding = false }) { name, extra ->
        scope.launch {
            runCatching {
                when (tab) {
                    RegTab.AREAS -> client.createArea(name, null)
                    RegTab.FLOORS -> client.createFloor(name, extra.toIntOrNull())
                    else -> client.createLabel(name, null)
                }
            }.onSuccess { adding = false; reloadAll() }.onFailure(::fail)
        }
    }
    editEntity?.let { e ->
        EntityDialog(e, areas.value, labels.value, onDismiss = { editEntity = null }) { patch ->
            scope.launch { runCatching { client.updateEntity(e.entityId, patch) }.onSuccess { editEntity = null; reloadAll() }.onFailure(::fail) }
        }
    }
    editDevice?.let { d ->
        DeviceDialog(d, areas.value, labels.value, onDismiss = { editDevice = null }) { patch ->
            scope.launch { runCatching { client.updateDevice(d.id, patch) }.onSuccess { editDevice = null; reloadAll() }.onFailure(::fail) }
        }
    }
}

@Composable
private fun NameDialog(title: String, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    val t = LocalStrings.current.p4
    var name by remember { mutableStateOf("") }
    var level by remember { mutableStateOf("") }
    EditorDialog(title, onDismiss, footer = { PillButton(t["save"], { onSave(name.trim(), level) }, enabled = name.isNotBlank()) }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextFieldRow(t["name"], name) { name = it }
            if (title == t["new_floor"]) TextFieldRow(t["level"], level, number = true) { level = it.filter { c -> c.isDigit() || c == '-' } }
        }
    }
}

@Composable
private fun LabelPicker(all: List<RegLabel>, selected: Set<String>, onChange: (Set<String>) -> Unit) {
    val t = LocalStrings.current.p4
    if (all.isEmpty()) return
    Text(t["labels"], style = MaterialTheme.typography.labelMedium)
    all.forEach { l ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(l.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Switch(l.id in selected, { on -> onChange(if (on) selected + l.id else selected - l.id) })
        }
    }
}

@Composable
private fun EntityDialog(e: RegEntity, areas: List<RegArea>, labels: List<RegLabel>, onDismiss: () -> Unit, onSave: (kotlinx.serialization.json.JsonObject) -> Unit) {
    val t = LocalStrings.current.p4
    var name by remember { mutableStateOf(e.name ?: "") }
    var icon by remember { mutableStateOf(e.icon ?: "") }
    var area by remember { mutableStateOf(e.areaId ?: "") }
    var newId by remember { mutableStateOf(e.entityId) }
    var hidden by remember { mutableStateOf(e.hidden) }
    var disabled by remember { mutableStateOf(e.disabled) }
    var picked by remember { mutableStateOf(e.labels.toSet()) }
    EditorDialog(e.label, onDismiss, footer = {
        PillButton(t["save"], {
            val fields = buildList<Pair<String, Any?>> {
                if (name != (e.name ?: "")) add("name" to name.ifBlank { null })
                if (icon != (e.icon ?: "")) add("icon" to icon.ifBlank { null })
                if (area != (e.areaId ?: "")) add("area_id" to area.ifEmpty { null })
                if (hidden != e.hidden) add("hidden_by" to if (hidden) "user" else null)
                if (disabled != e.disabled) add("disabled_by" to if (disabled) "user" else null)
                if (picked != e.labels.toSet()) add("labels" to picked.toList())
                if (newId != e.entityId) add("new_entity_id" to newId)
            }
            onSave(SystemClient.patch(*fields.toTypedArray()))
        })
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextFieldRow(t["name"], name) { name = it }
            TextFieldRow(t["icon"], icon) { icon = it }
            TextFieldRow(t["entity_id"], newId) { newId = it.lowercase() }
            SelectField(t["area"], listOf("") + areas.map { it.id }, area, { id -> areas.firstOrNull { it.id == id }?.name ?: "—" }) { area = it }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text(t["hidden"], Modifier.weight(1f)); Switch(hidden, { hidden = it }) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text(t["disabled"], Modifier.weight(1f)); Switch(disabled, { disabled = it }) }
            if (disabled && !e.disabled) Muted(t["disable_note"])
            if (newId != e.entityId) Muted(t["rename_note"])
            LabelPicker(labels, picked) { picked = it }
        }
    }
}

@Composable
private fun DeviceDialog(d: RegDevice, areas: List<RegArea>, labels: List<RegLabel>, onDismiss: () -> Unit, onSave: (kotlinx.serialization.json.JsonObject) -> Unit) {
    val t = LocalStrings.current.p4
    var name by remember { mutableStateOf(d.nameByUser ?: "") }
    var area by remember { mutableStateOf(d.areaId ?: "") }
    var disabled by remember { mutableStateOf(d.disabled) }
    var picked by remember { mutableStateOf(d.labels.toSet()) }
    EditorDialog(d.label, onDismiss, footer = {
        PillButton(t["save"], {
            val fields = buildList<Pair<String, Any?>> {
                if (name != (d.nameByUser ?: "")) add("name_by_user" to name.ifBlank { null })
                if (area != (d.areaId ?: "")) add("area_id" to area.ifEmpty { null })
                if (disabled != d.disabled) add("disabled_by" to if (disabled) "user" else null)
                if (picked != d.labels.toSet()) add("labels" to picked.toList())
            }
            onSave(SystemClient.patch(*fields.toTypedArray()))
        })
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextFieldRow(t["name"], name) { name = it }
            SelectField(t["area"], listOf("") + areas.map { it.id }, area, { id -> areas.firstOrNull { it.id == id }?.name ?: "—" }) { area = it }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text(t["disabled"], Modifier.weight(1f)); Switch(disabled, { disabled = it }) }
            LabelPicker(labels, picked) { picked = it }
        }
    }
}
