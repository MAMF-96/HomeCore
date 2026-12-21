package com.homecore.smarthome.ui.system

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
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.system.SystemClient
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.dashboard.s
import com.homecore.smarthome.ui.editor.EditorDialog
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.theme.Lucide
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull

/** Markers for the people, phones and zones in [entities] (only what carries coordinates, so privacy filtering stays on the server). */
fun presenceMarkers(entities: Map<String, EntityState>, includeTrackers: Boolean = true): List<MapMarker> = entities.values.mapNotNull { st ->
    val lat = st.attributes.num("latitude") ?: return@mapNotNull null
    val lon = st.attributes.num("longitude") ?: return@mapNotNull null
    val name = st.attributes.s("friendly_name") ?: st.entityId
    when (st.entityId.substringBefore('.')) {
        "zone" -> MapMarker(st.entityId, name, lat, lon, if (st.entityId == "zone.home") MapMarker.Kind.HOME else MapMarker.Kind.ZONE, st.attributes.num("radius") ?: 0.0)
        "person" -> MapMarker(st.entityId, name, lat, lon, MapMarker.Kind.PERSON)
        "device_tracker" -> if (includeTrackers) MapMarker(st.entityId, name, lat, lon, MapMarker.Kind.TRACKER) else null
        else -> null
    }
}

/** Persons, zones and the map. */
@Composable
fun PresenceSection(client: SystemClient, hub: HubApi, entities: Map<String, EntityState>, admin: Boolean, container: AppContainer?, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val scope = rememberCoroutineScope()
    val zones = rememberLoader(hub, emptyList<JsonObject>()) { (hub.command("homecore/zones/list") as JsonArray).map { it.jsonObject } }
    val persons = rememberLoader(hub, emptyList<JsonObject>()) { (hub.command("homecore/persons/list") as JsonArray).map { it.jsonObject } }
    val markers = remember(entities) { presenceMarkers(entities) }
    var editZone by remember { mutableStateOf<JsonObject?>(null) }
    var newZone by remember { mutableStateOf(false) }
    var newPerson by remember { mutableStateOf(false) }

    Block(t["map"], Lucide.MapPin) {
        if (markers.isEmpty()) Muted(t["no_locations"]) else MapView(markers, container)
        Muted(t["location_privacy"])
    }
    Block(t["persons"], Lucide.Smartphone, actions = { if (admin) PillButton(t["add"], { newPerson = true }, icon = Lucide.Plus) }) {
        ErrorText(persons.error)
        if (persons.value.isEmpty()) Muted(t["no_persons"])
        persons.value.forEach { p ->
            val id = p.str("id") ?: return@forEach
            val st = entities["person.$id"]
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(p.str("name") ?: id, style = MaterialTheme.typography.bodyMedium)
                    Text((st?.state ?: "unknown").let { s -> if (s == "home") t["home"] else if (s == "not_home") t["away"] else s } + ((p["device_trackers"] as? JsonArray)?.size?.let { " · $it ${t["devices_short"]}" } ?: ""), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (admin) PillButton(t["delete"], { scope.launch { runCatching { hub.command("homecore/persons/delete", JsonObject(mapOf("person_id" to JsonPrimitive(id)))) }.onSuccess { persons.reload() }.onFailure { onMessage(it.message ?: "") } } }, style = PillStyle.Danger)
            }
        }
    }
    Block(t["zones"], Lucide.MapPin, actions = { if (admin) PillButton(t["add"], { newZone = true }, icon = Lucide.Plus) }) {
        ErrorText(zones.error)
        zones.value.forEach { z ->
            val id = z.str("id") ?: return@forEach
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(z.str("name") ?: id, style = MaterialTheme.typography.bodyMedium)
                    Text("${one(z.num("radius") ?: 0.0)} m", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (admin) {
                    PillButton(t["edit"], { editZone = z }, style = PillStyle.Ghost)
                    if (id != "home") PillButton(t["delete"], { scope.launch { runCatching { hub.command("homecore/zones/delete", JsonObject(mapOf("zone_id" to JsonPrimitive(id)))) }.onSuccess { zones.reload() }.onFailure { onMessage(it.message ?: "") } } }, style = PillStyle.Danger)
                }
            }
        }
    }
    if (newZone || editZone != null) ZoneDialog(editZone, onDismiss = { newZone = false; editZone = null }) { body ->
        scope.launch {
            val type = if (editZone == null) "homecore/zones/create" else "homecore/zones/update"
            runCatching { hub.command(type, body) }.onSuccess { newZone = false; editZone = null; zones.reload() }.onFailure { onMessage(it.message ?: "") }
        }
    }
    if (newPerson) PersonDialog(entities, onDismiss = { newPerson = false }) { body ->
        scope.launch { runCatching { hub.command("homecore/persons/create", body) }.onSuccess { newPerson = false; persons.reload() }.onFailure { onMessage(it.message ?: "") } }
    }
}

@Composable
private fun ZoneDialog(existing: JsonObject?, onDismiss: () -> Unit, onSave: (JsonObject) -> Unit) {
    val t = LocalStrings.current.p4
    var name by remember { mutableStateOf(existing?.str("name") ?: "") }
    var lat by remember { mutableStateOf(existing?.num("latitude")?.toString() ?: "") }
    var lon by remember { mutableStateOf(existing?.num("longitude")?.toString() ?: "") }
    var radius by remember { mutableStateOf(existing?.num("radius")?.let(::one) ?: "100") }
    val ok = name.isNotBlank() && lat.toDoubleOrNull() != null && lon.toDoubleOrNull() != null && radius.toDoubleOrNull() != null
    EditorDialog(t["zone"], onDismiss, footer = {
        PillButton(t["save"], {
            onSave(JsonObject(buildMap {
                existing?.str("id")?.let { put("zone_id", JsonPrimitive(it)) }
                put("name", JsonPrimitive(name)); put("latitude", JsonPrimitive(lat.toDouble())); put("longitude", JsonPrimitive(lon.toDouble())); put("radius", JsonPrimitive(radius.toDouble()))
            }))
        }, enabled = ok)
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextFieldRow(t["name"], name) { name = it }
            TextFieldRow(t["latitude"], lat, number = true) { lat = it }
            TextFieldRow(t["longitude"], lon, number = true) { lon = it }
            TextFieldRow(t["radius_m"], radius, number = true) { radius = it }
        }
    }
}

@Composable
private fun PersonDialog(entities: Map<String, EntityState>, onDismiss: () -> Unit, onSave: (JsonObject) -> Unit) {
    val t = LocalStrings.current.p4
    var name by remember { mutableStateOf("") }
    var trackers by remember { mutableStateOf(setOf<String>()) }
    val all = remember(entities) { entities.keys.filter { it.startsWith("device_tracker.") }.sorted() }
    EditorDialog(t["person"], onDismiss, footer = {
        PillButton(t["save"], { onSave(JsonObject(mapOf("name" to JsonPrimitive(name), "device_trackers" to JsonArray(trackers.map(::JsonPrimitive))))) }, enabled = name.isNotBlank())
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextFieldRow(t["name"], name) { name = it }
            Text(t["trackers"], style = MaterialTheme.typography.labelMedium)
            if (all.isEmpty()) Muted(t["no_trackers"])
            all.forEach { id ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(id, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    com.homecore.smarthome.ui.components.Switch(id in trackers, { on -> trackers = if (on) trackers + id else trackers - id })
                }
            }
        }
    }
}
