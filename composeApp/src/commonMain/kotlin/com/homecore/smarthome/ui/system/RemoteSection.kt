package com.homecore.smarthome.ui.system

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.system.ServerEndpoint
import com.homecore.smarthome.system.SystemClient
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.Switch
import com.homecore.smarthome.ui.editor.EditorDialog
import com.homecore.smarthome.ui.editor.SelectField
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Reaching the server from outside: the address list the app switches between, the reverse proxy recipe and the WireGuard helper. */
@Composable
fun RemoteSection(client: SystemClient, admin: Boolean, isServer: Boolean, container: AppContainer?, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val scope = rememberCoroutineScope()
    if (container != null) {
        var list by remember { mutableStateOf(container.endpointStore.load()) }
        var edit by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf<Map<ServerEndpoint, Boolean>>(emptyMap()) }
        val cfg by container.preferences.hubConfig.collectAsState()
        Block(t["server_addresses"], Lucide.Globe, actions = { PillButton(t["add"], { edit = true }, icon = Lucide.Plus) }) {
            Muted(t["addresses_note"])
            if (cfg.backend != BackendType.HOMECORE_SERVER) Muted(t["addresses_need_server_mode"])
            KeyValue(t["current_address"], "${cfg.host}:${cfg.httpPort}")
            list.forEach { e ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    status[e]?.let { StatusDot(if (it) HomeColors.Mint else HomeColors.Coral) }
                    Column(Modifier.weight(1f)) {
                        Text("${e.host}:${e.port}", fontFamily = mono, style = MaterialTheme.typography.bodyMedium)
                        Text(t["kind_${e.kind}"] + (if (e.useTls) " · TLS" else "") + (if (e.ssids.isNotEmpty()) " · ${e.ssids.joinToString()}" else ""), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    PillButton(t["test"], { scope.launch { status = status + (e to container.endpointManagerProbe(e)) } }, style = PillStyle.Outline)
                    PillButton(t["delete"], { list = list - e; container.endpointStore.save(list) }, style = PillStyle.Danger)
                }
            }
            if (list.size >= 2) PillButton(t["switch_now"], {
                scope.launch { container.endpointManager.reselect()?.let { onMessage("${it.host}:${it.port}") } }
            }, icon = Lucide.RefreshCw, style = PillStyle.Outline)
        }
        if (edit) EndpointDialog(onDismiss = { edit = false }) { e ->
            list = (list + e).take(com.homecore.smarthome.system.EndpointStore.MAX); container.endpointStore.save(list); edit = false
        }
    }
    Block(t["reverse_proxy"], Lucide.Shield) {
        Muted(t["reverse_proxy_note"])
        Text("docs/remote-access/docker-compose.yml\ndocs/remote-access/Caddyfile", fontFamily = mono, style = MaterialTheme.typography.bodySmall)
    }
    if (isServer && admin) WireGuardBlock(client, onMessage)
}

@Composable
private fun EndpointDialog(onDismiss: () -> Unit, onSave: (ServerEndpoint) -> Unit) {
    val t = LocalStrings.current.p4
    var text by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(ServerEndpoint.KIND_INTERNAL) }
    var tls by remember { mutableStateOf(false) }
    var ssids by remember { mutableStateOf("") }
    val parsed = ServerEndpoint.parse(text, kind, ssids.split(',').map { it.trim() }.filter { it.isNotEmpty() })?.let { it.copy(useTls = tls || it.useTls) }
    EditorDialog(t["add_address"], onDismiss, footer = { PillButton(t["save"], { parsed?.let(onSave) }, enabled = parsed != null) }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextFieldRow(t["address_hint"], text, isError = text.isNotBlank() && parsed == null) { text = it.trim() }
            SelectField(t["kind"], listOf(ServerEndpoint.KIND_INTERNAL, ServerEndpoint.KIND_EXTERNAL), kind, { t["kind_$it"] }) { kind = it }
            Row(verticalAlignment = Alignment.CenterVertically) { Text("TLS (https)", Modifier.weight(1f)); Switch(tls, { tls = it }) }
            if (kind == ServerEndpoint.KIND_INTERNAL) TextFieldRow(t["wifi_names"], ssids) { ssids = it }
        }
    }
}

@Composable
private fun WireGuardBlock(client: SystemClient, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var serverKey by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("10.8.0.2/32") }
    var allowed by remember { mutableStateOf("10.8.0.0/24") }
    var result by remember { mutableStateOf<JsonObject?>(null) }
    Block(t["wireguard"], Lucide.Lock) {
        Muted(t["wireguard_note"])
        TextFieldRow(t["wg_server_key"], serverKey) { serverKey = it.trim() }
        TextFieldRow(t["wg_endpoint"], endpoint) { endpoint = it.trim() }
        TextFieldRow(t["wg_client_address"], address) { address = it.trim() }
        TextFieldRow(t["wg_allowed_ips"], allowed) { allowed = it.trim() }
        PillButton(t["generate"], {
            scope.launch {
                runCatching {
                    client.wireGuard(serverKey, endpoint, address, allowed)
                }.onSuccess { result = it }.onFailure { onMessage(it.message ?: "") }
            }
        }, icon = Lucide.Wrench, enabled = serverKey.isNotEmpty() && endpoint.isNotEmpty())
        result?.let { r ->
            val client = (r["client_config"] as? JsonPrimitive)?.content.orEmpty()
            val peer = (r["server_peer"] as? JsonPrimitive)?.content.orEmpty()
            Text(t["wg_client_config"], style = MaterialTheme.typography.labelMedium)
            Text(client, fontFamily = mono, style = MaterialTheme.typography.bodySmall)
            PillButton(t["copy"], { clipboard.setText(AnnotatedString(client)); onMessage(t["copied"]) }, icon = Lucide.Copy, style = PillStyle.Outline)
            Text(t["wg_server_peer"], style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
            Text(peer, fontFamily = mono, style = MaterialTheme.typography.bodySmall)
            PillButton(t["copy"], { clipboard.setText(AnnotatedString(peer)); onMessage(t["copied"]) }, icon = Lucide.Copy, style = PillStyle.Outline)
            Muted(t["wg_secret_note"])
        }
    }
}
