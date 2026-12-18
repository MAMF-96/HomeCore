import type { KmpFileEntry } from '../types/smartHome';

export const KMP_LOGIC_AND_UI_FILES: KmpFileEntry[] = [
  {
    path: 'composeApp/src/commonMain/kotlin/com/homecore/smarthome/repository/SmartHomeRepository.kt',
    category: 'Common',
    language: 'kotlin',
    summary: 'Interface + Mock, Live (Ktor REST/WebSocket), and Dynamic switching repository pattern.',
    code: `package com.homecore.smarthome.repository

import com.homecore.smarthome.model.*
import com.homecore.smarthome.storage.PreferencesStorage
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlin.random.Random

interface SmartHomeRepository {
    val devices: StateFlow<List<SmartDevice>>
    val logs: StateFlow<List<DebugLogEntry>>
    suspend fun sendCommand(command: DeviceCommand, channel: String = "Device"): Result<SmartDevice>
    suspend fun activateScene(scene: SmartScene): Result<Unit>
    suspend fun testConnection(config: HubConfig): Result<String>
    fun clearLogs()
}

class MockSmartHomeRepository(
    private val prefs: PreferencesStorage,
    initialDevices: List<SmartDevice>
) : SmartHomeRepository {
    private val _devices = MutableStateFlow(initialDevices)
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()

    private val _logs = MutableStateFlow<List<DebugLogEntry>>(emptyList())
    override val logs: StateFlow<List<DebugLogEntry>> = _logs.asStateFlow()

    override suspend fun sendCommand(command: DeviceCommand, channel: String): Result<SmartDevice> {
        val latency = prefs.mockLatencyMs.value
        delay(latency)

        if (prefs.simulateErrors.value && Random.nextFloat() < 0.4f) {
            appendLog(channel, "ERROR: ACK timeout for \${command.deviceId}", isError = true, latencyMs = latency)
            return Result.failure(IllegalStateException("Simulated timeout for \${command.deviceId}"))
        }

        var updated: SmartDevice? = null
        _devices.update { list ->
            list.map { dev ->
                if (dev.id == command.deviceId) {
                    val next = dev.copy(
                        isOn = command.isOn ?: dev.isOn,
                        brightness = command.brightness ?: dev.brightness,
                        colorTempKelvin = command.colorTempKelvin ?: dev.colorTempKelvin,
                        targetTempC = command.targetTempC ?: dev.targetTempC,
                        acMode = command.acMode ?: dev.acMode,
                        powerWatts = if (command.isOn == false) 0.0 else dev.powerWatts
                    )
                    updated = next
                    next
                } else dev
            }
        }

        val result = updated ?: return Result.failure(NoSuchElementException(command.deviceId))
        appendLog(channel, "Updated \${result.name} (on=\${result.isOn})", latencyMs = latency)
        return Result.success(result)
    }

    override suspend fun activateScene(scene: SmartScene): Result<Unit> {
        delay(prefs.mockLatencyMs.value)
        scene.commands.forEach { sendCommand(it, channel = "Scene") }
        return Result.success(Unit)
    }

    override suspend fun testConnection(config: HubConfig): Result<String> {
        delay(prefs.mockLatencyMs.value)
        return Result.success("Mock hub ok (\${config.brokerHost}:\${config.mqttPort})")
    }

    override fun clearLogs() { _logs.value = emptyList() }

    private fun appendLog(channel: String, summary: String, isError: Boolean = false, latencyMs: Long? = null) {
        val entry = DebugLogEntry(
            id = "log-\${Random.nextInt()}",
            timestamp = "now",
            source = RepositorySource.MOCK,
            channel = channel,
            summary = summary,
            isError = isError,
            latencyMs = latencyMs
        )
        _logs.update { (listOf(entry) + it).take(100) }
    }
}

class LiveSmartHomeRepository(
    private val httpClient: HttpClient,
    private val prefs: PreferencesStorage
) : SmartHomeRepository {
    private val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()

    private val _logs = MutableStateFlow<List<DebugLogEntry>>(emptyList())
    override val logs: StateFlow<List<DebugLogEntry>> = _logs.asStateFlow()

    override suspend fun sendCommand(command: DeviceCommand, channel: String): Result<SmartDevice> = runCatching {
        val config = prefs.loadHubConfig()
        val scheme = if (config.useTls) "https" else "http"
        httpClient.post("$scheme://\${config.brokerHost}:\${config.httpPort}/api/devices/\${command.deviceId}") {
            contentType(ContentType.Application.Json)
            setBody(command)
        }
        error("Parse live response into SmartDevice")
    }

    override suspend fun activateScene(scene: SmartScene): Result<Unit> = runCatching {
        val config = prefs.loadHubConfig()
        val scheme = if (config.useTls) "https" else "http"
        httpClient.post("$scheme://\${config.brokerHost}:\${config.httpPort}/api/scenes/\${scene.id}")
    }

    override suspend fun testConnection(config: HubConfig): Result<String> = runCatching {
        val scheme = if (config.useTls) "https" else "http"
        val response = httpClient.get("$scheme://\${config.brokerHost}:\${config.httpPort}/health")
        "Hub reachable: HTTP \${response.status.value}"
    }

    override fun clearLogs() { _logs.value = emptyList() }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DynamicSmartHomeRepository(
    private val prefs: PreferencesStorage,
    private val mockRepo: MockSmartHomeRepository,
    private val liveRepo: LiveSmartHomeRepository,
    scope: CoroutineScope
) : SmartHomeRepository {
    private val activeRepo: Flow<SmartHomeRepository> = prefs.isMockModeEnabled
        .map { isMock -> if (isMock) mockRepo else liveRepo }

    override val devices: StateFlow<List<SmartDevice>> = activeRepo
        .flatMapLatest { it.devices }
        .stateIn(scope, SharingStarted.Eagerly, mockRepo.devices.value)

    override val logs: StateFlow<List<DebugLogEntry>> = activeRepo
        .flatMapLatest { it.logs }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun current(): SmartHomeRepository = if (prefs.isMockModeEnabled.value) mockRepo else liveRepo

    override suspend fun sendCommand(command: DeviceCommand, channel: String) = current().sendCommand(command, channel)
    override suspend fun activateScene(scene: SmartScene) = current().activateScene(scene)
    override suspend fun testConnection(config: HubConfig) = current().testConnection(config)
    override fun clearLogs() = current().clearLogs()
}`,
  },
  {
    path: 'composeApp/src/commonMain/kotlin/com/homecore/smarthome/voice/VoiceAssistantAdapter.kt',
    category: 'Common',
    language: 'kotlin',
    summary: 'Converts internal devices/commands to Alexa Directives v3 and Google Smart Home SYNC/QUERY/EXECUTE JSON.',
    code: `package com.homecore.smarthome.voice

import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.SmartDevice
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

class VoiceAssistantAdapter {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun toAlexaDirective(device: SmartDevice, command: DeviceCommand): String {
        val (namespace, name, payload) = when {
            command.brightness != null -> Triple(
                "Alexa.BrightnessController",
                "SetBrightness",
                buildJsonObject { put("brightness", command.brightness) }
            )
            command.targetTempC != null -> Triple(
                "Alexa.ThermostatController",
                "SetTargetTemperature",
                buildJsonObject {
                    putJsonObject("targetSetpoint") {
                        put("value", command.targetTempC)
                        put("scale", "CELSIUS")
                    }
                }
            )
            command.acMode != null -> Triple(
                "Alexa.ThermostatController",
                "SetThermostatMode",
                buildJsonObject {
                    putJsonObject("thermostatMode") { put("value", command.acMode.name) }
                }
            )
            else -> Triple(
                "Alexa.PowerController",
                if (command.isOn == false) "TurnOff" else "TurnOn",
                buildJsonObject {}
            )
        }

        val obj = buildJsonObject {
            putJsonObject("directive") {
                putJsonObject("header") {
                    put("namespace", namespace)
                    put("name", name)
                    put("payloadVersion", "3")
                }
                putJsonObject("endpoint") {
                    put("endpointId", device.id)
                }
                put("payload", payload)
            }
        }
        return json.encodeToString(obj)
    }

    fun toGoogleSyncPayload(devices: List<SmartDevice>): String {
        val obj = buildJsonObject {
            putJsonObject("payload") {
                put("agentUserId", "homecore-user-01")
                putJsonArray("devices") {
                    devices.forEach { d ->
                        addJsonObject {
                            put("id", d.id)
                            put("type", when (d.type) {
                                DeviceType.LIGHT -> "action.devices.types.LIGHT"
                                DeviceType.AC -> "action.devices.types.AC_UNIT"
                                DeviceType.SENSOR -> "action.devices.types.SENSOR"
                                DeviceType.SWITCH -> "action.devices.types.OUTLET"
                            })
                            putJsonObject("name") {
                                put("name", d.name)
                                putJsonArray("nicknames") { add(d.name); add(d.nameAr) }
                            }
                            put("roomHint", d.room.labelEn)
                        }
                    }
                }
            }
        }
        return json.encodeToString(obj)
    }

    fun parseAlexaDirective(rawJson: String): DeviceCommand? = runCatching {
        val root = json.parseToJsonElement(rawJson).jsonObject["directive"]?.jsonObject ?: return null
        val header = root["header"]?.jsonObject ?: return null
        val endpointId = root["endpoint"]?.jsonObject?.get("endpointId")?.jsonPrimitive?.content ?: return null
        val payload = root["payload"]?.jsonObject ?: buildJsonObject {}
        val name = header["name"]?.jsonPrimitive?.content ?: return null

        when (name) {
            "TurnOn" -> DeviceCommand(endpointId, isOn = true)
            "TurnOff" -> DeviceCommand(endpointId, isOn = false)
            "SetBrightness" -> DeviceCommand(endpointId, isOn = true, brightness = payload["brightness"]?.jsonPrimitive?.intOrNull)
            "SetTargetTemperature" -> DeviceCommand(
                endpointId,
                isOn = true,
                targetTempC = payload["targetSetpoint"]?.jsonObject?.get("value")?.jsonPrimitive?.intOrNull
            )
            "SetThermostatMode" -> DeviceCommand(
                endpointId,
                isOn = true,
                acMode = payload["thermostatMode"]?.jsonObject?.get("value")?.jsonPrimitive?.content
                    ?.let { runCatching { AcMode.valueOf(it) }.getOrNull() }
            )
            else -> null
        }
    }.getOrNull()
}`,
  },
  {
    path: 'composeApp/src/commonMain/kotlin/com/homecore/smarthome/voice/VoiceCommandHandler.kt',
    category: 'Common',
    language: 'kotlin',
    summary: 'Unified English & Arabic command parser mapping speech/text directly to repository actions.',
    code: `package com.homecore.smarthome.voice

import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.repository.SmartHomeRepository

class VoiceCommandHandler(
    private val repository: SmartHomeRepository
) {
    suspend fun executePhrase(rawPhrase: String): Result<String> {
        val text = rawPhrase.trim().lowercase()
        val devices = repository.devices.value

        val isOff = text.contains("off") || text.contains("اطفي") || text.contains("اغلق")
        val isOn = text.contains("on") || text.contains("شغل") || text.contains("افتح")
        val number = Regex("\\\\d{1,3}").find(text)?.value?.toIntOrNull()

        val roomHint = when {
            text.contains("living") || text.contains("الصالة") -> RoomId.LIVING_ROOM
            text.contains("bedroom") || text.contains("النوم") -> RoomId.BEDROOM
            text.contains("kitchen") || text.contains("المطبخ") -> RoomId.KITCHEN
            else -> null
        }

        val target = when {
            text.contains("ac") || text.contains("مكيف") || text.contains("تكييف") ->
                devices.firstOrNull { it.type == DeviceType.AC && (roomHint == null || it.room == roomHint) }
            text.contains("light") || text.contains("نور") || text.contains("مصباح") ->
                devices.firstOrNull { it.type == DeviceType.LIGHT && (roomHint == null || it.room == roomHint) }
            else -> devices.firstOrNull {
                it.type != DeviceType.SENSOR && (text.contains(it.name.lowercase()) || text.contains(it.nameAr))
            }
        } ?: return Result.failure(IllegalArgumentException("No matching device for '$rawPhrase'"))

        val command = when (target.type) {
            DeviceType.AC if number in 16..30 -> DeviceCommand(target.id, isOn = true, targetTempC = number, acMode = AcMode.COOL)
            DeviceType.LIGHT if number in 0..100 -> DeviceCommand(target.id, isOn = number > 0, brightness = number)
            else -> DeviceCommand(target.id, isOn = if (isOff) false else if (isOn) true else !target.isOn)
        }

        return repository.sendCommand(command, channel = "Voice")
            .map { "Updated \${it.name}" }
    }
}`,
  },
  {
    path: 'composeApp/src/commonMain/kotlin/com/homecore/smarthome/ui/App.kt',
    category: 'UI',
    language: 'kotlin',
    summary: 'Adaptive Compose Multiplatform root shell with NavigationRail (Desktop), BottomBar (Mobile), RTL LayoutDirection, and Mock banner.',
    code: `package com.homecore.smarthome.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.storage.PreferencesStorage

enum class HomeTab(val label: String) { Home("Home"), Scenes("Scenes"), Devices("Devices"), Settings("Settings") }

@Composable
fun HomeCoreApp(prefs: PreferencesStorage) {
    val isMock by prefs.isMockModeEnabled.collectAsState()
    val lang by prefs.languageCode.collectAsState()
    var activeTab by remember { mutableStateOf(HomeTab.Home) }
    var bannerDismissed by remember { mutableStateOf(false) }

    val layoutDir = if (lang == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr

    CompositionLocalProvider(LocalLayoutDirection provides layoutDir) {
        MaterialTheme(
            colorScheme = darkColorScheme(
                background = Color(0xFF080B10),
                surface = Color(0xFF101621),
                primary = Color(0xFFF59E0B),
                onPrimary = Color(0xFF0F172A)
            )
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize().background(Color(0xFF080B10))) {
                val isExpanded = maxWidth >= 840.dp

                Column(Modifier.fillMaxSize()) {
                    AnimatedVisibility(visible = isMock && !bannerDismissed) {
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .background(Color(0xFF451A03))
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("MOCK MODE ACTIVE — Simulated devices & latency", color = Color(0xFFFCD34D))
                            TextButton(onClick = { bannerDismissed = true }) { Text("Dismiss") }
                        }
                    }

                    if (isExpanded) {
                        Row(Modifier.weight(1f)) {
                            NavigationRail(containerColor = Color(0xCC0D121B)) {
                                HomeTab.entries.forEach { tab ->
                                    NavigationRailItem(
                                        selected = activeTab == tab,
                                        onClick = { activeTab = tab },
                                        icon = { Icon(tabIcon(tab), contentDescription = tab.label) },
                                        label = { Text(tab.label) }
                                    )
                                }
                            }
                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                Text("Screen: \${activeTab.label}", color = Color.White, modifier = Modifier.padding(24.dp))
                            }
                        }
                    } else {
                        Scaffold(
                            bottomBar = {
                                NavigationBar(containerColor = Color(0xE60D121B)) {
                                    HomeTab.entries.forEach { tab ->
                                        NavigationBarItem(
                                            selected = activeTab == tab,
                                            onClick = { activeTab = tab },
                                            icon = { Icon(tabIcon(tab), contentDescription = tab.label) },
                                            label = { Text(tab.label) }
                                        )
                                    }
                                }
                            }
                        ) { padding ->
                            Box(Modifier.padding(padding).fillMaxSize()) {
                                Text("Screen: \${activeTab.label}", color = Color.White, modifier = Modifier.padding(16.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun tabIcon(tab: HomeTab) = when (tab) {
    HomeTab.Home -> Icons.Rounded.Home
    HomeTab.Scenes -> Icons.Rounded.AutoAwesome
    HomeTab.Devices -> Icons.Rounded.Devices
    HomeTab.Settings -> Icons.Rounded.Settings
}`,
  },
  {
    path: 'composeApp/src/commonMain/kotlin/com/homecore/smarthome/ui/DeveloperModeScreen.kt',
    category: 'UI',
    language: 'kotlin',
    summary: 'Developer Mode controls with Mock switch, latency slider, error injection toggle, and Live Debug Console.',
    code: `package com.homecore.smarthome.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.repository.SmartHomeRepository
import com.homecore.smarthome.storage.PreferencesStorage

@Composable
fun DeveloperModeScreen(
    prefs: PreferencesStorage,
    repository: SmartHomeRepository,
    onSimulateAlexa: () -> Unit,
    onTestHub: () -> Unit
) {
    val isMock by prefs.isMockModeEnabled.collectAsState()
    val latency by prefs.mockLatencyMs.collectAsState()
    val simErrors by prefs.simulateErrors.collectAsState()
    val logs by repository.logs.collectAsState()

    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Developer Mode", style = MaterialTheme.typography.headlineSmall, color = Color.White)

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column {
                Text("Mock Mode", color = Color.White)
                Text("Switches DynamicSmartHomeRepository instantly", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            }
            Switch(checked = isMock, onCheckedChange = prefs::setMockModeEnabled)
        }

        Column {
            Text("Simulated Latency: \${latency} ms", color = Color.White)
            Slider(
                value = latency.toFloat(),
                onValueChange = { prefs.setMockLatencyMs(it.toLong()) },
                valueRange = 0f..2000f,
                enabled = isMock
            )
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Simulate Random Errors", color = Color.White)
            Switch(checked = simErrors, onCheckedChange = prefs::setSimulateErrors, enabled = isMock)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onTestHub) { Text("Test Hub Connection") }
            Button(onClick = onSimulateAlexa) { Text("Simulate Alexa Directive") }
        }

        Text("Live Traffic Console", color = Color(0xFFF59E0B))
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f)
                .background(Color(0xFF05070B))
                .padding(12.dp)
        ) {
            items(logs, key = { it.id }) { entry ->
                Text(
                    text = "[\${entry.source}] [\${entry.channel}] \${entry.summary}",
                    fontFamily = FontFamily.Monospace,
                    color = if (entry.isError) Color(0xFFF87171) else Color(0xFFCBD5E1),
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            }
        }
    }
}`,
  },
];
