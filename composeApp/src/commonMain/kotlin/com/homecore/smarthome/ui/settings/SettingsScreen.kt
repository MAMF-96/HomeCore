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
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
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
internal fun SettingsCard(title: String, content: @Composable () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
internal fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(title)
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
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(s.settings, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

            SettingsCard(s.hubConfig) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    BackendType.entries.forEachIndexed { i, b ->
                        SegmentedButton(
                            selected = backend == b,
                            onClick = {
                                if (httpPort == backend.defaultPort.toString()) httpPort = b.defaultPort.toString()
                                backend = b
                            },
                            shape = SegmentedButtonDefaults.itemShape(i, BackendType.entries.size),
                        ) { Text(b.label) }
                    }
                }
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
                    GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).clickable(onClick = onOpenIntegrations), contentPadding = 14.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Hub, null, tint = MaterialTheme.colorScheme.primary)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(if (lang == "ar") "التكاملات" else "Integrations", fontWeight = FontWeight.SemiBold)
                                val online = ints.count { it.health == com.homecore.smarthome.model.IntegrationHealth.Online }
                                Text(
                                    if (ints.isEmpty()) (if (lang == "ar") "أضف أول تكامل" else "Add your first integration")
                                    else (if (lang == "ar") "$online من ${ints.size} متصلة · ${ints.sumOf { it.deviceCount }} جهاز" else "$online of ${ints.size} online · ${ints.sumOf { it.deviceCount }} devices"),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null)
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
                if (backend != BackendType.LOCAL_HUB) {
                OutlinedTextField(host, { host = it }, label = { Text(s.host) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(httpPort, { httpPort = it.filter(Char::isDigit) }, label = { Text(s.httpPort) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                    OutlinedTextField(mqttPort, { mqttPort = it.filter(Char::isDigit) }, label = { Text(s.mqttPort) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                }
                if (backend == BackendType.HOMECORE_HUB) {
                    OutlinedTextField(prefix, { prefix = it }, label = { Text(s.topicPrefix) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                OutlinedTextField(token, { token = it }, label = { Text(s.apiToken) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                SwitchRow(s.useTls, null, tls) { tls = it }
                Button(onClick = {
                    vm.setHubConfig(hub.copy(
                        backend = backend, host = host.trim(), httpPort = httpPort.toIntOrNull() ?: hub.httpPort, mqttPort = mqttPort.toIntOrNull() ?: hub.mqttPort,
                        topicPrefix = prefix.trim(), useTls = tls, apiToken = token.trim(),
                    ))
                }) { Text(s.save) }
                }
            }

            if (com.homecore.smarthome.integration.net.platformSupportsLocalHub) CameraDiscoverySection(vm, arabic = lang == "ar")

            GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).clickable(onClick = onOpenVoice)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.RecordVoiceOver, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(s.voiceAssistants, fontWeight = FontWeight.SemiBold)
                        Text(s.voiceAssistantsDesc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null)
                }
            }

            SettingsCard(s.appearance) {
                Text(s.language, style = MaterialTheme.typography.labelLarge)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf("en" to "English", "ar" to "العربية").forEachIndexed { i, (code, label) ->
                        SegmentedButton(selected = lang == code, onClick = { vm.setLanguage(code) }, shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(label) }
                    }
                }
                SwitchRow(s.darkTheme, null, dark, vm::setDarkTheme)
            }

            SettingsCard(s.about) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { tapsLeft = vm.onVersionTapped() }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(s.version, Modifier.weight(1f))
                    Text(APP_VERSION, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
    SettingsCard(if (arabic) "اكتشاف الكاميرات" else "Camera discovery") {
        SwitchRow(
            if (arabic) "بحث تلقائي عن الكاميرات" else "Scan for cameras automatically",
            if (arabic) "يبحث عند فتح التطبيق وعند تغيّر شبكة Wi-Fi وبشكل دوري، ويستثني الكاميرات المضافة والمتجاهلة."
            else "On app start, when the Wi-Fi network changes, and periodically. Cameras you added or dismissed are skipped.",
            cfg.autoScan, vm::setCameraAutoScan,
        )
        if (cfg.autoScan) {
            Text(if (arabic) "الفاصل الزمني" else "Scan every", style = MaterialTheme.typography.labelLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                com.homecore.smarthome.discovery.CAMERA_SCAN_INTERVALS_MINUTES.forEachIndexed { i, m ->
                    SegmentedButton(
                        selected = cfg.intervalMinutes == m, onClick = { vm.setCameraScanInterval(m) },
                        shape = SegmentedButtonDefaults.itemShape(i, com.homecore.smarthome.discovery.CAMERA_SCAN_INTERVALS_MINUTES.size),
                    ) { Text(if (arabic) "$m د" else "$m min") }
                }
            }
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
            androidx.compose.material3.TextButton(onClick = vm::resetDismissedCameras) {
                Text(if (arabic) "إظهار الكاميرات المتجاهلة (${cfg.dismissed.size})" else "Show dismissed cameras again (${cfg.dismissed.size})")
            }
        }
    }
}
