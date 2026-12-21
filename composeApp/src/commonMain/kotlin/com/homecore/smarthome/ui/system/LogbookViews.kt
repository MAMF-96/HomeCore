package com.homecore.smarthome.ui.system

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.platform.currentTimeMillis
import com.homecore.smarthome.system.LogEntry
import com.homecore.smarthome.system.SystemClient
import com.homecore.smarthome.ui.LocalAppContainer
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.IconTile
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.dashboard.domainColor
import com.homecore.smarthome.ui.dashboard.iconFor
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.P4Strings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.theme.Lucide
import kotlinx.coroutines.flow.catch
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.time.Duration.Companion.hours

private val RANGES = listOf(1, 6, 24, 168)

/** How an entry reads: "Lamp turned on", "Door changed to open", "Morning triggered". */
fun logSentence(e: LogEntry, t: P4Strings): String {
    val name = e.name ?: e.entityId ?: ""
    val verb = e.message
    return when {
        verb != null -> "$name ${t["log_$verb"].let { if (it == "log_$verb") verb else it }}"
        e.state == "on" -> "$name ${t["turned_on"]}"
        e.state == "off" -> "$name ${t["turned_off"]}"
        e.state == "unavailable" -> "$name ${t["became_unavailable"]}"
        else -> "$name ${t["changed_to"]} ${e.state}"
    }
}

/** The logbook: entries since a chosen range, a name filter and live additions. */
@Composable
fun LogbookSection(client: SystemClient, hub: HubApi, entities: Map<String, EntityState>) {
    val t = LocalStrings.current.p4
    var hours by remember { mutableStateOf(24) }
    var filter by remember { mutableStateOf("") }
    val live = remember(hub, hours) { mutableStateListOf<LogEntry>() }
    val loader = rememberLoader(listOf(hub, hours), emptyList<LogEntry>()) {
        live.clear()
        client.logbook(Instant.fromEpochMilliseconds(currentTimeMillis()).minus(hours.hours).toString(), limit = 500)
    }
    LaunchedEffect(hub, hours) {
        hub.subscribe("logbook/subscribe").catch { }.collect { ev ->
            val o = ev
            live.add(0, LogEntry((o["when"] as? JsonPrimitive)?.doubleOrNull ?: 0.0, o.s("entity_id"), o.s("name"), o.s("domain"), o.s("state"), o.s("message"), o.s("source")))
            if (live.size > 200) live.removeAt(live.lastIndex)
        }
    }
    val all = (live.toList() + loader.value.sortedByDescending { it.whenSec }).filter { filter.isBlank() || (it.name ?: it.entityId ?: "").contains(filter, ignoreCase = true) }
    Block(t["logbook"], Lucide.ScrollText) {
        SegmentedTabs(RANGES, hours, { hours = it }, { t["range_$it"] })
        TextFieldRow(t["filter"], filter) { filter = it }
        ErrorText(loader.error)
        if (all.isEmpty() && !loader.loading) Muted(t["no_events"])
        LogbookList(all.take(300), entities)
    }
}

private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

@Composable
fun LogbookList(entries: List<LogEntry>, entities: Map<String, EntityState>, modifier: Modifier = Modifier) {
    val t = LocalStrings.current.p4
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        entries.forEach { e ->
            val domain = e.domain ?: e.entityId?.substringBefore('.') ?: ""
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                IconTile(iconFor(null, e.entityId ?: "$domain.x"), domainColor(domain), size = 30.dp, iconSize = 15.dp, radius = 8.dp)
                Text(logSentence(e, t), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(formatClock(e.whenSec), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Dashboard card `logbook`: the latest entries (of `entities` when given) of the last `hours_to_show`. */
@Composable
fun LogbookCard(card: JsonObject, modifier: Modifier = Modifier) {
    val t = LocalStrings.current.p4
    val c = LocalAppContainer.current
    val hub by (c?.hub ?: return).collectAsState()
    val client = remember(hub) { SystemClient { type, body -> hub.command(type, body) } }
    val ids = (card["entities"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content ?: (it as? JsonObject)?.s("entity") }
    val hours = (card["hours_to_show"] as? JsonPrimitive)?.doubleOrNull?.toInt()?.coerceIn(1, 744) ?: 24
    val loader = rememberLoader(listOf(hub, ids, hours), emptyList<LogEntry>()) {
        client.logbook(Instant.fromEpochMilliseconds(currentTimeMillis()).minus(hours.hours).toString(), entityIds = ids?.takeIf { it.isNotEmpty() }, limit = 8)
    }
    GlassPanel(modifier.fillMaxWidth()) {
        Column {
            com.homecore.smarthome.ui.components.CardTitle(card.s("title") ?: t["logbook"], icon = Lucide.ScrollText)
            if (hub.kind != "server") Muted(t["needs_server"])
            else if (loader.error != null) ErrorText(loader.error)
            else if (loader.value.isEmpty() && !loader.loading) Muted(t["no_events"])
            else LogbookList(loader.value.take(8), hub.entities.value, Modifier.padding(top = 8.dp))
        }
    }
}
