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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.system.AppSettingsBackup
import com.homecore.smarthome.system.BackupItem
import com.homecore.smarthome.system.BackupOverview
import com.homecore.smarthome.system.EndpointStore
import com.homecore.smarthome.system.SystemClient
import com.homecore.smarthome.storage.asKeyValueStore
import com.homecore.smarthome.ui.components.HairlineDivider
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.Switch
import com.homecore.smarthome.ui.editor.EditorDialog
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.theme.Lucide
import kotlinx.coroutines.launch

/** Server backups (admin) and the app's own settings export/import. */
@Composable
fun BackupsSection(client: SystemClient, admin: Boolean, isServer: Boolean, container: AppContainer?, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    if (isServer) {
        if (admin) ServerBackups(client, container, onMessage) else Block(t["backups"], Lucide.Download) { Muted(t["admin_only"]) }
    } else {
        Block(t["backups"], Lucide.Download) { Muted(t["backups_need_server"]) }
    }
    if (container != null) AppSettingsBlock(container, onMessage)
}

@Composable
private fun ServerBackups(client: SystemClient, container: AppContainer?, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    val data = rememberLoader(client, null as BackupOverview?) { client.backups() }
    var creating by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf<BackupItem?>(null) }
    var busy by remember { mutableStateOf(false) }
    val o = data.value
    fun fail(e: Throwable) = onMessage(e.message ?: "")

    Block(t["backups"], Lucide.Download, actions = { PillButton(t["create_backup"], { creating = true }, icon = Lucide.Plus, enabled = !busy) }) {
        ErrorText(data.error)
        if (o?.restorePending == true) {
            Text(t["restore_pending"], color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            PillButton(t["cancel_restore"], { scope.launch { runCatching { client.cancelRestore() }.onSuccess { data.reload() }.onFailure(::fail) } }, style = PillStyle.Outline)
        }
        if (o != null && o.items.isEmpty()) Muted(t["no_backups"])
        o?.items?.sortedByDescending { it.createdAt }?.forEach { b ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(formatTime(b.createdAt) + if (b.encrypted) "  · " + t["encrypted_tag"] else "", style = MaterialTheme.typography.bodyMedium)
                    Text("${t["backup_kind_${b.kind}"]} · ${formatBytes(b.sizeBytes)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                PillButton(t["download"], {
                    scope.launch {
                        runCatching { client.downloadPath(b.slug) }.onSuccess { path -> uri.openUri((container?.preferences?.hubConfig?.value?.baseUrl ?: "") + path) }.onFailure(::fail)
                    }
                }, icon = Lucide.Download, style = PillStyle.Outline)
                PillButton(t["restore"], { restoring = b }, icon = Lucide.RotateCcw, style = PillStyle.Outline)
                PillButton(t["delete"], { scope.launch { runCatching { client.deleteBackup(b.slug) }.onSuccess { data.reload() }.onFailure(::fail) } }, style = PillStyle.Danger)
            }
            HairlineDivider()
        }
    }

    if (o != null) ScheduleBlock(client, o, { data.reload() }, onMessage)

    if (creating) PasswordDialog(t["create_backup"], t["backup_password_hint"], required = false, confirmLabel = t["create_backup"], onDismiss = { creating = false }) { pw ->
        creating = false; busy = true
        scope.launch { runCatching { client.createBackup(pw) }.onSuccess { onMessage(t["backup_created"]); data.reload() }.onFailure(::fail); busy = false }
    }
    restoring?.let { b ->
        PasswordDialog(t["restore"], t["restore_warning"], required = b.encrypted, confirmLabel = t["restore"], danger = true, onDismiss = { restoring = null }) { pw ->
            restoring = null
            scope.launch {
                runCatching { client.restore(b.slug, pw) }.onSuccess { n -> onMessage(t["restore_staged"].replace("{n}", n.toString())); data.reload() }.onFailure(::fail)
            }
        }
    }
}

@Composable
private fun ScheduleBlock(client: SystemClient, o: BackupOverview, reload: () -> Unit, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val scope = rememberCoroutineScope()
    val s = o.schedule
    var hours by remember(s) { mutableStateOf(s.intervalHours.toString()) }
    var keep by remember(s) { mutableStateOf(s.retention.toString()) }
    var password by remember(s) { mutableStateOf("") }
    Block(t["schedule"], Lucide.Clock) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t["scheduled_backups"], Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Switch(s.enabled, { on ->
                scope.launch { runCatching { client.setSchedule(on, null, null, null, null) }.onSuccess { reload() }.onFailure { onMessage(it.message ?: "") } }
            })
        }
        TextFieldRow(t["every_hours"], hours, number = true) { hours = it.filter(Char::isDigit) }
        TextFieldRow(t["keep_last"], keep, number = true) { keep = it.filter(Char::isDigit) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t["encrypt_scheduled"], Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Switch(s.encrypt, { on -> scope.launch { runCatching { client.setSchedule(null, null, null, on, null) }.onSuccess { reload() }.onFailure { onMessage(it.message ?: "") } } })
        }
        TextFieldRow(if (s.hasPassword) t["password_set"] else t["schedule_password"], password) { password = it }
        Muted(t["schedule_password_note"])
        KeyValue(t["last_run"], formatTime(s.lastRun))
        PillButton(t["save"], {
            scope.launch {
                runCatching { client.setSchedule(null, hours.toIntOrNull(), keep.toIntOrNull(), null, password) }.onSuccess { password = ""; reload(); onMessage(t["saved"]) }.onFailure { onMessage(it.message ?: "") }
            }
        })
    }
}

@Composable
private fun PasswordDialog(title: String, hint: String, required: Boolean, confirmLabel: String, danger: Boolean = false, onDismiss: () -> Unit, onConfirm: (String?) -> Unit) {
    val t = LocalStrings.current.p4
    var pw by remember { mutableStateOf("") }
    EditorDialog(title, onDismiss, footer = {
        PillButton(confirmLabel, { onConfirm(pw.ifEmpty { null }) }, style = if (danger) PillStyle.Danger else PillStyle.Primary, enabled = !required || pw.isNotEmpty())
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(hint, style = MaterialTheme.typography.bodyMedium)
            androidx.compose.material3.OutlinedTextField(pw, { pw = it }, label = { Text(t["password"]) }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        }
    }
}

/** The app's own settings (language, theme, server address and the address list; never the access token) as text. */
@Composable
private fun AppSettingsBlock(c: AppContainer, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val clipboard = LocalClipboardManager.current
    var text by remember { mutableStateOf("") }
    val endpoints = remember(c) { EndpointStore(c.preferences.asKeyValueStore()) }
    val scope = rememberCoroutineScope()
    // A file that points the app at another server (or adds addresses) asks first: the app would send its token there.
    var pending by remember { mutableStateOf<AppSettingsBackup.Preview?>(null) }
    fun apply(identityMatches: Boolean) {
        runCatching { AppSettingsBackup.import(text, c.preferences, endpoints, identityMatches, c.serverIdentityStore) }
            .onSuccess { onMessage(if (it.signedOut) t["imported_signed_out"] else t["imported"]) }.onFailure { onMessage(it.message ?: "") }
        pending = null
    }
    pending?.let { p ->
        EditorDialog(t["import_confirm_title"], { pending = null }, footer = {
            PillButton(t["import_anyway"], { apply(false) }, style = PillStyle.Danger)
            PillButton(t["import_verify"], { scope.launch { apply(p.addresses.isNotEmpty() && p.addresses.all { c.verifyServerIdentity(it) }) } }, style = PillStyle.Primary)
        }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(t["import_confirm_body"], style = MaterialTheme.typography.bodyMedium)
                p.addresses.forEach { Text(it.baseUrl, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
    Block(t["app_settings"], Lucide.Smartphone) {
        Muted(t["app_settings_note"])
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton(t["export"], { text = AppSettingsBackup.export(c.preferences, endpoints.load()) }, icon = Lucide.Upload, style = PillStyle.Outline)
            PillButton(t["copy"], { clipboard.setText(AnnotatedString(text)); onMessage(t["copied"]) }, icon = Lucide.Copy, style = PillStyle.Ghost, enabled = text.isNotEmpty())
            PillButton(t["import"], {
                runCatching { AppSettingsBackup.preview(text, c.preferences, endpoints) }
                    .onSuccess { if (it.signsOut) pending = it else apply(true) }.onFailure { onMessage(it.message ?: "") }
            }, icon = Lucide.Download, enabled = text.isNotBlank())
        }
        TextFieldRow(t["settings_json"], text, multiline = true) { text = it }
    }
}
