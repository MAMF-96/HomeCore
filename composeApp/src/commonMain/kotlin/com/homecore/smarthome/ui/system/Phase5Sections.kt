package com.homecore.smarthome.ui.system

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.ui.assist.AutomationDrafts
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.components.Switch
import com.homecore.smarthome.ui.strings.ArStrings
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p5
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.flag(k: String): Boolean = (this[k] as? JsonPrimitive)?.booleanOrNull == true
private fun JsonElement?.objects(): List<JsonObject> = (this as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
private fun obj(vararg p: Pair<String, Any?>): JsonObject = JsonObject(p.associate { (k, v) ->
    k to when (v) { null -> JsonNull; is JsonElement -> v; is Boolean -> JsonPrimitive(v); is Number -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) }
})

// ---------------------------------------------------------------------- Assist

/** Assist: language, which entities it may control (admins change it), and the Wyoming speech services. */
@Composable
fun AssistSection(hub: HubApi, admin: Boolean, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p5
    val scope = rememberCoroutineScope()
    val settings = rememberLoader(hub to admin, null as JsonObject?) { if (admin) hub.command("assist/settings/get", JsonObject(emptyMap())) as? JsonObject else null }
    val exposure = rememberLoader(hub, emptyList<JsonObject>()) { hub.command("assist/expose/list", JsonObject(emptyMap())).objects() }
    var filter by remember { mutableStateOf("") }
    fun save(patch: JsonObject) = scope.launch {
        runCatching { hub.command("assist/settings/set", obj("settings" to patch)) }.onSuccess { settings.reload(); onMessage(t["saved"]) }.onFailure { onMessage(it.message ?: "") }
    }

    Block(t["assist_settings"], Lucide.Bot) {
        Muted(t["exposure_note"])
        if (!admin) Muted(t["admin_only"])
        settings.value?.let { s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t["default_language"], Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                SegmentedTabs(listOf("en", "ar"), s.str("default_language") ?: "en", { save(obj("default_language" to it)) }, { t["lang_$it"] })
            }
        }
        ErrorText(settings.error)
    }

    if (admin) settings.value?.let { s ->
        Block(t["speech_services"], Lucide.Volume2) {
            Muted(t["wyoming_note"])
            WyomingEditor(t["stt"], s["stt"] as? JsonObject) { save(obj("stt" to it)) }
            WyomingEditor(t["tts"], s["tts"] as? JsonObject) { save(obj("tts" to it)) }
        }
    }

    Block(t["exposure"], Lucide.Eye) {
        OutlinedTextField(filter, { filter = it }, placeholder = { Text(t["search"]) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        ErrorText(exposure.error)
        val rows = exposure.value.filter { filter.isBlank() || (it.str("entity_id") + " " + it.str("name")).contains(filter, ignoreCase = true) }
        Column(Modifier.heightIn(max = 520.dp)) {
            rows.take(60).forEach { e ->
                val id = e.str("entity_id") ?: return@forEach
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(e.str("name") ?: id, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(id + if (e.flag("needs_confirmation")) " · " + t["needs_confirmation"] else "", fontFamily = mono, style = MaterialTheme.typography.bodySmall,
                            color = if (e.flag("needs_confirmation")) HomeColors.Amber else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    Switch(e.flag("exposed"), { on ->
                        scope.launch {
                            runCatching { hub.command("assist/expose/set", obj("entity_ids" to JsonArray(listOf(JsonPrimitive(id))), "exposed" to on)) }
                                .onSuccess { exposure.reload() }.onFailure { onMessage(it.message ?: "") }
                        }
                    }, enabled = admin)
                }
            }
        }
    }
}

@Composable
private fun WyomingEditor(title: String, current: JsonObject?, onSave: (JsonElement) -> Unit) {
    val t = LocalStrings.current.p5
    var host by remember(current) { mutableStateOf(current?.str("host").orEmpty()) }
    var port by remember(current) { mutableStateOf((current?.get("port") as? JsonPrimitive)?.intOrNull?.toString().orEmpty()) }
    var voice by remember(current) { mutableStateOf(current?.str("voice").orEmpty()) }
    Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(host, { host = it }, label = { Text(t["host"]) }, singleLine = true, modifier = Modifier.weight(2f))
        OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text(t["port"]) }, singleLine = true, modifier = Modifier.width(110.dp))
        OutlinedTextField(voice, { voice = it }, label = { Text(t["voice"]) }, singleLine = true, modifier = Modifier.weight(1.5f))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PillButton(t["save"], { onSave(obj("host" to host.trim(), "port" to (port.toIntOrNull() ?: 0), "voice" to voice.trim().ifEmpty { null })) }, enabled = host.isNotBlank() && port.isNotBlank(), style = PillStyle.Outline)
        if (current != null) PillButton(t["remove"], { onSave(JsonNull) }, style = PillStyle.Ghost)
    }
}

// ---------------------------------------------------------------------- plugins

/** A plugin's permissions, waiting for the admin's approval; [approve] installs it with exactly these. */
private class PendingConsent(val name: String, val permissions: List<String>, val approve: (Set<String>) -> Unit)

/** The permissions a plugin asks for, shown before anything is installed or updated. Nothing is granted by default. */
@Composable
private fun ConsentDialog(pending: PendingConsent?, onDismiss: () -> Unit) {
    val t = LocalStrings.current.p5
    if (pending == null) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t.fmt("consent_title", "name" to pending.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(t["consent_body"], style = MaterialTheme.typography.bodyMedium)
                if (pending.permissions.isEmpty()) Muted(t["consent_none"])
                pending.permissions.forEach { perm ->
                    val label = if (perm.startsWith("rest:")) t.fmt("perm_rest", "host" to perm.removePrefix("rest:")) else t["perm_$perm"]
                    Text(label, style = MaterialTheme.typography.bodyMedium, color = if (perm == "command_line") HomeColors.Coral else MaterialTheme.colorScheme.onSurface)
                }
            }
        },
        confirmButton = { TextButton(onClick = { pending.approve(pending.permissions.toSet()) }) { Text(t["consent_approve"]) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t["consent_cancel"]) } },
    )
}

/** The plugin store: installed plugins, the (opt-in) catalog, local import and trusted publisher keys. Admin only. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PluginsSection(hub: HubApi, admin: Boolean, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p5
    val scope = rememberCoroutineScope()
    if (!admin) { Block(t["plugin_store"], Lucide.LayoutGrid) { Muted(t["admin_only"]) }; return }
    val list = rememberLoader(hub, null as JsonObject?) { hub.command("homecore/plugins/list", JsonObject(emptyMap())) as? JsonObject }
    val catalog = rememberLoader(hub, null as JsonObject?) { hub.command("homecore/plugins/catalog/get", JsonObject(emptyMap())) as? JsonObject }
    val keys = rememberLoader(hub, emptyList<JsonObject>()) { (hub.command("homecore/plugins/keys/list", JsonObject(emptyMap())) as? JsonObject)?.get("keys").objects() }
    fun run(type: String, body: JsonObject, ok: String? = null, then: () -> Unit = { list.reload() }) = scope.launch {
        runCatching { hub.command(type, body) }.onSuccess { then(); ok?.let(onMessage) }.onFailure { onMessage(it.message ?: "") }
    }
    // Asks the server what a plugin asks for (it is not installed yet), then shows the consent dialog.
    var consent by remember { mutableStateOf<PendingConsent?>(null) }
    fun review(inspect: JsonObject, then: (Set<String>) -> Unit) = scope.launch {
        runCatching { hub.command("homecore/plugins/inspect", inspect) as? JsonObject }.onSuccess { info ->
            val perms = (info?.get("permissions") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            consent = PendingConsent(info?.str("name") ?: info?.str("id").orEmpty(), perms) { accepted -> consent = null; then(accepted) }
        }.onFailure { onMessage(it.message ?: "") }
    }
    ConsentDialog(consent) { consent = null }
    val installed = list.value?.get("plugins").objects()
    val ar = LocalStrings.current === ArStrings

    Block(t["installed"], Lucide.LayoutGrid, actions = { PillButton(t["refresh_catalog"], { list.reload(); catalog.reload() }, icon = Lucide.RefreshCw, style = PillStyle.Ghost) }) {
        Muted(t["plugin_note"])
        ErrorText(list.error)
        if (installed.isEmpty()) Muted(t["no_plugins"])
        installed.forEach { p -> PluginRow(p, ar, onToggle = { on -> run("homecore/plugins/enable", obj("plugin_id" to p.str("id"), "enabled" to on)) },
            onUninstall = { run("homecore/plugins/uninstall", obj("plugin_id" to p.str("id"))) },
            onUpdate = p.str("latest_version")?.takeIf { it != p.str("version") }?.let { v -> { review(obj("catalog_id" to p.str("id"))) { accepted ->
                run("homecore/plugins/catalog/install", obj("plugin_id" to p.str("id"), "accepted_permissions" to acceptedArray(accepted)), t.fmt("update_to", "version" to v)) } } }) }
        if (list.value?.flag("command_line_allowed") == false) Muted(t["command_line_off"])
    }

    Block(t["catalog"], Lucide.Globe) {
        var url by remember(catalog.value) { mutableStateOf(catalog.value?.str("url").orEmpty()) }
        if (catalog.value?.str("url") == null) Muted(t["catalog_off"])
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(url, { url = it }, label = { Text(t["catalog_url"]) }, singleLine = true, modifier = Modifier.weight(1f))
            PillButton(t["save"], { run("homecore/plugins/catalog/set", obj("url" to url.trim().ifEmpty { null }), t["saved"]) { catalog.reload() } }, style = PillStyle.Outline)
            if (catalog.value?.str("url") != null) PillButton(t["refresh_catalog"], { run("homecore/plugins/catalog/refresh", JsonObject(emptyMap())) { catalog.reload(); list.reload() } }, icon = Lucide.RefreshCw, style = PillStyle.Ghost)
        }
        catalog.value?.get("plugins").objects().forEach { c ->
            val id = c.str("id") ?: return@forEach
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text((if (ar) c.str("name_ar") else null) ?: c.str("name") ?: id, style = MaterialTheme.typography.titleSmall)
                    Text(listOfNotNull(c.str("version"), c.str("author"), (if (ar) c.str("description_ar") else null) ?: c.str("description")).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                }
                if (installed.none { it.str("id") == id }) PillButton(t["install"], { review(obj("catalog_id" to id)) { accepted ->
                    run("homecore/plugins/catalog/install", obj("plugin_id" to id, "accepted_permissions" to acceptedArray(accepted)), t["installed_ok"]) } }, icon = Lucide.Download, style = PillStyle.Outline)
            }
        }
        ErrorText(catalog.error)
    }

    Block(t["import"], Lucide.Upload) {
        var manifest by remember { mutableStateOf("") }
        var signature by remember { mutableStateOf("") }
        var unsigned by remember { mutableStateOf(false) }
        OutlinedTextField(manifest, { manifest = it }, label = { Text(t["manifest"]) }, minLines = 4, maxLines = 10, textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = mono), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(signature, { signature = it.trim() }, label = { Text(t["signature"]) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t["allow_unsigned"], Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Switch(unsigned, { unsigned = it })
        }
        if (unsigned) Text(t["unsigned_warning"], color = HomeColors.Amber, style = MaterialTheme.typography.bodySmall)
        PillButton(t["install"], {
            review(obj("manifest" to manifest)) { accepted ->
                run("homecore/plugins/install", obj("manifest" to manifest, "signature" to signature.ifEmpty { null }, "allow_unsigned" to unsigned,
                    "accepted_permissions" to acceptedArray(accepted)), t["installed_ok"]) { manifest = ""; signature = ""; list.reload() }
            }
        }, enabled = manifest.isNotBlank() && (signature.isNotBlank() || unsigned), icon = Lucide.Download)
    }

    Block(t["trusted_keys"], Lucide.Shield) {
        if (keys.value.isEmpty()) Muted(t["no_keys"])
        keys.value.forEach { k ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(k.str("name").orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(k.str("fingerprint").orEmpty(), fontFamily = mono, style = MaterialTheme.typography.bodySmall)
                PillButton(t["remove"], { run("homecore/plugins/keys/remove", obj("name" to k.str("name"))) { keys.reload() } }, style = PillStyle.Ghost)
            }
        }
        var name by remember { mutableStateOf("") }
        var key by remember { mutableStateOf("") }
        var pluginIds by remember { mutableStateOf("") }
        val ids = pluginIds.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(name, { name = it }, label = { Text(t["key_name"]) }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(key, { key = it.trim() }, label = { Text(t["public_key"]) }, singleLine = true, modifier = Modifier.weight(2f))
            OutlinedTextField(pluginIds, { pluginIds = it }, label = { Text(t["key_plugin_ids"]) }, singleLine = true, modifier = Modifier.weight(1f))
            PillButton(t["add_key"], { run("homecore/plugins/keys/add", obj("name" to name.trim(), "public_key" to key, "plugin_ids" to JsonArray(ids.map(::JsonPrimitive)))) { name = ""; key = ""; pluginIds = ""; keys.reload() } },
                enabled = name.isNotBlank() && key.isNotBlank() && ids.isNotEmpty(), style = PillStyle.Outline)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
/** The approved permissions as a JSON array (`accepted_permissions`). */
private fun acceptedArray(accepted: Set<String>): JsonArray = JsonArray(accepted.sorted().map(::JsonPrimitive))

@Composable
private fun PluginRow(p: JsonObject, ar: Boolean, onToggle: (Boolean) -> Unit, onUninstall: () -> Unit, onUpdate: (() -> Unit)?) {
    val t = LocalStrings.current.p5
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text((if (ar) p.str("name_ar") else null) ?: p.str("name") ?: p.str("id").orEmpty(), style = MaterialTheme.typography.titleSmall)
                Text(listOfNotNull(p.str("version"), p.str("author"), p.str("signed_by")?.let { t.fmt("signed_by", "name" to it) } ?: t["unsigned"]).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = if (p.str("signed_by") == null) HomeColors.Amber else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            onUpdate?.let { PillButton(t.fmt("update_to", "version" to p.str("latest_version").orEmpty()), it, icon = Lucide.Download, style = PillStyle.Amber) }
            Switch(p.flag("enabled"), onToggle)
            PillButton(t["uninstall"], onUninstall, style = PillStyle.Danger)
        }
        ((if (ar) p.str("description_ar") else null) ?: p.str("description"))?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            (p["permissions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.forEach { perm ->
                val label = if (perm.startsWith("rest:")) t.fmt("perm_rest", "host" to perm.removePrefix("rest:")) else t["perm_$perm"]
                Text(label, style = MaterialTheme.typography.labelSmall, color = if (perm == "command_line") HomeColors.Coral else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 2.dp))
            }
        }
    }
}

// ---------------------------------------------------------------------- suggestions

/** Automation suggestions and energy insights from the server's history; "Create" opens the draft in the editor. */
@Composable
fun SuggestionsSection(hub: HubApi, admin: Boolean, onOpenDraft: (JsonObject) -> Unit, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p5
    val ar = LocalStrings.current === ArStrings
    val scope = rememberCoroutineScope()
    if (!admin) { Block(t["suggestions"], Lucide.Lightbulb) { Muted(t["admin_only"]) }; return }
    val data = rememberLoader(hub, null as JsonObject?) { hub.command("homecore/suggestions/list", JsonObject(emptyMap())) as? JsonObject }
    Block(t["suggestions"], Lucide.Lightbulb, actions = { PillButton(t["refresh_catalog"], { data.reload() }, icon = Lucide.RefreshCw, style = PillStyle.Ghost) }) {
        Muted(t["suggestions_note"])
        ErrorText(data.error)
        val v = data.value
        if (v != null && !v.flag("recorder")) Muted(t["needs_recorder"])
        val items = v?.get("suggestions").objects()
        if (v != null && items.isEmpty() && v.flag("recorder")) Muted(t["no_suggestions"])
        items.forEach { s ->
            val kind = s.str("kind").orEmpty()
            val color = when { kind.startsWith("energy") -> HomeColors.Mint; kind.startsWith("presence") -> HomeColors.Violet; else -> HomeColors.Cyan }
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(color)
                    Text(t["kind_" + kind.substringBefore('_')] + " · " + t["confidence"] + " " + ((s["confidence"] as? JsonPrimitive)?.doubleOrNull?.let { "${(it * 100).toInt()}%" } ?: "—"),
                        style = MaterialTheme.typography.labelMedium, color = color, modifier = Modifier.padding(start = 8.dp))
                }
                Text((if (ar) s.str("title_ar") else null) ?: s.str("title").orEmpty(), style = MaterialTheme.typography.titleSmall)
                Text((if (ar) s.str("detail_ar") else null) ?: s.str("detail").orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (s["automation"] as? JsonObject)?.let { a -> PillButton(t["create"], { onOpenDraft(a) }, icon = Lucide.Workflow, style = PillStyle.Primary) }
                    PillButton(t["dismiss"], {
                        scope.launch { runCatching { hub.command("homecore/suggestions/dismiss", obj("suggestion_id" to s.str("id"))) }.onSuccess { data.reload() }.onFailure { onMessage(it.message ?: "") } }
                    }, style = PillStyle.Ghost)
                }
            }
        }
    }
}

/** Opens [draft] in the automation editor (through [AutomationDrafts]). */
fun openAutomationDraft(draft: JsonObject) { AutomationDrafts.pending.value = draft }
