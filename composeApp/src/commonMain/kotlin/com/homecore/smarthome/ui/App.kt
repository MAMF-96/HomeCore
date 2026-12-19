package com.homecore.smarthome.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DevicesOther
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.presentation.AppTab
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.command.CommandPalette
import com.homecore.smarthome.ui.components.AmbientBackground
import com.homecore.smarthome.ui.cameras.CamerasScreen
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.device.DeviceControlPanel
import com.homecore.smarthome.ui.devices.DiscoveryScreen
import com.homecore.smarthome.ui.home.HomeScreen
import com.homecore.smarthome.ui.scenes.ScenesScreen
import com.homecore.smarthome.ui.settings.SettingsScreen
import com.homecore.smarthome.ui.strings.ArStrings
import com.homecore.smarthome.ui.strings.EnStrings
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.HomeCoreTheme
import com.homecore.smarthome.ui.theme.LocalGlass
import com.homecore.smarthome.ui.theme.glassStyle

private val EXPANDED_WIDTH = 840.dp

@Composable
fun App(container: AppContainer) {
    val vm: SmartHomeViewModel = viewModel { SmartHomeViewModel(container) }
    val lang by vm.languageCode.collectAsState()
    val dark by vm.isDarkTheme.collectAsState()
    val arabic = lang == "ar"

    HomeCoreTheme(dark) {
        CompositionLocalProvider(
            LocalStrings provides if (arabic) ArStrings else EnStrings,
            LocalLayoutDirection provides if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            LocalGlass provides glassStyle(dark),
            LocalContentColor provides MaterialTheme.colorScheme.onBackground,
            com.homecore.smarthome.ui.camera.LocalCameraHttpClient provides container.lanHttpClient,
        ) {
            AmbientBackground {
                com.homecore.smarthome.ui.discovery.CameraDiscoveryEffects(container)
                BoxWithConstraints(
                    Modifier.fillMaxSize().onPreviewKeyEvent {
                        // Ctrl/Cmd + K opens the command palette (desktop keyboard shortcut).
                        if (it.type == KeyEventType.KeyDown && it.key == Key.K && (it.isCtrlPressed || it.isMetaPressed)) {
                            vm.openPalette(); true
                        } else false
                    }
                ) {
                    val expanded = maxWidth >= EXPANDED_WIDTH
                    if (expanded) ExpandedShell(vm, arabic) else CompactShell(vm, arabic)
                }
                CommandPalette(vm, arabic)
            }
        }
    }
}

private data class Dest(val tab: AppTab, val icon: ImageVector, val label: (com.homecore.smarthome.ui.strings.Strings) -> String)

private val Destinations = listOf(
    Dest(AppTab.HOME, Icons.Rounded.Home) { it.home },
    Dest(AppTab.CAMERAS, Icons.Rounded.Videocam) { if (it === ArStrings) "الكاميرات" else "Cameras" },
    Dest(AppTab.SCENES, Icons.Rounded.AutoAwesome) { it.scenes },
    Dest(AppTab.DEVICES, Icons.Rounded.DevicesOther) { it.devices },
    Dest(AppTab.SETTINGS, Icons.Rounded.Settings) { it.settings },
)

/** Phones: bottom bar + modal bottom sheet inspector. Insets handled by Scaffold (edge-to-edge / iOS safe area). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CompactShell(vm: SmartHomeViewModel, arabic: Boolean) {
    val s = LocalStrings.current
    val tab by vm.tab.collectAsState()
    val selected by vm.selectedDevice.collectAsState()
    val pending by vm.pendingDevices.collectAsState()
    val newCameras = vm.foundCameras.collectAsState().value.size
    val snackbar = remember { SnackbarHostState() }
    Messages(vm, snackbar)

    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = { Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))) { MockBanner(vm) } },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)) {
                Destinations.forEach { d ->
                    NavigationBarItem(
                        selected = tab == d.tab, onClick = { vm.selectTab(d.tab) },
                        icon = { DestIcon(d, newCameras) }, label = { Text(d.label(s)) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) { TabContent(vm, tab, arabic, expanded = false) }
    }

    // Cameras open full-page inside the Cameras tab, not in a sheet.
    if (selected != null && selected?.type != com.homecore.smarthome.model.DeviceType.CAMERA) {
        val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { vm.selectDevice(null) },
            sheetState = sheet,
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        ) {
            DeviceControlPanel(selected, vm, arabic, pending = selected!!.id in pending, onClose = null)
        }
    }
}

/** Desktop / tablets: navigation rail + multi-column grid + persistent inspector side panel. */
@Composable
private fun ExpandedShell(vm: SmartHomeViewModel, arabic: Boolean) {
    val s = LocalStrings.current
    val tab by vm.tab.collectAsState()
    val selected by vm.selectedDevice.collectAsState()
    val pending by vm.pendingDevices.collectAsState()
    val newCameras = vm.foundCameras.collectAsState().value.size
    val snackbar = remember { SnackbarHostState() }
    Messages(vm, snackbar)

    Scaffold(containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Row(Modifier.padding(padding).fillMaxSize()) {
            NavigationRail(
                containerColor = Color.Transparent,
                header = {
                    Text("HC", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 16.dp))
                },
                modifier = Modifier.fillMaxHeight().background(MaterialTheme.colorScheme.surface.copy(alpha = 0.35f)),
            ) {
                Destinations.forEach { d ->
                    NavigationRailItem(
                        selected = tab == d.tab, onClick = { vm.selectTab(d.tab) },
                        icon = { DestIcon(d, newCameras) }, label = { Text(d.label(s)) },
                    )
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                MockBanner(vm)
                Box(Modifier.weight(1f)) { TabContent(vm, tab, arabic, expanded = true) }
            }
            if (tab == AppTab.HOME || tab == AppTab.CAMERAS) {
                GlassPanel(
                    Modifier.width(380.dp).fillMaxHeight().padding(12.dp),
                    strong = true, contentPadding = 0.dp,
                ) {
                    Column(Modifier.fillMaxSize().padding(top = 12.dp)) {
                        if (selected == null && tab == AppTab.CAMERAS) Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                            Text(if (arabic) "اختر كاميرا لعرضها" else "Select a camera to open it", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else DeviceControlPanel(
                            selected, vm, arabic, pending = selected?.id in pending,
                            onClose = if (selected != null) ({ vm.selectDevice(null) }) else null,
                        )
                    }
                }
            }
        }
    }
}

/** Tab icon; the Cameras tab shows a badge while the scanner has new cameras to offer. */
@Composable
private fun DestIcon(d: Dest, newCameras: Int) {
    if (d.tab == AppTab.CAMERAS && newCameras > 0) BadgedBox(badge = { Badge { Text("$newCameras") } }) { Icon(d.icon, null) }
    else Icon(d.icon, null)
}

@Composable
private fun TabContent(vm: SmartHomeViewModel, tab: AppTab, arabic: Boolean, expanded: Boolean) {
    AnimatedContent(tab, transitionSpec = { fadeIn() togetherWith fadeOut() }) { t ->
        when (t) {
            AppTab.HOME -> HomeScreen(vm, arabic, expanded, vm.voiceInput.isSupported)
            AppTab.CAMERAS -> CamerasScreen(vm, arabic, expanded)
            AppTab.SCENES -> ScenesScreen(vm, arabic, expanded)
            AppTab.DEVICES -> DiscoveryScreen(vm, arabic)
            AppTab.SETTINGS -> SettingsScreen(vm, arabic)
        }
    }
}

@Composable
private fun MockBanner(vm: SmartHomeViewModel) {
    val s = LocalStrings.current
    val mock by vm.isMockMode.collectAsState()
    val dismissed by vm.mockBannerDismissed.collectAsState()
    AnimatedVisibility(mock && !dismissed, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                .background(HomeColors.Amber.copy(alpha = 0.16f), MaterialTheme.shapes.large)
                .padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Science, null, tint = HomeColors.Amber)
            Text(
                "  ${s.mockModeActive}", color = HomeColors.Amber, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f),
            )
            androidx.compose.material3.TextButton(onClick = vm::goLive) {
                Text(if (s.home == "الرئيسية") "استخدم أجهزتي" else "Use my devices", color = HomeColors.Amber, fontWeight = FontWeight.Bold)
            }
            IconButton(onClick = vm::dismissMockBanner) { Icon(Icons.Rounded.Close, s.dismiss, tint = HomeColors.Amber) }
        }
    }
}

@Composable
private fun Messages(vm: SmartHomeViewModel, host: SnackbarHostState) {
    LaunchedEffect(vm) { vm.messages.collect { host.showSnackbar(it.text) } }
}
