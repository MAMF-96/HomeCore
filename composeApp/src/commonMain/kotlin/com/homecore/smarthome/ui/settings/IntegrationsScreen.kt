package com.homecore.smarthome.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.SettingsInputAntenna
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import com.homecore.smarthome.model.CameraProtocol
import com.homecore.smarthome.ui.components.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import com.homecore.smarthome.ui.components.Switch
import androidx.compose.material3.Text
import com.homecore.smarthome.ui.components.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.model.normalizeV720DeviceId
import com.homecore.smarthome.model.IntegrationStatus
import com.homecore.smarthome.presentation.AppTab
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.theme.HomeColors

fun IntegrationKind.color(): Color = when (this) {
    IntegrationKind.MQTT -> HomeColors.Violet
    IntegrationKind.SHELLY -> HomeColors.Cyan
    IntegrationKind.TASMOTA -> HomeColors.Amber
    IntegrationKind.ESPHOME -> HomeColors.Mint
    IntegrationKind.CAMERA -> HomeColors.Coral
    IntegrationKind.V720 -> HomeColors.Coral
    IntegrationKind.PV_NOVATEK -> HomeColors.Coral
    IntegrationKind.HUE -> HomeColors.Amber
    IntegrationKind.CAST -> HomeColors.Cyan
    IntegrationKind.SONOS -> HomeColors.Violet
    IntegrationKind.WEATHER -> HomeColors.Cyan
    IntegrationKind.CALENDAR -> HomeColors.Mint
    IntegrationKind.ZWAVE -> HomeColors.Cyan
    IntegrationKind.MATTER -> HomeColors.Violet
}

private fun IntegrationKind.icon() = when (this) {
    IntegrationKind.MQTT -> com.homecore.smarthome.ui.theme.Lucide.Server
    IntegrationKind.SHELLY -> com.homecore.smarthome.ui.theme.Lucide.PlugZap
    IntegrationKind.TASMOTA -> com.homecore.smarthome.ui.theme.Lucide.Wifi
    IntegrationKind.ESPHOME -> com.homecore.smarthome.ui.theme.Lucide.Terminal
    IntegrationKind.CAMERA -> com.homecore.smarthome.ui.theme.Lucide.Video
    IntegrationKind.V720 -> com.homecore.smarthome.ui.theme.Lucide.Video
    IntegrationKind.PV_NOVATEK -> com.homecore.smarthome.ui.theme.Lucide.Video
    IntegrationKind.HUE -> com.homecore.smarthome.ui.theme.Lucide.Lightbulb
    IntegrationKind.CAST -> com.homecore.smarthome.ui.theme.Lucide.Monitor
    IntegrationKind.SONOS -> com.homecore.smarthome.ui.theme.Lucide.Volume2
    IntegrationKind.WEATHER -> com.homecore.smarthome.ui.theme.Lucide.Sun
    IntegrationKind.CALENDAR -> com.homecore.smarthome.ui.theme.Lucide.FileCode2
    IntegrationKind.ZWAVE -> com.homecore.smarthome.ui.theme.Lucide.Wifi
    IntegrationKind.MATTER -> com.homecore.smarthome.ui.theme.Lucide.Server
}

/** Manage the ecosystems the standalone Local Hub talks to: add, pause, remove — with live health. */
@Composable
fun IntegrationsScreen(vm: SmartHomeViewModel, arabic: Boolean, onBack: () -> Unit) {
    val list by vm.localIntegrations.collectAsState()
    var editing by remember { mutableStateOf<IntegrationConfig?>(null) }
    var adding by remember { mutableStateOf<IntegrationKind?>(null) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 28.dp),
    ) {
        Column(Modifier.widthIn(max = 1020.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                    Icon(com.homecore.smarthome.ui.theme.Lucide.ArrowLeft, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (arabic) "التكاملات المحلية" else "Local Integrations", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        if (arabic) "التطبيق هو المحور — يتحدث مع أجهزتك مباشرة، بدون سحابة ولا خادم."
                        else "The app is the hub — it talks to your devices directly. No cloud, no server.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { vm.selectTab(AppTab.DEVICES); onBack() }, borderColor = HomeColors.Cyan.copy(alpha = 0.3f), contentPadding = 18.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    com.homecore.smarthome.ui.components.IconTile(com.homecore.smarthome.ui.theme.Lucide.Radar, HomeColors.Cyan, size = 36.dp, iconSize = 18.dp, radius = 10.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (arabic) "ابحث في شبكتي" else "Scan my network", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (arabic) "يعثر تلقائياً على Shelly وTasmota وESPHome وMQTT وكاميرات IP وHue وCast وSonos" else "Auto-finds Shelly, Tasmota, ESPHome, MQTT brokers, IP cameras, Hue, Cast & Sonos",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            com.homecore.smarthome.ui.discovery.NewNetworkDevicesCard(vm, arabic)

            if (list.isEmpty()) {
                Text(
                    if (arabic) "لا تكاملات بعد. ابدأ بوسيط MQTT إن كان لديك Zigbee2MQTT، أو أضف جهازاً بعنوانه."
                    else "No integrations yet. Start with your MQTT broker if you run Zigbee2MQTT, or add a device by its IP.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            list.forEach { st -> IntegrationRow(st, arabic, vm, onEdit = { editing = st.config }) }

            com.homecore.smarthome.ui.components.SectionCaption(if (arabic) "إضافة تكامل" else "Add Integration", Modifier.padding(top = 12.dp))
            IntegrationKind.entries.forEach { k ->
                GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { adding = k }, contentPadding = 14.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        KindBadge(k)
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(if (arabic) k.labelAr else k.label, fontWeight = FontWeight.SemiBold)
                            Text(when {
                                arabic && k == IntegrationKind.CAMERA -> "كاميرات Wi-Fi تدعم ONVIF أو RTSP أو MJPEG أو اللقطات"
                                arabic && k == IntegrationKind.V720 -> "كاميرات A9 / Naxclow الصغيرة عبر نقطة الاتصال الخاصة بها (تجريبي)"
                                arabic && k == IntegrationKind.PV_NOVATEK -> "كاميرات LawMate PV (تطبيق PV Cam Viewer، مثل كوب القهوة PV-CC10W) عبر شبكة Wi-Fi الخاصة بها"
                                else -> k.blurb
                            }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(com.homecore.smarthome.ui.theme.Lucide.Plus, null, Modifier.size(16.dp), tint = k.color())
                    }
                }
            }
        }
    }

    val dialogKind = adding ?: editing?.kind
    if (dialogKind != null) {
        IntegrationDialog(
            initial = editing ?: IntegrationConfig("", dialogKind, if (arabic) dialogKind.labelAr else dialogKind.label, dialogKind.defaultHost),
            arabic = arabic,
            pairHue = vm::pairHueBridge,
            onSave = { vm.addIntegration(it); adding = null; editing = null },
            onDismiss = { adding = null; editing = null },
        )
    }
}

/** The camera kinds the Cameras tab offers when adding: IP camera, V720 and PV. */
val CAMERA_INTEGRATION_KINDS = listOf(IntegrationKind.CAMERA, IntegrationKind.V720, IntegrationKind.PV_NOVATEK)

/** Cameras tab "Add camera": pick one of [CAMERA_INTEGRATION_KINDS], then the usual integration form. */
@Composable
fun AddCameraFlow(vm: SmartHomeViewModel, arabic: Boolean, onDismiss: () -> Unit) {
    var kind by remember { mutableStateOf<IntegrationKind?>(null) }
    val k = kind
    if (k != null) {
        IntegrationDialog(
            initial = IntegrationConfig("", k, if (arabic) k.labelAr else k.label, k.defaultHost),
            arabic = arabic,
            pairHue = vm::pairHueBridge,
            onSave = { vm.addIntegration(it); onDismiss() },
            onDismiss = onDismiss,
        )
        return
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        GlassPanel(Modifier.fillMaxWidth(), strong = true, contentPadding = 16.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (arabic) "إضافة كاميرا" else "Add a camera", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                CAMERA_INTEGRATION_KINDS.forEach { c ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { kind = c }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KindBadge(c)
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(if (arabic) c.labelAr else c.label, fontWeight = FontWeight.SemiBold)
                            Text(
                                when {
                                    arabic && c == IntegrationKind.CAMERA -> "كاميرات Wi-Fi تدعم ONVIF أو RTSP أو MJPEG أو اللقطات"
                                    arabic && c == IntegrationKind.V720 -> "كاميرات A9 / Naxclow الصغيرة عبر نقطة الاتصال الخاصة بها"
                                    arabic && c == IntegrationKind.PV_NOVATEK -> "كاميرات LawMate PV عبر شبكة Wi-Fi الخاصة بها"
                                    else -> c.blurb
                                },
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") } }
            }
        }
    }
}

@Composable
private fun KindBadge(k: IntegrationKind) {
    com.homecore.smarthome.ui.components.IconTile(k.icon(), k.color(), size = 40.dp, iconSize = 18.dp, radius = 12.dp)
}

@Composable
private fun IntegrationRow(st: IntegrationStatus, arabic: Boolean, vm: SmartHomeViewModel, onEdit: () -> Unit) {
    val (dot, label) = when (val h = st.health) {
        IntegrationHealth.Online -> HomeColors.Mint to (if (arabic) "متصل · ${st.deviceCount} جهاز" else "Online · ${st.deviceCount} devices")
        IntegrationHealth.Connecting -> HomeColors.Amber to (if (arabic) "جارٍ الاتصال…" else "Connecting…")
        is IntegrationHealth.Failed -> HomeColors.Coral to h.message
        IntegrationHealth.Stopped -> Color.Gray to (if (st.config.enabled) (if (arabic) "متوقف" else "Stopped") else (if (arabic) "موقوف مؤقتاً" else "Paused"))
    }
    GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onEdit), contentPadding = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            KindBadge(st.config.kind)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(st.config.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                    Text("  ·  " + st.config.kind.name, fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                    Text("${st.config.host}:${st.config.port}  ·  ", fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    Text(label, fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 12.sp, color = if (st.health is IntegrationHealth.Online) HomeColors.Mint else dot, maxLines = 2)
                }
            }
            Switch(checked = st.config.enabled, onCheckedChange = { vm.setIntegrationEnabled(st.config.id, it) })
            Box(Modifier.padding(start = 8.dp).size(36.dp).clip(RoundedCornerShape(8.dp)).clickable { vm.removeIntegration(st.config.id) }, contentAlignment = Alignment.Center) {
                Icon(com.homecore.smarthome.ui.theme.Lucide.Trash2, if (arabic) "حذف" else "Remove", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun IntegrationDialog(
    initial: IntegrationConfig, arabic: Boolean, onSave: (IntegrationConfig) -> Unit, onDismiss: () -> Unit,
    pairHue: (suspend (host: String, port: Int) -> Result<com.homecore.smarthome.integration.hue.HuePairResult>)? = null,
) {
    var name by remember { mutableStateOf(initial.name) }
    var host by remember { mutableStateOf(initial.host) }
    var port by remember { mutableStateOf(initial.port.toString()) }
    var user by remember { mutableStateOf(initial.username) }
    var pass by remember { mutableStateOf(initial.password) }
    var dp by remember { mutableStateOf(initial.discoveryPrefix) }
    var z2m by remember { mutableStateOf(initial.zigbee2mqttPrefix) }
    var camProto by remember { mutableStateOf(initial.cameraProtocol) }
    var streamPath by remember { mutableStateOf(initial.streamPath) }
    var snapPath by remember { mutableStateOf(initial.snapshotPath) }
    var v720Id by remember { mutableStateOf(initial.v720DeviceId) }
    var options by remember { mutableStateOf(initial.options) }
    fun setOpt(key: String, value: String) { options = if (value.isBlank()) options - key else options + (key to value) }
    val k = initial.kind
    Dialog(onDismissRequest = onDismiss) {
        GlassPanel(Modifier.widthIn(max = 480.dp).fillMaxWidth(), strong = true, opaque = true, contentPadding = 20.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    KindBadge(k); Spacer(Modifier.width(12.dp))
                    Text(if (arabic) k.labelAr else k.label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
                Text(
                    when (k) {
                        IntegrationKind.MQTT -> if (arabic) "يكتشف تلقائياً أجهزة Zigbee2MQTT وTasmota وأي جهاز يدعم اكتشاف Home Assistant." else "Auto-discovers Zigbee2MQTT, Tasmota and every device that speaks Home Assistant MQTT discovery."
                        IntegrationKind.SHELLY -> if (arabic) "أدخل عنوان IP لجهاز Shelly." else "Enter the Shelly's IP address. Gen1 and Gen2+ are both supported."
                        IntegrationKind.TASMOTA -> if (arabic) "أدخل عنوان IP لجهاز Tasmota." else "Enter the Tasmota device's IP address."
                        IntegrationKind.ESPHOME -> if (arabic) "يتطلب تفعيل web_server في ESPHome." else "Requires `web_server:` in the node's ESPHome YAML."
                        IntegrationKind.CAMERA -> if (arabic) "أدخل عنوان IP للكاميرا. «تلقائي» يجرّب ONVIF ثم مسارات MJPEG واللقطات الشائعة ثم RTSP. اسم المستخدم وكلمة المرور هما حساب الكاميرا (ONVIF/RTSP)."
                            else "Enter the camera's IP. Auto tries ONVIF, then common MJPEG & snapshot paths, then RTSP. Username/password are the camera's own (ONVIF/RTSP) account."
                        IntegrationKind.V720 -> if (arabic) "اربط شبكة Wi-Fi لهذا الجهاز بنقطة اتصال الكاميرا (اسمها عادةً يبدأ بـ Nax_ أو بمعرّف الكاميرا، مثل Nax_22000C013F96)، ثم أضِفها. العنوان الافتراضي 192.168.169.1 والمنفذ 6123. ميزة تجريبية: الفيديو والاستماع والأشعة تحت الحمراء والقلب وإعادة التشغيل."
                            else "Connect this device's Wi-Fi to the camera hotspot (name usually starts with Nax_ or the camera ID, e.g. Nax_22000C013F96), then add. Default address 192.168.169.1, port 6123. Experimental: video, listen, IR, flip, reboot."
                        IntegrationKind.PV_NOVATEK -> if (arabic) "اربط شبكة Wi-Fi لهذا الجهاز بشبكة الكاميرا (كلمة المرور الافتراضية 88888888)، ثم أضِفها. العنوان الافتراضي 192.168.1.254 والمنفذ 80، بلا اسم مستخدم أو كلمة مرور. يدعم البث المباشر والتسجيل والتصوير على بطاقة الكاميرا وتصفح البطاقة وتنزيل الملفات. يكتشف تلقائياً طرازات Novatek (33 طرازاً، منها PV-CC10W) وطرازات HiSilicon (PV-WT20W وPW-350 على 192.168.0.1). طرازات iCatch (مثل PV-1000AHD وPV-DY40UW وUHD-300W) والطرازات القديمة على 192.168.100.x تستخدم مكتبات مغلقة وغير مدعومة."
                            else "Join this device's Wi-Fi to the camera's network (password 88888888 by default), then add. Default address 192.168.1.254, port 80, no username or password. Live view, record & photo onto the camera's SD card, SD browser and downloads. Detects Novatek models (33, incl. PV-CC10W) and HiSilicon models (PV-WT20W, PW-350 on 192.168.0.1) automatically. iCatch models (PV-1000AHD, PV-DY40UW, UHD-300W…) and the older 192.168.100.x P2P models use closed native SDKs and aren't supported."
                        IntegrationKind.HUE -> if (arabic) "اضغط زر الربط على جسر Hue ثم اضغط «إقران» (الشهادة تُثبَّت عند أول اتصال)." else "Press the link button on the Hue bridge, then tap Pair. The bridge's certificate is pinned on first use."
                        IntegrationKind.CAST -> if (arabic) "أدخل عنوان IP لجهاز Chromecast أو مكبر Nest أو تلفاز Android." else "Enter the IP of a Chromecast, Google / Nest speaker or Android TV."
                        IntegrationKind.SONOS -> if (arabic) "أدخل عنوان IP لمكبر Sonos (المنفذ 1400)." else "Enter the Sonos speaker's IP (port 1400)."
                        IntegrationKind.WEATHER -> if (arabic) "طقس Open-Meteo بدون مفتاح. اترك الإحداثيات فارغة لاستخدام موقع المنزل." else "Open-Meteo weather, no API key. Leave the coordinates empty to use the home location."
                        IntegrationKind.CALENDAR -> if (arabic) "خادم CalDAV أو رابط iCal للقراءة فقط." else "A CalDAV server or a read-only iCal (.ics) URL."
                        IntegrationKind.ZWAVE -> if (arabic) "اتصل بخادم zwave-js-server (WebSocket، المنفذ 3000). الإضافة والاستبعاد من إجراءات المسؤول." else "Connects to a zwave-js-server (WebSocket, port 3000). Include and exclude devices from the admin actions."
                        IntegrationKind.MATTER -> if (arabic) "اتصل بخادم python-matter-server (WebSocket، المنفذ 5580). الإضافة برمز الإعداد من إجراءات المسؤول." else "Connects to a python-matter-server (WebSocket, port 5580). Commission devices with their setup code from the admin actions."
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(name, { name = it }, label = { Text(if (arabic) "الاسم" else "Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (k != IntegrationKind.CALENDAR) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(host, { host = it.trim() }, label = { Text(if (arabic) "العنوان" else "IP / host") }, singleLine = true,
                        placeholder = { Text("192.168.1.50") }, modifier = Modifier.weight(2f))
                    OutlinedTextField(port, { port = it.filter(Char::isDigit) }, label = { Text(if (arabic) "المنفذ" else "Port") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                }
                val hasCredentials = k != IntegrationKind.V720 && k != IntegrationKind.PV_NOVATEK && k != IntegrationKind.HUE &&
                    k != IntegrationKind.CAST && k != IntegrationKind.SONOS && k != IntegrationKind.WEATHER
                if (hasCredentials) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(user, { user = it }, label = { Text(if (arabic) "المستخدم (اختياري)" else "Username (optional)") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(pass, { pass = it }, label = { Text(if (arabic) "كلمة المرور" else "Password") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.weight(1f))
                }
                if (k == IntegrationKind.V720) V720Fields(arabic, v720Id) { v720Id = it }
                if (k == IntegrationKind.HUE && pairHue != null) HueFields(arabic, host, port.toIntOrNull() ?: 443, paired = pass.isNotBlank(), pairHue) { key, fp, bridgeId ->
                    pass = key
                    options = options + listOfNotNull(fp?.let { "fingerprint" to it }, "bridge_id" to bridgeId)
                }
                if (k == IntegrationKind.WEATHER) WeatherFields(arabic, options, ::setOpt)
                if (k == IntegrationKind.CALENDAR) CalendarFields(arabic, options, ::setOpt, user, { user = it }, pass, { pass = it })
                if (k == IntegrationKind.CAMERA) CameraFields(arabic, camProto, { camProto = it }, streamPath, { streamPath = it }, snapPath, { snapPath = it })
                if (k == IntegrationKind.MQTT) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(dp, { dp = it.trim() }, label = { Text("Discovery prefix") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(z2m, { z2m = it.trim() }, label = { Text("Zigbee2MQTT topic") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") }
                    Button(enabled = (host.isNotBlank() || k == IntegrationKind.CALENDAR) && !(k == IntegrationKind.HUE && pass.isBlank()) && !(k == IntegrationKind.CALENDAR && options["url"].isNullOrBlank()), onClick = {
                        onSave(initial.copy(
                            name = name.ifBlank { k.label }, host = if (k == IntegrationKind.CALENDAR) options["url"].orEmpty().substringAfter("://").substringBefore("/").substringBefore("@").substringAfterLast("@") else host, port = port.toIntOrNull() ?: k.defaultPort,
                            username = user, password = pass, discoveryPrefix = dp.ifBlank { "homeassistant" }, zigbee2mqttPrefix = z2m.ifBlank { "zigbee2mqtt" },
                            cameraProtocol = camProto, streamPath = streamPath.trim(), snapshotPath = snapPath.trim(),
                            v720DeviceId = normalizeV720DeviceId(v720Id), options = options,
                        ))
                    }) { Text(if (arabic) "حفظ والاتصال" else "Save & connect") }
                }
            }
        }
    }
}

@Composable
private fun CameraFields(
    arabic: Boolean,
    protocol: CameraProtocol, onProtocol: (CameraProtocol) -> Unit,
    streamPath: String, onStreamPath: (String) -> Unit,
    snapshotPath: String, onSnapshotPath: (String) -> Unit,
) {
    Text(if (arabic) "البروتوكول" else "Protocol", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    com.homecore.smarthome.ui.components.SegmentedTabs(
        items = CameraProtocol.entries, selected = protocol, onSelect = onProtocol,
        label = { p -> if (arabic && p == CameraProtocol.AUTO) "تلقائي" else if (p == CameraProtocol.SNAPSHOT) (if (arabic) "لقطة" else "Snap") else p.label },
    )
    Text(
        when (protocol) {
            CameraProtocol.AUTO -> if (arabic) "الأسهل: يكتشف الإعداد بنفسه." else "Easiest: figures the camera out by itself."
            CameraProtocol.MJPEG -> if (arabic) "بث JPEG متتابع عبر HTTP — يعمل على كل المنصات (ESP32-CAM، تطبيق IP Webcam…)." else "HTTP motion-JPEG — plays on every platform (ESP32-CAM, IP Webcam app…)."
            CameraProtocol.SNAPSHOT -> if (arabic) "صورة ثابتة كل ثانية — الأخف على الشبكة." else "A still every second — lightest on the network."
            CameraProtocol.RTSP -> if (arabic) "فيديو وصوت كاملان؛ العرض المباشر على أندرويد، ولقطات في غيره." else "Full video + audio; live on Android, snapshots elsewhere."
            CameraProtocol.ONVIF -> if (arabic) "يقرأ عناوين البث واللقطات من الكاميرا (Hikvision وDahua وReolink وTapo…)." else "Asks the camera for its stream & snapshot URLs (Hikvision, Dahua, Reolink, Tapo…)."
        },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (protocol != CameraProtocol.SNAPSHOT && protocol != CameraProtocol.ONVIF) OutlinedTextField(
        streamPath, onStreamPath, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(if (arabic) "مسار البث (اختياري)" else "Stream path (optional)") },
        placeholder = { Text(if (protocol == CameraProtocol.RTSP) "/live  ·  /h264  ·  /11  ·  /stream1" else "/video  ·  /mjpeg  ·  rtsp://…") },
    )
    OutlinedTextField(
        snapshotPath, onSnapshotPath, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(if (arabic) "مسار اللقطة (اختياري)" else "Snapshot path (optional)") },
        placeholder = { Text("/snapshot.jpg  ·  /cgi-bin/snapshot.cgi") },
    )
    Text(
        if (arabic) "كاميرا V720 / A9 (Naxclow) تعمل بنقطة اتصال؟ استخدم تكامل «كاميرا V720 (نقطة اتصال)» بدلاً من هذا."
        else "V720 / A9 (Naxclow) camera with its own hotspot? Use the “V720 camera (AP)” integration instead.",
        style = MaterialTheme.typography.bodySmall, color = HomeColors.Amber,
    )
}

@Composable
private fun V720Fields(arabic: Boolean, deviceId: String, onDeviceId: (String) -> Unit) {
    OutlinedTextField(
        deviceId, onDeviceId, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(if (arabic) "معرّف الكاميرا (اختياري)" else "Camera ID (optional)") },
        placeholder = { Text("Nax_22000C013F96") },
        supportingText = {
            val n = normalizeV720DeviceId(deviceId)
            Text(
                when {
                    deviceId.isBlank() -> if (arabic) "اتركه فارغاً ليُقرأ من الكاميرا. يمكنك لصق اسم الشبكة Nax_…" else "Leave blank to read it from the camera. You can paste the Nax_… hotspot name."
                    else -> (if (arabic) "سيُستخدم: " else "Will use: ") + n
                },
            )
        },
    )
    Text(
        if (arabic) "التحدث عبر الكاميرا غير مدعوم بعد. الاستماع يعمل على أندرويد وسطح المكتب."
        else "Talk-back isn't supported yet. Listening works on Android and desktop.",
        style = MaterialTheme.typography.bodySmall, color = HomeColors.Amber,
    )
}

@Composable
private fun HueFields(
    arabic: Boolean, host: String, port: Int, paired: Boolean,
    pairHue: suspend (String, Int) -> Result<com.homecore.smarthome.integration.hue.HuePairResult>,
    onPaired: (appKey: String, fingerprint: String?, bridgeId: String) -> Unit,
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf(paired) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(enabled = !busy && host.isNotBlank(), onClick = {
            busy = true; error = null
            scope.launch {
                pairHue(host, port)
                    .onSuccess { onPaired(it.appKey, it.fingerprint, it.bridgeId); done = true }
                    .onFailure { error = it.message }
                busy = false
            }
        }) { Text(if (busy) (if (arabic) "اضغط زر الجسر…" else "Press the bridge button…") else if (done) (if (arabic) "إعادة الإقران" else "Pair again") else (if (arabic) "إقران" else "Pair")) }
        if (done) Text(if (arabic) "تم الإقران ✓" else "Paired ✓", color = HomeColors.Mint, style = MaterialTheme.typography.bodySmall)
    }
    error?.let { Text(it, color = HomeColors.Coral, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun WeatherFields(arabic: Boolean, options: Map<String, String>, set: (String, String) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(options["latitude"].orEmpty(), { set("latitude", it.trim()) }, label = { Text(if (arabic) "خط العرض" else "Latitude") }, singleLine = true,
            placeholder = { Text(if (arabic) "موقع المنزل" else "home") }, modifier = Modifier.weight(1f))
        OutlinedTextField(options["longitude"].orEmpty(), { set("longitude", it.trim()) }, label = { Text(if (arabic) "خط الطول" else "Longitude") }, singleLine = true,
            placeholder = { Text(if (arabic) "موقع المنزل" else "home") }, modifier = Modifier.weight(1f))
    }
    val imperial = options["units"].equals("imperial", true)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (arabic) "وحدات إمبراطورية (°F, mph)" else "Imperial units (°F, mph)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = imperial, onCheckedChange = { set("units", if (it) "imperial" else "") })
    }
}

@Composable
private fun CalendarFields(
    arabic: Boolean, options: Map<String, String>, set: (String, String) -> Unit,
    user: String, onUser: (String) -> Unit, pass: String, onPass: (String) -> Unit,
) {
    val mode = options["mode"] ?: "ical"
    com.homecore.smarthome.ui.components.SegmentedTabs(
        items = listOf("ical", "caldav"), selected = mode, onSelect = { set("mode", it) },
        label = { if (it == "ical") "iCal URL" else "CalDAV" },
    )
    OutlinedTextField(
        options["url"].orEmpty(), { set("url", it.trim()) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(if (mode == "caldav") (if (arabic) "عنوان CalDAV" else "CalDAV URL") else (if (arabic) "رابط iCal" else "iCal (.ics) URL")) },
        placeholder = { Text(if (mode == "caldav") "https://dav.example.com/calendars/me/" else "https://example.com/calendar.ics") },
        visualTransformation = if (mode == "ical") PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        supportingText = if (mode == "ical") ({ Text(if (arabic) "الرابط قد يحتوي سراً؛ يُخفى ولا يُسجَّل." else "Feed URLs often contain a secret; it is hidden and never logged.") }) else null,
    )
    if (mode == "caldav") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(user, onUser, label = { Text(if (arabic) "المستخدم" else "Username") }, singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(pass, onPass, label = { Text(if (arabic) "كلمة المرور" else "Password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.weight(1f))
    }
    if (mode == "caldav") OutlinedTextField(
        options["calendar"].orEmpty(), { set("calendar", it) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(if (arabic) "اسم التقويم (اختياري)" else "Calendar name (optional)") },
    )
}
