package com.homecore.smarthome.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.presentation.AppTab
import com.homecore.smarthome.ui.strings.p3
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.cameras.CamerasScreen
import com.homecore.smarthome.ui.command.CommandPalette
import com.homecore.smarthome.ui.components.AmbientBackground
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.HairlineDivider
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.device.DeviceControlPanel
import com.homecore.smarthome.ui.devices.DiscoveryScreen
import com.homecore.smarthome.ui.home.HomeScreen
import com.homecore.smarthome.ui.scenes.ScenesScreen
import com.homecore.smarthome.ui.settings.SettingsScreen
import com.homecore.smarthome.ui.strings.ArStrings
import com.homecore.smarthome.ui.strings.EnStrings
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.HomeCoreTheme
import com.homecore.smarthome.ui.theme.LocalGlass
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.display
import com.homecore.smarthome.ui.theme.glassStyle
import com.homecore.smarthome.ui.theme.mono

private val EXPANDED_WIDTH = 840.dp
/** Wide enough for sidebar + content + a persistent inspector column. */
private val WIDE_WIDTH = 1200.dp

@Composable
fun App(container: AppContainer) {
    val vm: SmartHomeViewModel = viewModel { SmartHomeViewModel(container) }
    val lang by vm.languageCode.collectAsState()
    val dark by vm.isDarkTheme.collectAsState()
    val arabic = lang == "ar"

    HomeCoreTheme(dark, arabic) {
        CompositionLocalProvider(
            LocalStrings provides if (arabic) ArStrings else EnStrings,
            LocalLayoutDirection provides if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            LocalGlass provides glassStyle(dark),
            LocalContentColor provides MaterialTheme.colorScheme.onBackground,
            com.homecore.smarthome.ui.camera.LocalCameraHttpClient provides container.lanHttpClient,
            LocalAppContainer provides container,
        ) {
            DashboardsAsHome(vm)
            androidx.compose.runtime.LaunchedEffect(container) { container.startSystemServices() }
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
                    if (expanded) ExpandedShell(vm, arabic, wide = maxWidth >= WIDE_WIDTH) else CompactShell(vm, arabic)
                }
                CommandPalette(vm, arabic)
            }
        }
    }
}

private data class Dest(val tab: AppTab, val icon: ImageVector, val label: (com.homecore.smarthome.ui.strings.Strings) -> String)

private val Destinations = listOf(
    Dest(AppTab.DASHBOARDS, Lucide.LayoutDashboard) { it.p3.dashboards },
    Dest(AppTab.HOME, Lucide.House) { it.home },
    Dest(AppTab.CAMERAS, Lucide.Video) { if (it === ArStrings) "الكاميرات" else "Cameras" },
    Dest(AppTab.SCENES, Lucide.Sparkles) { it.scenes },
    Dest(AppTab.DEVICES, Lucide.Radar) { it.devices },
    Dest(AppTab.AUTOMATIONS, Lucide.Workflow) { it.p3.automationsTitle },
    Dest(AppTab.HELPERS, Lucide.SlidersHorizontal) { it.p3.helpers },
    Dest(AppTab.DEVTOOLS, Lucide.Terminal) { it.p3.developerTools },
    Dest(AppTab.SYSTEM, Lucide.Server) { it.p4["system"] },
    Dest(AppTab.SETTINGS, Lucide.Settings) { it.settings },
)

/** Phones: these sit in the bottom bar, the rest under "More". */
private val CompactTabs = setOf(AppTab.DASHBOARDS, AppTab.HOME, AppTab.CAMERAS, AppTab.AUTOMATIONS)

private fun SmartHomeViewModel.openCommand() {
    openPalette()
    if (voiceInput.isSupported) startListening()
}

/** Phones: top bar + bottom bar + modal bottom sheet inspector. Insets handled by Scaffold (edge-to-edge / iOS safe area). */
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
        snackbarHost = { HomeSnackbarHost(snackbar) },
        topBar = {
            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))) {
                MockBanner(vm, compact = true)
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Logo(Modifier.weight(1f))
                    com.homecore.smarthome.ui.assist.AssistButton(vm)
                    com.homecore.smarthome.ui.system.NotificationBell(vm)
                    PillButton(s.commandShort(), onClick = vm::openCommand, icon = Lucide.Mic)
                }
                HairlineDivider()
            }
        },
        bottomBar = {
            Column(Modifier.background(LocalGlass.current.fillStrong)) {
                HairlineDivider()
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 4.dp, vertical = 8.dp)) {
                    Destinations.filter { it.tab in CompactTabs }.forEach { d ->
                        val sel = tab == d.tab
                        val color = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable { vm.selectTab(d.tab) }.padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box {
                                Icon(d.icon, d.label(s), tint = color, modifier = Modifier.size(20.dp))
                                if (d.tab == AppTab.CAMERAS && newCameras > 0) Box(
                                    Modifier.align(Alignment.TopEnd).size(8.dp).clip(RoundedCornerShape(4.dp)).background(HomeColors.Coral)
                                )
                            }
                            Text(d.label(s), fontSize = 11.sp, fontWeight = FontWeight.Medium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    MoreTab(vm, tab, Modifier.weight(1f))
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
            containerColor = MaterialTheme.colorScheme.surface,
            scrimColor = Color.Black.copy(alpha = 0.55f),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            dragHandle = { Box(Modifier.padding(top = 12.dp, bottom = 4.dp).size(40.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x6694A3B8))) },
        ) {
            DeviceControlPanel(selected, vm, arabic, pending = selected!!.id in pending, onClose = null)
        }
    }
}

/** Desktop / tablets: labelled sidebar + multi-column content + inspector side panel. */
@Composable
private fun ExpandedShell(vm: SmartHomeViewModel, arabic: Boolean, wide: Boolean) {
    val s = LocalStrings.current
    val tab by vm.tab.collectAsState()
    val selected by vm.selectedDevice.collectAsState()
    val pending by vm.pendingDevices.collectAsState()
    val newCameras = vm.foundCameras.collectAsState().value.size
    val snackbar = remember { SnackbarHostState() }
    Messages(vm, snackbar)

    Scaffold(containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground, snackbarHost = { HomeSnackbarHost(snackbar) }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            MockBanner(vm, compact = false)
            Row(Modifier.weight(1f).fillMaxWidth()) {
                Sidebar(vm, tab, newCameras)
                Box(Modifier.weight(1f).fillMaxHeight()) { TabContent(vm, tab, arabic, expanded = true) }
                val showInspector = (tab == AppTab.HOME || tab == AppTab.CAMERAS) && (wide || selected != null)
                if (showInspector) {
                    GlassPanel(
                        Modifier.width(if (wide) 360.dp else 340.dp).fillMaxHeight().padding(16.dp),
                        strong = true, contentPadding = 0.dp,
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            if (selected == null && tab == AppTab.CAMERAS) EmptyInspector(
                                if (arabic) "الكاميرات" else "Cameras",
                                if (arabic) "اختر كاميرا لعرضها" else "Select a camera to open it",
                            ) else if (selected == null) EmptyInspector(
                                if (arabic) "التحكم بالجهاز" else "Device Controls", s.noDeviceSelected,
                            ) else DeviceControlPanel(
                                selected, vm, arabic, pending = selected?.id in pending,
                                onClose = { vm.selectDevice(null) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyInspector(title: String, body: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(8.dp))
        Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun Logo(modifier: Modifier = Modifier) {
    Text(
        "HomeCore", modifier, fontFamily = display, fontWeight = FontWeight.Bold, fontSize = 18.sp, letterSpacing = (-0.3).sp,
        color = MaterialTheme.colorScheme.primary, maxLines = 1,
    )
}

private fun com.homecore.smarthome.ui.strings.Strings.commandShort() = if (this === ArStrings) "أمر" else "Command"

@Composable
private fun Sidebar(vm: SmartHomeViewModel, tab: AppTab, newCameras: Int) {
    val s = LocalStrings.current
    val glass = LocalGlass.current
    Row(Modifier.fillMaxHeight()) {
        Column(Modifier.width(240.dp).fillMaxHeight().background(glass.fill).padding(16.dp)) {
            Logo(Modifier.padding(horizontal = 12.dp, vertical = 12.dp))
            Spacer(Modifier.height(16.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.weight(1f)) {
                Destinations.forEach { d ->
                    val sel = tab == d.tab
                    val fg = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                            .background(if (sel) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f) else Color.Transparent)
                            .clickable { vm.selectTab(d.tab) }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(d.icon, null, tint = fg, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(d.label(s), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = fg)
                        if (d.tab == AppTab.CAMERAS && newCameras > 0) Text(
                            "$newCameras", fontFamily = mono, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = HomeColors.Coral,
                        )
                    }
                }
            }
            HairlineDivider()
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(s.commandShort(), onClick = vm::openCommand, icon = Lucide.Mic, modifier = Modifier.weight(1f))
                com.homecore.smarthome.ui.assist.AssistButton(vm)
                com.homecore.smarthome.ui.system.NotificationBell(vm)
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(glass.divider))
    }
}

@Composable
private fun TabContent(vm: SmartHomeViewModel, tab: AppTab, arabic: Boolean, expanded: Boolean) {
    AnimatedContent(tab, transitionSpec = { fadeIn() togetherWith fadeOut() }) { t ->
        if (!Phase3TabContent(vm, t, expanded)) when (t) {
            AppTab.HOME -> HomeScreen(vm, arabic, expanded, vm.voiceInput.isSupported)
            AppTab.CAMERAS -> CamerasScreen(vm, arabic, expanded)
            AppTab.SCENES -> ScenesScreen(vm, arabic, expanded)
            AppTab.DEVICES -> DiscoveryScreen(vm, arabic)
            AppTab.SETTINGS -> SettingsScreen(vm, arabic)
            else -> {}
        }
    }
}

/** Full-width amber strip: "⚠ Mock mode active · detail ……… Use my devices ✕". */
@Composable
private fun MockBanner(vm: SmartHomeViewModel, compact: Boolean) {
    val s = LocalStrings.current
    val mock by vm.isMockMode.collectAsState()
    val dismissed by vm.mockBannerDismissed.collectAsState()
    val ar = s === ArStrings
    AnimatedVisibility(mock && !dismissed, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Column {
            Row(
                Modifier.fillMaxWidth().background(HomeColors.Amber.copy(alpha = 0.15f))
                    .padding(start = if (compact) 16.dp else 24.dp, end = if (compact) 12.dp else 20.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Lucide.TriangleAlert, null, tint = HomeColors.Amber, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(8.dp))
                Text(s.mockModeActive, color = HomeColors.Amber, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                Text(
                    if (compact) "" else "  · " + (if (ar) "أجهزة وزمن استجابة وبث كاميرات محاكاة مفعّلة." else "Simulated devices, latency, and camera feeds are enabled."),
                    color = HomeColors.Amber.copy(alpha = 0.8f), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Text(
                    if (ar) "استخدم أجهزتي" else "Use my devices",
                    Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = vm::goLive).padding(horizontal = 6.dp, vertical = 2.dp),
                    color = HomeColors.Amber, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelMedium,
                    textDecoration = TextDecoration.Underline,
                )
                Spacer(Modifier.width(6.dp))
                Box(Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = vm::dismissMockBanner).padding(4.dp)) {
                    Icon(Lucide.X, s.dismiss, tint = HomeColors.Amber, modifier = Modifier.size(14.dp))
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(HomeColors.Amber.copy(alpha = 0.25f)))
        }
    }
}

/** Toast-style snackbar: rounded-xl slate card with a hairline border. */
@Composable
private fun HomeSnackbarHost(host: SnackbarHostState) {
    SnackbarHost(host) { data ->
        Snackbar(
            data, shape = RoundedCornerShape(12.dp),
            containerColor = HomeColors.Panel.copy(alpha = 0.96f), contentColor = HomeColors.Ink,
            actionColor = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun Messages(vm: SmartHomeViewModel, host: SnackbarHostState) {
    LaunchedEffect(vm) { vm.messages.collect { host.showSnackbar(it.text) } }
}

/** Phones: the tabs that do not fit the bottom bar. */
@Composable
private fun MoreTab(vm: SmartHomeViewModel, tab: AppTab, modifier: Modifier) {
    val s = LocalStrings.current
    var open by remember { mutableStateOf(false) }
    val sel = tab !in CompactTabs
    val color = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Box(modifier) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { open = true }.padding(vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(Lucide.Ellipsis, null, tint = color, modifier = Modifier.size(20.dp))
            Text(s.p3.more, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = color, maxLines = 1)
        }
        androidx.compose.material3.DropdownMenu(open, { open = false }) {
            Destinations.filter { it.tab !in CompactTabs }.forEach { d ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(d.label(s)) }, onClick = { open = false; vm.selectTab(d.tab) },
                    leadingIcon = { Icon(d.icon, null, Modifier.size(18.dp)) },
                )
            }
        }
    }
}
