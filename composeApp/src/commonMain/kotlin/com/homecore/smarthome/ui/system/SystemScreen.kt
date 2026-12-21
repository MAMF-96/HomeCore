package com.homecore.smarthome.ui.system

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.system.SystemClient
import com.homecore.smarthome.ui.components.PageHeader
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.theme.Lucide
import kotlinx.coroutines.flow.MutableStateFlow

/** The parts of the System tab. */
enum class SystemSection(val serverOnly: Boolean) {
    OVERVIEW(false), NOTIFICATIONS(false), PRESENCE(false), LOGBOOK(true), ENERGY(true), REGISTRY(false), BACKUPS(false), REMOTE(false),
}

/** Lets other places (the notification bell) open a section of the System tab. */
object SystemNav {
    val requested = MutableStateFlow<SystemSection?>(null)
}

/** `System`: health, notifications, presence, logbook, energy, registries, backups and remote access in one tab. */
@Composable
fun SystemScreen(hub: HubApi, entities: Map<String, EntityState>, expanded: Boolean, container: AppContainer?, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    var section by remember { mutableStateOf(SystemSection.OVERVIEW) }
    val requested by SystemNav.requested.collectAsState()
    LaunchedEffect(requested) { requested?.let { section = it; SystemNav.requested.value = null } }
    val client = remember(hub) { SystemClient { type, body -> hub.command(type, body) } }
    var admin by remember(hub) { mutableStateOf(false) }
    LaunchedEffect(hub) { admin = runCatching { hub.isAdmin() }.getOrDefault(false) }
    val isServer = hub.kind == "server"

    Column(Modifier.fillMaxSize().padding(horizontal = if (expanded) 28.dp else 16.dp)) {
        PageHeader(t["system"], modifier = Modifier.padding(top = if (expanded) 24.dp else 12.dp))
        SegmentedTabs(SystemSection.entries, section, { section = it }, { t["section_${it.name.lowercase()}"] }, modifier = Modifier.padding(vertical = 8.dp))
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (section.serverOnly && !isServer) {
                Block(t["section_${section.name.lowercase()}"], Lucide.Server) { Muted(t["needs_server"]) }
            } else when (section) {
                SystemSection.OVERVIEW -> OverviewSection(client, hub, entities, admin, isServer, onMessage)
                SystemSection.NOTIFICATIONS -> NotificationsSection(client, hub, entities, admin, isServer, onMessage)
                SystemSection.PRESENCE -> PresenceSection(client, hub, entities, admin, container, onMessage)
                SystemSection.LOGBOOK -> LogbookSection(client, hub, entities)
                SystemSection.ENERGY -> EnergySection(client, entities, admin, onMessage)
                SystemSection.REGISTRY -> RegistrySection(client, entities, admin, onMessage)
                SystemSection.BACKUPS -> BackupsSection(client, admin, isServer, container, onMessage)
                SystemSection.REMOTE -> RemoteSection(client, admin, isServer, container, onMessage)
            }
        }
    }
}
