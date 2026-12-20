package com.homecore.smarthome.ui.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.RecordVoiceOver
import com.homecore.smarthome.ui.components.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import com.homecore.smarthome.ui.components.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import com.homecore.smarthome.ui.theme.HomeColors
import androidx.compose.ui.unit.sp
import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.strings.LocalStrings

const val APP_VERSION = "1.0.0 (1)"

@Composable
fun SettingsScreen(vm: SmartHomeViewModel, arabic: Boolean) {
    var page by rememberSaveable { mutableStateOf("main") }
    val requested by vm.settingsPage.collectAsState()
    androidx.compose.runtime.LaunchedEffect(requested) { requested?.let { page = it; vm.consumeSettingsPage() } }
    AnimatedContent(page) { p ->
        when (p) {
            "voice" -> VoiceAssistantsScreen(vm, arabic, onBack = { page = "main" })
            "integrations" -> IntegrationsScreen(vm, arabic, onBack = { page = "main" })
            else -> SettingsMain(vm, onOpenVoice = { page = "voice" }, onOpenIntegrations = { page = "integrations" })
        }
    }
}

@Composable
internal fun SettingsCard(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, subtitle: String? = null, content: @Composable () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 24.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column {
                com.homecore.smarthome.ui.components.CardTitle(title, icon = icon)
                subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp)) }
            }
            content()
        }
    }
}

@Composable
internal fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun SettingsMain(vm: SmartHomeViewModel, onOpenVoice: () -> Unit, onOpenIntegrations: () -> Unit) {
    val s = LocalStrings.current
    val hub by vm.hubConfig.collectAsState()
    val lang by vm.languageCode.collectAsState()
    val dark by vm.isDarkTheme.collectAsState()
    val dev by vm.isDeveloperMode.collectAsState()
    var tapsLeft by remember { mutableStateOf<Int?>(null) }

    var backend by remember(hub) { mutableStateOf(hub.backend) }
    var host by remember(hub) { mutableStateOf(hub.host) }
    var httpPort by remember(hub) { mutableStateOf(hub.httpPort.toString()) }
    var mqttPort by remember(hub) { mutableStateOf(hub.mqttPort.toString()) }
    var prefix by remember(hub) { mutableStateOf(hub.topicPrefix) }
    var tls by remember(hub) { mutableStateOf(hub.useTls) }
    var token by remember(hub) { mutableStateOf(hub.apiToken) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 28.dp),
    ) {
        Column(Modifier.widthIn(max = 1020.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Text(s.settings, style = MaterialTheme.typography.headlineSmall)

            SettingsCard(if (lang == "ar") "المظهر واللغة" else "Appearance & Locale", icon = com.homecore.smarthome.ui.theme.Lucide.Globe) {
                androidx.compose.foundation.layout.FlowRow(
                    Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(if (lang == "ar") "السمة" else "Theme", style = MaterialTheme.typography.bodyMedium)
                        com.homecore.smarthome.ui.components.SegmentedTabs(
                            items = listOf(true, false), selected = dark, onSelect = vm::setDarkTheme,
                            label = { if (it) (if (lang == "ar") "داكن" else "Dark") else (if (lang == "ar") "فاتح" else "Light") },
                            icon = { if (it) com.homecore.smarthome.ui.theme.Lucide.Moon else com.homecore.smarthome.ui.theme.Lucide.Sun },
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(if (lang == "ar") "اللغة والاتجاه" else "Language & Layout", style = MaterialTheme.typography.bodyMedium)
                        com.homecore.smarthome.ui.components.SegmentedTabs(
                            items = listOf("en", "ar"), selected = lang, onSelect = vm::setLanguage,
                            label = { if (it == "en") "English (LTR)" else "العربية (RTL)" },
                        )
                    }
                }
            }

            SettingsCard(s.hubConfig, icon = com.homecore.smarthome.ui.theme.Lucide.Server) {
                com.homecore.smarthome.ui.components.SegmentedTabs(
                    items = BackendType.entries, selected = backend, label = { it.label },
                    onSelect = { b ->
                        if (httpPort == backend.defaultPort.toString()) httpPort = b.defaultPort.toString()
                        backend = b
                    },
                )
                if (backend == BackendType.LOCAL_HUB) {
                    val ints by vm.localIntegrations.collectAsState()
                    val mock by vm.isMockMode.collectAsState()
                    Text(
                        if (lang == "ar") "هذا الجهاز هو المحور: يتحكم بأجهزة Zigbee2MQTT وTasmota وShelly وESPHome مباشرة ويشغّل الأتمتة محلياً — بدون Home Assistant ولا سحابة."
                        else "This device is the hub: it controls Zigbee2MQTT, Tasmota, Shelly and ESPHome directly and runs your automations locally — no Home Assistant, no cloud.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!com.homecore.smarthome.integration.net.platformSupportsLocalHub) {
                        Text(
                            if (lang == "ar") "لا يمكن للمتصفح فتح اتصالات MQTT/TCP مباشرة. شغّل المحور المحلي من تطبيق سطح المكتب أو الهاتف، أو اختر Home Assistant / HomeCore Hub هنا."
                            else "Browsers can't open the raw MQTT/TCP connections the Local Hub needs. Run the Local Hub in the desktop or mobile app, or pick Home Assistant / HomeCore Hub here.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                        )
                    }
                    GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onOpenIntegrations), contentPadding = 14.dp, shape = RoundedCornerShape(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            com.homecore.smarthome.ui.components.IconTile(com.homecore.smarthome.ui.theme.Lucide.Server, MaterialTheme.colorScheme.primary, size = 36.dp, iconSize = 18.dp, radius = 10.dp)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(if (lang == "ar") "التكاملات" else "Integrations", fontWeight = FontWeight.SemiBold)
                                val online = ints.count { it.health == com.homecore.smarthome.model.IntegrationHealth.Online }
                                Text(
                                    if (ints.isEmpty()) (if (lang == "ar") "أضف أول تكامل" else "Add your first integration")
                                    else (if (lang == "ar") "$online من ${ints.size} متصلة · ${ints.sumOf { it.deviceCount }} جهاز" else "$online of ${ints.size} online · ${ints.sumOf { it.deviceCount }} devices"),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(com.homecore.smarthome.ui.theme.Lucide.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (mock) Button(onClick = { vm.setHubConfig(hub.copy(backend = BackendType.LOCAL_HUB)); vm.goLive() }) {
                        Text(if (lang == "ar") "إيقاف المحاكاة واستخدام المحور المحلي" else "Leave Mock Mode & use the Local Hub")
                    } else if (hub.backend != BackendType.LOCAL_HUB) Button(onClick = { vm.setHubConfig(hub.copy(backend = BackendType.LOCAL_HUB)) }) {
                        Text(if (lang == "ar") "استخدم المحور المحلي" else "Use the Local Hub")
                    }
                }
                if (backend == BackendType.HOME_ASSISTANT) {
                    Text(
                        if (lang == "ar") "اتصال مباشر بـ Home Assistant عبر WebSocket API. أنشئ «رمز وصول طويل الأمد» من ملفك الشخصي ← الأمان، والصقه في حقل رمز API. أوقف وضع المحاكاة من وضع المطور لاستخدامه."
                        else "Connects straight to Home Assistant's WebSocket API (lights, switches, climate, sensors, areas, scenes, scripts, automations). Create a Long-Lived Access Token in your HA profile → Security and paste it as the API token. Turn Mock Mode off (Developer Mode) to use it.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (backend == BackendType.HOMECORE_SERVER) {
                    HomeCoreServerIntro(vm, arabic = lang == "ar") { found -> host = found.host; httpPort = found.port.toString() }
                }
                if (backend != BackendType.LOCAL_HUB) {
                OutlinedTextField(host, { host = it }, label = { Text(s.host) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(httpPort, { httpPort = it.filter(Char::isDigit) }, label = { Text(s.httpPort) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                    if (backend != BackendType.HOMECORE_SERVER) OutlinedTextField(mqttPort, { mqttPort = it.filter(Char::isDigit) }, label = { Text(s.mqttPort) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                }
                if (backend == BackendType.HOMECORE_HUB) {
                    OutlinedTextField(prefix, { prefix = it }, label = { Text(s.topicPrefix) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                OutlinedTextField(token, { token = it }, label = { Text(s.apiToken) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                SwitchRow(s.useTls, null, tls) { tls = it }
                if (backend == BackendType.HOMECORE_SERVER) {
                    ServerPairingRow(
                        vm, arabic = lang == "ar", host = host, port = httpPort.toIntOrNull() ?: backend.defaultPort, tls = tls,
                    ) { code -> vm.pairWithServer(host, httpPort.toIntOrNull() ?: backend.defaultPort, tls, code) }
                }
                Button(onClick = {
                    vm.setHubConfig(hub.copy(
                        backend = backend, host = host.trim(), httpPort = httpPort.toIntOrNull() ?: hub.httpPort, mqttPort = mqttPort.toIntOrNull() ?: hub.mqttPort,
                        topicPrefix = prefix.trim(), useTls = tls, apiToken = token.trim(),
                    ))
                }) { Text(s.save) }
                }
            }

            if (com.homecore.smarthome.integration.net.platformSupportsLocalHub) CameraDiscoverySection(vm, arabic = lang == "ar")

            GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onOpenVoice), contentPadding = 20.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    com.homecore.smarthome.ui.components.IconTile(com.homecore.smarthome.ui.theme.Lucide.Mic, HomeColors.Violet)
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text(s.voiceAssistants, style = MaterialTheme.typography.titleMedium)
                        Text(s.voiceAssistantsDesc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(com.homecore.smarthome.ui.theme.Lucide.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            SettingsCard(s.about) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { tapsLeft = vm.onVersionTapped() }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(s.version, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(APP_VERSION, fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                AnimatedVisibility(!dev && (tapsLeft ?: 5) in 1..3) {
                    Text("${tapsLeft} ${s.tapsToDev}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }

            AnimatedVisibility(dev) { DeveloperModeSection(vm) }
        }
    }
}

/** Settings → "Camera discovery": auto-scan toggle, interval, notifications, manual scan. */
@Composable
private fun CameraDiscoverySection(vm: SmartHomeViewModel, arabic: Boolean) {
    val cfg by vm.cameraDiscovery.collectAsState()
    val scanning by vm.cameraScanning.collectAsState()
    val last by vm.cameraLastScan.collectAsState()
    val found by vm.foundCameras.collectAsState()
    SettingsCard(if (arabic) "اكتشاف الكاميرات" else "Camera discovery", icon = com.homecore.smarthome.ui.theme.Lucide.Radar) {
        SwitchRow(
            if (arabic) "بحث تلقائي عن الكاميرات" else "Scan for cameras automatically",
            if (arabic) "يبحث عند فتح التطبيق وعند تغيّر شبكة Wi-Fi وبشكل دوري، ويستثني الكاميرات المضافة والمتجاهلة."
            else "On app start, when the Wi-Fi network changes, and periodically. Cameras you added or dismissed are skipped.",
            cfg.autoScan, vm::setCameraAutoScan,
        )
        if (cfg.autoScan) {
            Text(if (arabic) "الفاصل الزمني" else "Scan every", style = MaterialTheme.typography.labelLarge)
            com.homecore.smarthome.ui.components.SegmentedTabs(
                items = com.homecore.smarthome.discovery.CAMERA_SCAN_INTERVALS_MINUTES, selected = cfg.intervalMinutes,
                onSelect = { vm.setCameraScanInterval(it) }, label = { m -> if (arabic) "$m د" else "$m min" },
            )
        }
        SwitchRow(
            if (arabic) "إشعار عند العثور على كاميرا جديدة" else "Notify me about new cameras",
            if (arabic) "إشعار من النظام لكل كاميرا جديدة تظهر لأول مرة." else "A system notification the first time a camera shows up.",
            cfg.notifications, vm::setCameraNotifications,
        )
        Text(
            if (arabic) "يعمل البحث فقط أثناء تشغيل HomeCore (لا توجد خدمة في الخلفية)، لذا لن تصلك إشعارات والتطبيق مغلق."
            else "Scanning only runs while HomeCore is running — there is no background service, so you won't be notified while the app is closed.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = vm::scanCamerasNow, enabled = !scanning) {
                Text(if (scanning) (if (arabic) "جارٍ البحث…" else "Scanning…") else if (arabic) "ابحث الآن" else "Scan now")
            }
            Text(
                (if (arabic) "آخر بحث: " else "Last scan: ") + (last?.let { com.homecore.smarthome.ui.discovery.formatClock(it) } ?: (if (arabic) "لم يتم بعد" else "not yet")) +
                    " · " + (if (arabic) "${found.size} جديدة" else "${found.size} new"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (cfg.dismissed.isNotEmpty()) {
            com.homecore.smarthome.ui.components.TextButton(onClick = vm::resetDismissedCameras) {
                Text(if (arabic) "إظهار الكاميرات المتجاهلة (${cfg.dismissed.size})" else "Show dismissed cameras again (${cfg.dismissed.size})")
            }
        }
    }
}

/** Settings → HomeCore Server: what it is, the connection state and (desktop) LAN discovery of `_homecore._tcp`. */
@Composable
private fun HomeCoreServerIntro(vm: SmartHomeViewModel, arabic: Boolean, onPick: (com.homecore.smarthome.platform.DiscoveredServer) -> Unit) {
    val servers by vm.discoveredServers.collectAsState()
    val busy by vm.serverBusy.collectAsState()
    val connection by vm.connection.collectAsState()
    val hub by vm.hubConfig.collectAsState()
    Text(
        if (arabic) "اتصل بخادم HomeCore (يعمل على Raspberry Pi أو حاسوب في المنزل). أقرن التطبيق برمز من صفحة الإقران في الخادم، أو الصق رمز وصول طويل الأمد."
        else "Connect to a HomeCore server (a Raspberry Pi or PC at home). Pair with the code from the server's pairing screen, or paste a long-lived access token.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (hub.backend == BackendType.HOMECORE_SERVER) {
        val (label, color) = when (val c = connection) {
            is com.homecore.smarthome.model.ConnectionState.Connected -> (if (arabic) "متصل" else "Connected") to HomeColors.Mint
            is com.homecore.smarthome.model.ConnectionState.Connecting -> (if (arabic) "جارٍ الاتصال…" else "Connecting…") to HomeColors.Amber
            is com.homecore.smarthome.model.ConnectionState.Error -> c.message to HomeColors.Coral
            is com.homecore.smarthome.model.ConnectionState.AuthFailed ->
                (if (arabic) "الخادم رفض الرمز. أقرن من جديد" else "The server rejected the token. Pair again.") to HomeColors.Coral
            else -> (if (arabic) "غير متصل" else "Disconnected") to MaterialTheme.colorScheme.onSurfaceVariant
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(com.homecore.smarthome.ui.theme.Lucide.Server, null, Modifier.size(14.dp), tint = color)
            Text("${hub.host}:${hub.httpPort} · $label", style = MaterialTheme.typography.bodySmall, color = color)
        }
    }
    if (vm.supportsServerDiscovery) {
        com.homecore.smarthome.ui.components.PillButton(
            if (busy) (if (arabic) "جارٍ البحث…" else "Searching…") else (if (arabic) "ابحث في الشبكة" else "Find servers on this network"),
            onClick = { vm.discoverServers() }, icon = com.homecore.smarthome.ui.theme.Lucide.Radar,
            style = com.homecore.smarthome.ui.components.PillStyle.Outline, enabled = !busy,
        )
        servers.forEach { server ->
            GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onPick(server) }, contentPadding = 12.dp, shape = RoundedCornerShape(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    com.homecore.smarthome.ui.components.IconTile(com.homecore.smarthome.ui.theme.Lucide.Server, MaterialTheme.colorScheme.primary, size = 32.dp, iconSize = 16.dp, radius = 10.dp)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(server.name, fontWeight = FontWeight.SemiBold)
                        Text("${server.host}:${server.port}" + (server.version?.let { " · v$it" } ?: ""), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(com.homecore.smarthome.ui.theme.Lucide.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * Pairing code (or the full `homecore://pair?…` QR text) → long-lived token, saved with the address above. Before the
 * code is sent, a dialog names the server it goes to: a QR payload carries its own host, a typed code uses the address
 * field. Nothing is claimed until the user confirms that address.
 */
@Composable
private fun ServerPairingRow(
    vm: SmartHomeViewModel,
    arabic: Boolean,
    host: String,
    port: Int,
    tls: Boolean,
    onPair: (String) -> Unit,
) {
    var code by remember { mutableStateOf("") }
    var confirming by remember { mutableStateOf<String?>(null) }
    val busy by vm.serverBusy.collectAsState()
    val status by vm.serverStatus.collectAsState()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            code, { code = it.take(512) }, singleLine = true, modifier = Modifier.weight(1f),
            label = { Text(if (arabic) "رمز الإقران أو رابط QR" else "Pairing code or QR link") },
            placeholder = { Text("ABCD-1234") },
        )
        com.homecore.smarthome.ui.components.PillButton(
            if (arabic) "إقران" else "Pair", onClick = { confirming = code.trim() }, icon = com.homecore.smarthome.ui.theme.Lucide.Link2,
            enabled = !busy && code.isNotBlank(), large = true,
        )
    }
    status?.let { Text(it.text, style = MaterialTheme.typography.bodySmall, color = if (it.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
    confirming?.let { value ->
        val payload = com.homecore.smarthome.repository.HomeCoreServerProtocol.parsePairingPayload(value)
        val target = payload?.let { "${it.host}:${it.port}" } ?: "${host.trim().ifEmpty { "?" }}:$port"
        val scheme = if (tls) "https" else "http"
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(if (arabic) "تأكيد الإقران" else "Confirm pairing") },
            text = {
                Text(
                    if (arabic) "سيُقرن التطبيق مع الخادم $scheme://$target. تأكد أن هذا خادم منزلك قبل المتابعة."
                    else "The app will pair with the server at $scheme://$target. Make sure it is your home server before you continue.",
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { confirming = null; onPair(value) }) { Text(if (arabic) "إقران" else "Pair") }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirming = null }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }
}
