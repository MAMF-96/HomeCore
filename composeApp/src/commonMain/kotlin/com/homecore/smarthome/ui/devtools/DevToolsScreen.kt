package com.homecore.smarthome.ui.devtools

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.hub.HubEvent
import com.homecore.smarthome.ui.automation.ServiceField
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.PageHeader
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p3
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import com.homecore.smarthome.yaml.Yaml
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** Developer tools: States (filter, set), Actions (call, response), Template (live render), Events (fire, listen). */
@Composable
fun DevToolsScreen(hub: HubApi, entities: Map<String, EntityState>, expanded: Boolean) {
    val p3 = LocalStrings.current.p3
    var tab by remember { mutableStateOf("states") }
    // Writes (set state, call a service, fire an event) need an admin on a server; reading and rendering do not.
    var admin by remember(hub) { mutableStateOf(true) }
    LaunchedEffect(hub) { admin = runCatching { hub.isAdmin() }.getOrDefault(false) }
    Column(Modifier.fillMaxSize().padding(horizontal = if (expanded) 28.dp else 16.dp)) {
        PageHeader(p3.developerTools, modifier = Modifier.padding(top = if (expanded) 24.dp else 12.dp))
        SegmentedTabs(listOf("states", "services", "template", "events"), tab, { tab = it }, {
            when (it) { "states" -> p3.states; "services" -> p3.services; "template" -> p3.template; else -> p3.events }
        }, modifier = Modifier.padding(vertical = 8.dp), icon = { when (it) { "states" -> Lucide.ListOrdered; "services" -> Lucide.Play; "template" -> Lucide.Braces; else -> Lucide.Zap } })
        when (tab) {
            "states" -> StatesTab(hub, entities, admin)
            "services" -> ServicesTab(hub, admin)
            "template" -> TemplateTab(hub, entities)
            else -> EventsTab(hub, admin)
        }
    }
}

private fun yamlObject(text: String): JsonObject =
    if (text.isBlank()) JsonObject(emptyMap()) else Yaml.parseAny(text) as? JsonObject ?: throw IllegalArgumentException("Expected a mapping")

@Composable
private fun Output(text: String?, error: Boolean = false) {
    if (text == null) return
    GlassPanel(Modifier.fillMaxWidth().padding(top = 8.dp), contentPadding = 10.dp) {
        Text(text, fontFamily = mono, style = MaterialTheme.typography.bodySmall, color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("devtools-output"))
    }
}

/** The States rows matching [filter] (entity id, state or attributes), sorted by entity id. */
private fun filterStates(filter: String, entities: Map<String, EntityState>): List<EntityState> {
    val q = filter.trim().lowercase()
    return entities.values.filter { q.isEmpty() || it.entityId.contains(q) || it.state.lowercase().contains(q) || it.attributes.toString().lowercase().contains(q) }.sortedBy { it.entityId }
}

@OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
private fun StatesTab(hub: HubApi, entities: Map<String, EntityState>, admin: Boolean) {
    val p3 = LocalStrings.current.p3
    val scope = rememberCoroutineScope()
    var filter by remember { mutableStateOf("") }
    var entityId by remember { mutableStateOf("") }
    var state by remember { mutableStateOf("") }
    var attrs by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    // Filtering a large entity list runs off the main thread; the filter text waits 300 ms for the user to stop typing.
    val currentEntities by rememberUpdatedState(entities)
    var rows by remember { mutableStateOf<List<EntityState>>(emptyList()) }
    LaunchedEffect(Unit) {
        combine(snapshotFlow { filter }.debounce(300), snapshotFlow { currentEntities }) { f, e -> f to e }
            .mapLatest { (f, e) -> withContext(Dispatchers.Default) { filterStates(f, e) } }
            .collect { rows = it }
    }
    Column {
        if (admin) GlassPanel(Modifier.fillMaxWidth(), contentPadding = 12.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TextFieldRow(p3.entity, entityId, Modifier.fillMaxWidth().testTag("state-entity")) { entityId = it.trim() }
                TextFieldRow(p3.state, state, Modifier.fillMaxWidth().testTag("state-value")) { state = it }
                TextFieldRow(p3.attributes, attrs, multiline = true) { attrs = it }
                PillButton(p3.setState, {
                    scope.launch {
                        result = runCatching { hub.setState(entityId, state, yamlObject(attrs)) }.fold({ "✓ $entityId = $state" to false }, { (it.message ?: "Error") to true })
                    }
                }, enabled = entityId.contains('.') && state.isNotEmpty(), modifier = Modifier.testTag("set-state"))
                result?.let { Output(it.first, it.second) }
            }
        }
        TextFieldRow(p3.filterEntities, filter, Modifier.fillMaxWidth().padding(top = 8.dp)) { filter = it }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(rows, key = { it.entityId }) { st ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable {
                        entityId = st.entityId; state = st.state; attrs = if (st.attributes.isEmpty()) "" else Yaml.encode(st.attributes)
                    }.padding(vertical = 6.dp, horizontal = 4.dp),
                ) {
                    Text(st.entityId, Modifier.weight(1f), fontFamily = mono, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(st.state, Modifier.weight(0.6f), fontFamily = mono, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(st.attributes.keys.joinToString(", "), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ServicesTab(hub: HubApi, admin: Boolean) {
    val p3 = LocalStrings.current.p3
    val scope = rememberCoroutineScope()
    var services by remember { mutableStateOf<List<String>>(emptyList()) }
    var service by remember { mutableStateOf("") }
    var data by remember { mutableStateOf("") }
    var response by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    LaunchedEffect(hub) { services = runCatching { hub.services() }.getOrDefault(emptyMap()).flatMap { (d, s) -> s.map { "$d.$it" } }.sorted() }
    if (!admin) {
        Text(p3.adminRequired, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        ServiceField(p3.service, service, services) { service = it.trim() }
        TextFieldRow(p3.serviceData, data, Modifier.fillMaxWidth().testTag("service-data"), multiline = true) { data = it }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton(p3.callService, {
                scope.launch {
                    result = runCatching {
                        val r = hub.callService(service.substringBefore('.'), service.substringAfter('.'), yamlObject(data), returnResponse = response)
                        "✓ $service" + (r?.let { "\n" + Yaml.encode(it) } ?: "")
                    }.fold({ it to false }, { (it.message ?: "Error") to true })
                }
            }, enabled = service.contains('.'), icon = Lucide.Play, modifier = Modifier.testTag("call-service"))
            PillButton(p3.response + if (response) " ✓" else "", { response = !response }, style = if (response) PillStyle.Primary else PillStyle.Outline)
        }
        result?.let { Output(it.first, it.second) }
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun TemplateTab(hub: HubApi, entities: Map<String, EntityState>) {
    val p3 = LocalStrings.current.p3
    var template by remember { mutableStateOf("{{ states | count }} entities\n{% for s in states | selectattr('state', 'eq', 'on') %}{{ s.entity_id }} {% endfor %}") }
    var out by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    // Read inside snapshotFlow, so a change of the entities (not only of the template text) renders again.
    val currentEntities by rememberUpdatedState(entities)
    LaunchedEffect(hub) {
        snapshotFlow { template to currentEntities }.debounce(300).collectLatest { (t, _) ->
            out = runCatching { hub.renderTemplate(t) }.fold({ it to false }, { (it.message ?: "Error") to true })
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Text(p3.templateHint + " " + p3.sandboxNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextFieldRow(p3.template, template, Modifier.fillMaxWidth().heightIn(min = 160.dp).testTag("template-input"), multiline = true) { template = it }
        out?.let { Output(it.first, it.second) }
    }
}

@Composable
private fun EventsTab(hub: HubApi, admin: Boolean) {
    val p3 = LocalStrings.current.p3
    val scope = rememberCoroutineScope()
    var type by remember { mutableStateOf("homecore_test") }
    var data by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var listenType by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var listenError by remember { mutableStateOf<String?>(null) }
    val seen = remember { mutableStateListOf<HubEvent>() }
    Column(Modifier.fillMaxSize()) {
        if (admin) GlassPanel(Modifier.fillMaxWidth(), contentPadding = 12.dp) {
            Column {
                TextFieldRow(p3.eventType, type, Modifier.fillMaxWidth().testTag("event-type")) { type = it.trim() }
                TextFieldRow(p3.eventData, data, multiline = true) { data = it }
                PillButton(p3.fireEvent, {
                    scope.launch { result = runCatching { hub.fireEvent(type, yamlObject(data)) }.fold({ "✓ $type" to false }, { (it.message ?: "Error") to true }) }
                }, enabled = type.isNotBlank(), icon = Lucide.Send, modifier = Modifier.padding(top = 6.dp).testTag("fire-event"))
                result?.let { Output(it.first, it.second) }
            }
        }
        Row(Modifier.padding(top = 10.dp)) {
            TextFieldRow("${p3.eventType} (* = all)", listenType, Modifier.weight(1f)) { listenType = it.trim() }
            Spacer(Modifier.width(8.dp))
            PillButton(if (job == null) p3.startListening else p3.stopListening, {
                if (job != null) { job?.cancel(); job = null } else {
                    seen.clear()
                    listenError = null
                    job = scope.launch {
                        val self = coroutineContext[Job]
                        try {
                            hub.events(listenType.takeUnless { it.isBlank() || it == "*" }).collect { e ->
                                seen.add(0, e); if (seen.size > 100) seen.removeAt(seen.size - 1)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            listenError = e.message ?: e::class.simpleName ?: "Error"
                        } finally {
                            // Ended (error, or the server closed the subscription): the listen button shows "start" again.
                            if (job === self) job = null
                        }
                    }
                }
            }, style = if (job == null) PillStyle.Primary else PillStyle.Danger, modifier = Modifier.padding(top = 8.dp).testTag("listen"))
        }
        if (job != null) Text("${p3.listeningTo} ${listenType.ifBlank { "*" }}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        listenError?.let { Output(it, error = true) }
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            items(seen.size) { i ->
                val e = seen[i]
                Column(Modifier.padding(vertical = 4.dp)) {
                    Text("${e.type}  ·  ${e.timeFired.take(23).replace('T', ' ')}", fontFamily = mono, style = MaterialTheme.typography.bodySmall)
                    Text(e.data.toString(), fontFamily = mono, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
