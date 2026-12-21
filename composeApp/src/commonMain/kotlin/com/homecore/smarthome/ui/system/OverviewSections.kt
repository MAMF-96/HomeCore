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
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.system.SystemClient
import com.homecore.smarthome.ui.components.HairlineDivider
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.Switch
import com.homecore.smarthome.ui.dashboard.s
import com.homecore.smarthome.ui.editor.EditorDialog
import com.homecore.smarthome.ui.editor.SelectField
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.strings.p5
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.lng(k: String) = (this[k] as? JsonPrimitive)?.longOrNull
private fun JsonObject.obj(k: String) = this[k] as? JsonObject ?: JsonObject(emptyMap())

/** Server health, repairs and the update check. */
@Composable
fun OverviewSection(client: SystemClient, hub: HubApi, entities: Map<String, EntityState>, admin: Boolean, isServer: Boolean, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val scope = rememberCoroutineScope()
    if (!isServer) {
        Block(t["section_overview"], Lucide.Server) {
            KeyValue(t["entities"], entities.size.toString())
            Muted(t["local_hub_note"])
        }
        return
    }
    if (!admin) {
        Block(t["section_overview"], Lucide.Server) { Muted(t["admin_only"]) }
        return
    }
    val health = rememberLoader(hub, JsonObject(emptyMap())) { client.health() }
    val repairs = rememberLoader(hub, emptyList<com.homecore.smarthome.system.RepairInfo>()) { client.repairs() }
    val update = rememberLoader(hub, null as com.homecore.smarthome.system.UpdateInfo?) { client.update() }

    Block(t["health"], Lucide.Activity, actions = { PillButton(t["refresh"], { health.reload(); repairs.reload(); update.reload() }, icon = Lucide.RefreshCw, style = PillStyle.Ghost) }) {
        ErrorText(health.error)
        val h = health.value
        val core = h.obj("homecore")
        KeyValue(t["version"], core.str("version") ?: "—")
        KeyValue(t["uptime"], core.lng("uptime_seconds")?.let(::formatUptime) ?: "—")
        KeyValue(t["memory"], "${core.lng("memory_used_mb") ?: 0} / ${core.lng("memory_max_mb") ?: 0} MB")
        KeyValue(t["time_zone"], core.str("time_zone") ?: "—")
        val rec = h.obj("recorder")
        KeyValue(t["database"], rec.lng("db_bytes")?.let(::formatBytes) ?: t["off"])
        val ents = h.obj("entities")
        KeyValue(t["entities"], "${ents.lng("states") ?: 0} / ${ents.lng("registered") ?: 0}")
        KeyValue(t["sessions"], (h["sessions"] as? JsonPrimitive)?.content ?: "—")
        val bk = h.obj("backup")
        KeyValue(t["last_backup"], formatTime(bk.str("last_at")))
        HairlineDivider(Modifier.padding(vertical = 4.dp))
        val integrations = (h["integrations"] as? JsonArray)?.map { it.jsonObject }.orEmpty()
        if (integrations.isEmpty()) Muted(t["no_integrations"])
        integrations.forEach { i ->
            val state = i.str("health") ?: "stopped"
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(when (state) { "online" -> HomeColors.Mint; "failed" -> HomeColors.Coral; else -> HomeColors.Amber })
                Text(i.str("name") ?: i.str("id") ?: "", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text("${i.lng("devices") ?: 0} · ${t["integration_$state"]}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    Block(t["repairs"], Lucide.Wrench) {
        ErrorText(repairs.error)
        if (repairs.value.isEmpty()) Muted(t["no_repairs"])
        repairs.value.forEach { r ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(if (r.severity == "error" || r.severity == "critical") HomeColors.Coral else HomeColors.Amber)
                Column(Modifier.weight(1f)) {
                    Text(t["repair_${r.key}"].let { if (it == "repair_${r.key}") r.key.replace('_', ' ') else it } + (r.subject?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodyMedium)
                    r.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                if (admin && isServer && r.key == "integration_failed") PillButton(LocalStrings.current.p5["retry"], {
                    scope.launch {
                        runCatching { hub.command("repairs/fix", kotlinx.serialization.json.JsonObject(mapOf("issue_id" to JsonPrimitive(r.id), "action" to JsonPrimitive("retry")))) }
                            .onSuccess { repairs.reload() }.onFailure { onMessage(it.message ?: "") }
                    }
                }, icon = Lucide.RotateCcw, style = PillStyle.Outline)
                PillButton(if (r.ignored) t["unignore"] else t["ignore"], { scope.launch { runCatching { client.ignoreRepair(r.id, !r.ignored) }.onSuccess { repairs.reload() }.onFailure { onMessage(it.message ?: "") } } }, style = PillStyle.Ghost)
            }
        }
    }

    Block(t["updates"], Lucide.Download) {
        val u = update.value
        ErrorText(update.error)
        if (u != null) {
            KeyValue(t["installed_version"], u.installed ?: "—")
            KeyValue(t["latest_version"], if (u.enabled) u.latest ?: "—" else t["off"])
            if (u.updateAvailable) Text(t["update_available"] + (u.title?.let { ": $it" } ?: ""), color = HomeColors.Amber, style = MaterialTheme.typography.bodyMedium)
            u.error?.let { ErrorText(it) }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(t["check_updates"], Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(u.enabled, { on -> scope.launch { runCatching { client.configureUpdate(on, null) }.onSuccess { update.reload() }.onFailure { onMessage(it.message ?: "") } } })
            }
            Muted(t["update_privacy"])
            if (u.enabled) PillButton(t["check_now"], { scope.launch { runCatching { client.checkUpdate() }.onSuccess { update.reload() }.onFailure { onMessage(it.message ?: "") } } }, icon = Lucide.RefreshCw, style = PillStyle.Outline)
        }
    }
}

/** The notification list (persistent notifications), the push targets and the delivery notes. */
@Composable
fun NotificationsSection(client: SystemClient, hub: HubApi, entities: Map<String, EntityState>, admin: Boolean, isServer: Boolean, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val scope = rememberCoroutineScope()
    val notes = remember(entities) { persistentNotifications(entities) }
    Block(t["notifications"], Lucide.Bell, actions = {
        if (notes.isNotEmpty()) PillButton(t["dismiss_all"], { scope.launch { runCatching { hub.callService("persistent_notification", "dismiss_all") }.onFailure { onMessage(it.message ?: "") } } }, style = PillStyle.Ghost)
    }) {
        if (notes.isEmpty()) Muted(t["no_notifications"])
        notes.forEach { n ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    n.title?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                    Text(n.message, style = MaterialTheme.typography.bodyMedium)
                    Text(formatTime(n.createdAt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                PillButton(t["dismiss"], { scope.launch { runCatching { hub.callService("persistent_notification", "dismiss", JsonObject(mapOf("notification_id" to JsonPrimitive(n.id)))) }.onFailure { onMessage(it.message ?: "") } } }, style = PillStyle.Ghost)
            }
        }
    }
    if (isServer && admin) NotifyTargetsBlock(client, onMessage)
    Block(t["push_notes"], Lucide.Smartphone) { Muted(t["push_note_text"]) }
}

data class Note(val id: String, val title: String?, val message: String, val createdAt: String)

fun persistentNotifications(entities: Map<String, EntityState>): List<Note> =
    entities.values.filter { it.entityId.startsWith("persistent_notification.") }
        .map { Note(it.entityId.substringAfter('.'), it.attributes.s("title"), it.attributes.s("message") ?: "", it.attributes.s("created_at") ?: "") }
        .sortedByDescending { it.createdAt }

@Composable
private fun NotifyTargetsBlock(client: SystemClient, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val scope = rememberCoroutineScope()
    val targets = rememberLoader(client, emptyList<com.homecore.smarthome.system.NotifyTargetInfo>()) { client.notifyTargets() }
    var editing by remember { mutableStateOf<com.homecore.smarthome.system.NotifyTargetInfo?>(null) }
    var creating by remember { mutableStateOf(false) }
    Block(t["notify_targets"], Lucide.Send, actions = { PillButton(t["add"], { creating = true }, icon = Lucide.Plus) }) {
        ErrorText(targets.error)
        if (targets.value.isEmpty()) Muted(t["no_targets"])
        targets.value.forEach { tg ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("notify.${tg.name}" + if (tg.default) " · ${t["default"]}" else "", style = MaterialTheme.typography.bodyMedium)
                    Text(t["kind_${tg.kind}"], style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                PillButton(t["test"], { scope.launch { runCatching { client.testNotifyTarget(tg.name) }.onSuccess { onMessage(t["test_sent"]) }.onFailure { onMessage(it.message ?: "") } } }, style = PillStyle.Outline)
                PillButton(t["edit"], { editing = tg }, style = PillStyle.Ghost)
                PillButton(t["delete"], { scope.launch { runCatching { client.deleteNotifyTarget(tg.name) }.onSuccess { targets.reload() }.onFailure { onMessage(it.message ?: "") } } }, style = PillStyle.Danger)
            }
        }
    }
    if (creating || editing != null) NotifyTargetDialog(editing, onDismiss = { creating = false; editing = null }) { name, kind, opts, default ->
        scope.launch {
            runCatching { client.saveNotifyTarget(name, kind, opts, default) }.onSuccess { creating = false; editing = null; targets.reload() }.onFailure { onMessage(it.message ?: "") }
        }
    }
}

private val KIND_FIELDS = mapOf(
    "email" to listOf("host", "port", "security", "username", "password", "from", "to"),
    "webhook" to listOf("url", "token"),
    "ntfy" to listOf("server", "topic", "token"),
    "telegram" to listOf("bot_token", "chat_id"),
)

@Composable
private fun NotifyTargetDialog(existing: com.homecore.smarthome.system.NotifyTargetInfo?, onDismiss: () -> Unit, onSave: (String, String, Map<String, String>, Boolean) -> Unit) {
    val t = LocalStrings.current.p4
    var name by remember { mutableStateOf(existing?.name ?: "") }
    var kind by remember { mutableStateOf(existing?.kind ?: "webhook") }
    val values = remember { mutableStateOf(existing?.options ?: emptyMap()) }
    var default by remember { mutableStateOf(existing?.default ?: false) }
    EditorDialog(t["notify_target"], onDismiss, footer = {
        PillButton(t["save"], { onSave(name.trim(), kind, values.value.filterKeys { it in KIND_FIELDS.getValue(kind) }.filterValues { it.isNotEmpty() }, default) }, enabled = name.isNotBlank())
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextFieldRow(t["name_id"], name) { if (existing == null) name = it.lowercase().filter { c -> c.isLetterOrDigit() || c == '_' } }
            SelectField(t["kind"], KIND_FIELDS.keys.toList(), kind, { t["kind_$it"] }) { kind = it }
            KIND_FIELDS.getValue(kind).forEach { f ->
                TextFieldRow(t["field_$f"], values.value[f].orEmpty()) { v -> values.value = values.value + (f to v) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t["default_target"], Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(default, { default = it })
            }
            if (kind == "email") Muted(t["smtp_note"])
            Muted(t["secrets_note"])
        }
    }
}
