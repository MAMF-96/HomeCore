package com.homecore.smarthome.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.viewmodel.compose.viewModel
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.hub.LocalHubApi
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.presentation.AppTab
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.automation.AutomationsModel
import com.homecore.smarthome.ui.automation.AutomationsScreen
import com.homecore.smarthome.ui.dashboard.DashboardModel
import com.homecore.smarthome.ui.dashboard.DashboardScreen
import com.homecore.smarthome.ui.dashboard.name
import com.homecore.smarthome.ui.devtools.DevToolsScreen
import com.homecore.smarthome.ui.helpers.HelpersScreen

/** The app container, for the Phase 3 screens (dashboards, automations, helpers, developer tools). */
val LocalAppContainer = staticCompositionLocalOf<AppContainer?> { null }

/** Renders the Phase 3 tabs; false for the others. */
@Composable
fun Phase3TabContent(vm: SmartHomeViewModel, tab: AppTab, expanded: Boolean): Boolean {
    val c = LocalAppContainer.current ?: return false
    when (tab) {
        AppTab.DASHBOARDS -> {
            val model: DashboardModel = viewModel { DashboardModel(c.hub) }
            DashboardScreen(model, expanded, cameraDevice = { cameraDeviceFor(c, it) }, onMessage = { c.notifications.tryEmit(it) })
        }
        AppTab.AUTOMATIONS -> {
            val model: AutomationsModel = viewModel { AutomationsModel(c.hub) }
            val hub by c.hub.collectAsState()
            val entities by hub.entities.collectAsState()
            AutomationsScreen(model, entities, expanded) { c.notifications.tryEmit(it) }
        }
        AppTab.HELPERS -> {
            val hub by c.hub.collectAsState()
            val entities by hub.entities.collectAsState()
            HelpersScreen(hub, entities, expanded) { c.notifications.tryEmit(it) }
        }
        AppTab.DEVTOOLS -> {
            val hub by c.hub.collectAsState()
            val entities by hub.entities.collectAsState()
            DevToolsScreen(hub, entities, expanded)
        }
        AppTab.SYSTEM -> {
            val hub by c.hub.collectAsState()
            val entities by hub.entities.collectAsState()
            com.homecore.smarthome.ui.system.SystemScreen(hub, entities, expanded, c, onOpenDraft = { draft ->
                com.homecore.smarthome.ui.assist.AutomationDrafts.pending.value = draft
                vm.selectTab(AppTab.AUTOMATIONS)
            }) { c.notifications.tryEmit(it) }
        }
        else -> return false
    }
    return true
}

/** Set once the start-up decision was made: later hub changes (reconnects, switching hubs) must not move the user. */
private var dashboardsDecidedAtStart = false

/** Opens Dashboards at start when the hub has a saved dashboard (and the user is still on Home). Decided once per process. */
@Composable
fun DashboardsAsHome(vm: SmartHomeViewModel) {
    val c = LocalAppContainer.current ?: return
    val hub by c.hub.collectAsState()
    LaunchedEffect(hub) {
        if (dashboardsDecidedAtStart) return@LaunchedEffect
        // A failed check (e.g. the server is still connecting) is retried with the next hub; a answer is final.
        runCatching { hub.dashboardConfig(null) != null || hub.dashboards().isNotEmpty() }.onSuccess { has ->
            dashboardsDecidedAtStart = true
            if (has && vm.tab.value == AppTab.HOME) vm.selectTab(AppTab.DASHBOARDS)
        }
    }
}

/** The legacy device behind a camera entity (for live video in picture-entity cards). */
fun cameraDeviceFor(c: AppContainer, entityId: String): SmartDevice? {
    val devices = c.repository.devices.value
    val api = c.hub.value
    if (api is LocalHubApi) {
        api.runtime.registries.entity(entityId)?.deviceId?.let { id -> devices.firstOrNull { it.id == id }?.let { return it } }
    }
    val name = api.entities.value[entityId]?.name()
    return devices.firstOrNull { it.type == DeviceType.CAMERA && (it.name == name || entityId.endsWith(it.id.substringAfter(':'))) }
}
