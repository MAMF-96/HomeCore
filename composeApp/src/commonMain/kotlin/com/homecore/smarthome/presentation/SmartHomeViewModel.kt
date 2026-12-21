package com.homecore.smarthome.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.camerasOnly
import com.homecore.smarthome.model.smartHomeOnly
import com.homecore.smarthome.platform.AssistantIntent
import com.homecore.smarthome.platform.DeepLinkRouter
import com.homecore.smarthome.platform.VoiceInputState
import com.homecore.smarthome.voice.AssistantKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class AppTab { HOME, CAMERAS, SCENES, DEVICES, SETTINGS, DASHBOARDS, AUTOMATIONS, HELPERS, DEVTOOLS, SYSTEM }

data class UiMessage(val text: String, val isError: Boolean = false)

data class DiscoveryState(
    val scanning: Boolean = false,
    val found: List<DiscoveredDevice> = emptyList(),
    val pairing: String? = null,
    val paired: Set<String> = emptySet(),
)

data class CommandPaletteState(
    val open: Boolean = false,
    val text: String = "",
    val busy: Boolean = false,
    val lastResult: UiMessage? = null,
)

private const val KEY_CAMERA_COLUMNS = "camera_grid_columns"

class SmartHomeViewModel(private val c: AppContainer) : ViewModel() {
    private val repo = c.repository
    private val prefs = c.preferences
    val haptics = c.platform.haptics
    val voiceInput = c.platform.voiceInput

    /** Every device, cameras included (device lookup, inspector). Smart-home lists use [smartDevices]. */
    val devices = repo.devices
    /** Lights, switches, ACs and sensors: what Home, Devices, scenes, automations and voice work with. */
    val smartDevices: StateFlow<List<SmartDevice>> = repo.devices.map { it.smartHomeOnly() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, repo.devices.value.smartHomeOnly())
    /** Cameras only: the Cameras tab. */
    val cameras: StateFlow<List<SmartDevice>> = repo.devices.map { it.camerasOnly() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, repo.devices.value.camerasOnly())
    val scenes = repo.scenes
    val automations = repo.automations
    val connection = repo.connectionState
    val logs = c.logger.entries
    val assistants = c.assistantIntegrations.status
    val logbook = c.history.logbook
    val history = c.history.history
    val energyKwh = c.history.energyKwh
    val energySince = c.history.startedAt

    val isMockMode = prefs.isMockModeEnabled
    val isDeveloperMode = prefs.isDeveloperModeUnlocked
    val latencyMs = prefs.mockLatencyMs
    val simulateErrors = prefs.simulateErrors
    val languageCode = prefs.languageCode
    val isDarkTheme = prefs.isDarkTheme
    val hubConfig = prefs.hubConfig
    val webhookUrl = prefs.webhookUrl
    val isArabic: Boolean get() = languageCode.value == "ar"

    private val _tab = MutableStateFlow(AppTab.HOME)
    val tab = _tab.asStateFlow()

    private val _room = MutableStateFlow(RoomId.ALL)
    val room = _room.asStateFlow()

    private val _selectedId = MutableStateFlow<String?>(null)
    val selectedDevice: StateFlow<SmartDevice?> = combine(devices, _selectedId) { list, id -> list.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val visibleDevices: StateFlow<List<SmartDevice>> = combine(smartDevices, _room) { list, r ->
        if (r == RoomId.ALL) list else list.filter { it.room == r }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, smartDevices.value)

    private val _pending = MutableStateFlow<Set<String>>(emptySet())
    val pendingDevices = _pending.asStateFlow()

    private val _mockBannerDismissed = MutableStateFlow(false)
    val mockBannerDismissed = _mockBannerDismissed.asStateFlow()

    private val _discovery = MutableStateFlow(DiscoveryState())
    val discovery = _discovery.asStateFlow()

    private val _palette = MutableStateFlow(CommandPaletteState())
    val palette = _palette.asStateFlow()

    private val _pingResult = MutableStateFlow<UiMessage?>(null)
    val pingResult = _pingResult.asStateFlow()

    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    private var versionTaps = 0
    private var scanJob: Job? = null

    init {
        viewModelScope.launch { c.notifications.collect { _messages.send(UiMessage("🔔 $it")) } }
        viewModelScope.launch {
            com.homecore.smarthome.integration.camera.pv.PvCameras.notices.collect { n ->
                com.homecore.smarthome.ui.camera.pvNoticeText(n, isArabic)?.let { (text, err) -> _messages.send(UiMessage("🔔 $text", err)) }
            }
        }
        viewModelScope.launch {
            DeepLinkRouter.intents.collect { intent ->
                DeepLinkRouter.consumed()
                handleAssistantIntent(intent)
            }
        }
        viewModelScope.launch {
            voiceInput.state.collect { s ->
                when (s) {
                    is VoiceInputState.Partial -> _palette.update { it.copy(text = s.text) }
                    is VoiceInputState.Result -> voiceTarget?.invoke(s.text) ?: run { _palette.update { it.copy(text = s.text) }; submitCommand(s.text) }
                    is VoiceInputState.Error -> _palette.update { it.copy(lastResult = UiMessage(s.message, true)) }
                    else -> Unit
                }
            }
        }
    }

    // ---- navigation / selection -----------------------------------------------------------
    /** Shows [text] in the app snackbar (e.g. a camera recording saved after its panel was closed). */
    fun notify(text: String, isError: Boolean = false) { _messages.trySend(UiMessage(text, isError)) }

    /** Switching tabs closes the inspector: a camera selected on the Cameras tab must not show up on Home. */
    fun selectTab(t: AppTab) { if (_tab.value != t) _selectedId.value = null; _tab.value = t }

    // ---- cameras tab ------------------------------------------------------------------------
    private val _cameraColumns = MutableStateFlow(
        com.homecore.smarthome.ui.cameras.normalizeGridColumns(c.preferences.readBlob(KEY_CAMERA_COLUMNS)?.trim()?.toIntOrNull()),
    )
    /** Cameras grid layout (1, 2 or 4 columns), persisted. */
    val cameraColumns = _cameraColumns.asStateFlow()
    fun setCameraColumns(n: Int) {
        val v = com.homecore.smarthome.ui.cameras.normalizeGridColumns(n)
        _cameraColumns.value = v
        c.preferences.writeBlob(KEY_CAMERA_COLUMNS, v.toString())
    }
    fun selectRoom(r: RoomId) { haptics.tick(); _room.value = r }
    fun selectDevice(id: String?) { _selectedId.value = id }
    fun dismissMockBanner() { _mockBannerDismissed.value = true }

    // ---- device control -------------------------------------------------------------------
    fun togglePower(d: SmartDevice) = send(DeviceCommand(d.id, isOn = !d.isOn))
    fun setBrightness(d: SmartDevice, v: Int) = send(DeviceCommand(d.id, isOn = v > 0, brightness = v))
    fun setColorTemp(d: SmartDevice, k: Int) = send(DeviceCommand(d.id, colorTempKelvin = k))
    fun setRgb(d: SmartDevice, hex: String) = send(DeviceCommand(d.id, rgbHex = hex))
    fun setTargetTemp(d: SmartDevice, t: Int) = send(DeviceCommand(d.id, targetTempC = t))
    fun setAcMode(d: SmartDevice, m: com.homecore.smarthome.model.AcMode) = send(DeviceCommand(d.id, isOn = true, acMode = m))

    fun send(cmd: DeviceCommand) {
        haptics.tick()
        _pending.update { it + cmd.deviceId }
        viewModelScope.launch {
            repo.sendCommand(cmd)
                .onFailure { haptics.error(); _messages.send(UiMessage(it.message ?: "Command failed", true)) }
            _pending.update { it - cmd.deviceId }
        }
    }

    fun runScene(id: String) = viewModelScope.launch {
        haptics.tick()
        val name = scenes.value.firstOrNull { it.id == id }?.displayName(isArabic) ?: id
        repo.runScene(id)
            .onSuccess { haptics.success(); _messages.send(UiMessage((if (isArabic) "تم تشغيل: " else "Scene activated: ") + name)) }
            .onFailure { haptics.error(); _messages.send(UiMessage(it.message ?: "Scene failed", true)) }
    }

    fun setAutomation(id: String, enabled: Boolean) = viewModelScope.launch {
        repo.setAutomationEnabled(id, enabled).onFailure { _messages.send(UiMessage(it.message ?: "Error", true)) }
    }

    fun saveAutomation(rule: com.homecore.smarthome.model.AutomationRule) = viewModelScope.launch {
        repo.saveAutomation(rule)
            .onSuccess { haptics.success(); _messages.send(UiMessage((if (isArabic) "تم الحفظ: " else "Saved: ") + rule.name)) }
            .onFailure { haptics.error(); _messages.send(UiMessage(it.message ?: "Save failed", true)) }
    }

    fun deleteAutomation(id: String) = viewModelScope.launch {
        repo.deleteAutomation(id).onFailure { _messages.send(UiMessage(it.message ?: "Delete failed", true)) }
    }

    fun triggerAutomation(id: String) = viewModelScope.launch {
        haptics.tick()
        repo.triggerAutomation(id).onFailure { _messages.send(UiMessage(it.message ?: "Run failed", true)) }
    }

    fun refresh() = viewModelScope.launch {
        repo.refresh().onFailure { _messages.send(UiMessage(it.message ?: "Refresh failed", true)) }
    }

    // ---- command palette / voice ----------------------------------------------------------
    /** While the Assist dialog listens, recognised speech goes to it instead of the command palette. */
    var voiceTarget: ((String) -> Unit)? = null

    /** Starts speech input for another consumer (Assist), in the app's language. */
    fun listenFor(target: (String) -> Unit) {
        if (!voiceInput.isSupported) return
        voiceTarget = target
        haptics.tick()
        voiceInput.start(if (isArabic) "ar-SA" else "en-US")
    }

    fun openPalette() { _palette.value = CommandPaletteState(open = true) }
    fun closePalette() { voiceInput.stop(); _palette.update { it.copy(open = false) } }
    fun updatePaletteText(t: String) = _palette.update { it.copy(text = t) }

    fun startListening() {
        if (!voiceInput.isSupported) return
        haptics.tick()
        voiceInput.start(if (isArabic) "ar-SA" else "en-US")
    }

    fun stopListening() = voiceInput.stop()

    fun submitCommand(text: String = _palette.value.text) {
        if (text.isBlank()) return
        _palette.update { it.copy(busy = true) }
        viewModelScope.launch {
            c.logger.log(LogChannel.VOICE, LogDirection.IN, "\"$text\"")
            val r = c.voiceCommandHandler.execute(text, repo, isArabic)
            c.logger.log(LogChannel.VOICE, if (r.success) LogDirection.INFO else LogDirection.ERROR, r.message)
            if (r.success) haptics.success() else haptics.error()
            _palette.update { it.copy(busy = false, lastResult = UiMessage(r.message, !r.success), text = if (r.success) "" else it.text) }
        }
    }

    private fun handleAssistantIntent(intent: AssistantIntent) {
        c.logger.log(LogChannel.SIRI, LogDirection.IN, "OS assistant intent: $intent")
        when (intent) {
            is AssistantIntent.RunScene -> runScene(intent.sceneId)
            is AssistantIntent.SetPower -> send(DeviceCommand(intent.deviceId, isOn = intent.on))
            is AssistantIntent.FreeText -> submitCommand(intent.text)
        }
    }

    // ---- discovery ------------------------------------------------------------------------
    fun startScan() {
        scanJob?.cancel()
        _discovery.update { it.copy(scanning = true, found = emptyList()) }
        scanJob = viewModelScope.launch {
            try {
                repo.discover().collect { d -> _discovery.update { s -> s.copy(found = s.found + d) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.send(UiMessage(e.message ?: "Scan failed", true))
            } finally {
                _discovery.update { it.copy(scanning = false) }
            }
        }
    }

    fun stopScan() { scanJob?.cancel() }

    fun pair(d: DiscoveredDevice, room: RoomId) = viewModelScope.launch {
        _discovery.update { it.copy(pairing = d.id) }
        repo.pair(d, room)
            .onSuccess { haptics.success(); _discovery.update { s -> s.copy(paired = s.paired + d.id) }; _messages.send(UiMessage("${d.name} ✓")) }
            .onFailure { haptics.error(); _messages.send(UiMessage(it.message ?: "Pairing failed", true)) }
        _discovery.update { it.copy(pairing = null) }
    }

    // ---- camera auto-discovery ------------------------------------------------------------
    val foundCameras = c.cameraScanner.found
    val cameraScanning = c.cameraScanner.scanning
    val cameraLastScan = c.cameraScanner.lastScan
    val cameraDiscovery = c.cameraDiscoveryStore.settings
    private val _addingCamera = MutableStateFlow<String?>(null)
    val addingCamera = _addingCamera.asStateFlow()

    fun scanCamerasNow() { viewModelScope.launch { c.cameraScanner.scanNow(force = true) } }
    fun setCameraAutoScan(on: Boolean) = c.cameraDiscoveryStore.setAutoScan(on)
    fun setCameraScanInterval(minutes: Int) = c.cameraDiscoveryStore.setIntervalMinutes(minutes)
    fun setCameraNotifications(on: Boolean) { c.cameraDiscoveryStore.setNotifications(on); if (on) c.systemNotifier.requestPermission() }
    fun dismissFoundCamera(id: String) = c.cameraDiscoveryStore.dismiss(id)
    fun resetDismissedCameras() = c.cameraDiscoveryStore.resetDismissed()

    /** Adds a discovered camera through the normal pairing path, then opens it on the Cameras tab. */
    fun addFoundCamera(cam: com.homecore.smarthome.discovery.FoundCamera) {
        if (_addingCamera.value != null) return
        _addingCamera.value = cam.id
        viewModelScope.launch {
            val device = DiscoveredDevice(
                id = cam.id, name = "${cam.kind.label} · ${cam.label}", type = com.homecore.smarthome.model.DeviceType.CAMERA,
                protocol = com.homecore.smarthome.model.Protocol.WIFI, address = cam.pairAddress, signalDbm = -50,
            )
            repo.pair(device, RoomId.ALL)
                .onSuccess { d -> haptics.success(); _tab.value = AppTab.CAMERAS; _selectedId.value = d.id; _messages.send(UiMessage("${cam.label} ✓")) }
                .onFailure { haptics.error(); _messages.send(UiMessage(it.message ?: "Pairing failed", true)) }
            _addingCamera.value = null
        }
    }

    // ---- Hue / Cast / Sonos auto-discovery -----------------------------------------------
    val foundNetworkDevices = c.networkDeviceScanner.found
    private val _addingNetworkDevice = MutableStateFlow<String?>(null)
    val addingNetworkDevice = _addingNetworkDevice.asStateFlow()
    fun dismissFoundNetworkDevice(id: String) = c.cameraDiscoveryStore.dismiss(id)
    fun scanNetworkDevicesNow() { viewModelScope.launch { c.networkDeviceScanner.scanNow(force = true) } }

    /** Adds a discovered Hue bridge (link-button pairing), Cast device or Sonos speaker through the normal pairing path. */
    fun addFoundNetworkDevice(d: com.homecore.smarthome.integration.discovery.FoundNetworkDevice) {
        if (_addingNetworkDevice.value != null) return
        _addingNetworkDevice.value = d.id
        viewModelScope.launch {
            val device = DiscoveredDevice(
                id = d.id, name = "${d.kind.label} · ${d.label}",
                type = if (d.kind == com.homecore.smarthome.model.IntegrationKind.HUE) com.homecore.smarthome.model.DeviceType.LIGHT else com.homecore.smarthome.model.DeviceType.SWITCH,
                protocol = com.homecore.smarthome.model.Protocol.WIFI,
                address = com.homecore.smarthome.integration.LanScanner.address(d.kind, if (d.port == d.kind.defaultPort) d.host else "${d.host}:${d.port}"), signalDbm = -45,
            )
            repo.pair(device, RoomId.ALL)
                .onSuccess { haptics.success(); _messages.send(UiMessage("${d.label} ✓")) }
                .onFailure { haptics.error(); _messages.send(UiMessage(it.message ?: "Pairing failed", true)) }
            _addingNetworkDevice.value = null
        }
    }

    /** Hue link-button pairing from the add-integration form: returns the app key and pinned fingerprint. */
    suspend fun pairHueBridge(host: String, port: Int): Result<com.homecore.smarthome.integration.hue.HuePairResult> =
        runCatching { c.localHubRepository.pairHue(host, port) }

    // ---- settings -------------------------------------------------------------------------
    // ---------------------------------------------------------------- Local Hub (standalone)
    val localIntegrations = c.localHubRepository.integrations
    val supportsEditing: StateFlow<Boolean> = c.repository.active
        .map { it.supportsEditing }.stateIn(viewModelScope, SharingStarted.Eagerly, c.repository.supportsEditing)

    fun addIntegration(cfg: com.homecore.smarthome.model.IntegrationConfig) = viewModelScope.launch {
        c.localHubRepository.addIntegration(cfg)
        haptics.success()
        _messages.send(UiMessage((if (isArabic) "تم الحفظ: " else "Saved: ") + cfg.name))
    }
    fun removeIntegration(id: String) = viewModelScope.launch { c.localHubRepository.removeIntegration(id) }
    fun setIntegrationEnabled(id: String, on: Boolean) = viewModelScope.launch { c.localHubRepository.setIntegrationEnabled(id, on) }

    /** One tap from the Mock banner: switch to the standalone Local Hub with real devices. */
    fun goLive() {
        haptics.success()
        if (hubConfig.value.backend != com.homecore.smarthome.model.BackendType.LOCAL_HUB && hubConfig.value.apiToken.isBlank())
            prefs.setHubConfig(hubConfig.value.copy(backend = com.homecore.smarthome.model.BackendType.LOCAL_HUB))
        prefs.setMockModeEnabled(false)
    }

    fun updateDevice(id: String, name: String?, room: RoomId?) = viewModelScope.launch {
        repo.updateDevice(id, name, room)
            .onSuccess { haptics.success() }
            .onFailure { _messages.send(UiMessage(it.message ?: "Error", true)) }
    }

    /** Captures the current state of the chosen devices as a reusable scene. */
    fun saveSceneFromDevices(name: String, icon: String, deviceIds: Set<String>, existingId: String? = null) = viewModelScope.launch {
        val cmds = devices.value.filter { it.id in deviceIds && it.isControllable }.map { d ->
            DeviceCommand(
                d.id, isOn = d.isOn,
                brightness = d.brightness?.takeIf { d.isOn }, colorTempKelvin = d.colorTempKelvin?.takeIf { d.isOn },
                targetTempC = d.targetTempC?.takeIf { d.isOn }, acMode = d.acMode?.takeIf { d.isOn },
            )
        }
        val scene = com.homecore.smarthome.model.SmartScene(existingId ?: "scene_${com.homecore.smarthome.platform.currentTimeMillis()}", name, name, icon, cmds)
        repo.saveScene(scene)
            .onSuccess { haptics.success(); _messages.send(UiMessage((if (isArabic) "تم حفظ المشهد: " else "Scene saved: ") + name)) }
            .onFailure { _messages.send(UiMessage(it.message ?: "Error", true)) }
    }

    fun deleteScene(id: String) = viewModelScope.launch {
        repo.deleteScene(id).onFailure { _messages.send(UiMessage(it.message ?: "Error", true)) }
    }

    fun setLanguage(code: String) = prefs.setLanguageCode(code)
    fun setDarkTheme(dark: Boolean) = prefs.setDarkTheme(dark)
    fun setHubConfig(cfg: HubConfig) = prefs.setHubConfig(cfg)

    // ---- HomeCore server (client mode) --------------------------------------------------
    private val _serverStatus = kotlinx.coroutines.flow.MutableStateFlow<UiMessage?>(null)
    /** Result of the last pairing / discovery action, shown under the HomeCore Server form. */
    val serverStatus: StateFlow<UiMessage?> = _serverStatus
    private val _servers = kotlinx.coroutines.flow.MutableStateFlow<List<com.homecore.smarthome.platform.DiscoveredServer>>(emptyList())
    val discoveredServers: StateFlow<List<com.homecore.smarthome.platform.DiscoveredServer>> = _servers
    private val _serverBusy = kotlinx.coroutines.flow.MutableStateFlow(false)
    val serverBusy: StateFlow<Boolean> = _serverBusy
    val supportsServerDiscovery: Boolean get() = c.platform.serverDiscovery !== com.homecore.smarthome.platform.NoServerDiscovery

    /** Browses the LAN for `_homecore._tcp` servers (desktop; other platforms enter the address). */
    fun discoverServers() = viewModelScope.launch {
        _serverBusy.value = true
        _serverStatus.value = UiMessage(if (isArabic) "جارٍ البحث عن خوادم HomeCore…" else "Looking for HomeCore servers…")
        val found = c.platform.serverDiscovery.discover(3_000)
        _servers.value = found
        _serverStatus.value = if (found.isEmpty()) UiMessage(if (isArabic) "لم يُعثر على خادم. أدخل العنوان يدوياً." else "No server found. Enter its address.", true) else null
        _serverBusy.value = false
    }

    /**
     * Pairs with a HomeCore server: [codeOrPayload] is the code shown by the server or the whole
     * `homecore://pair?…` QR payload (whose host/port then win). On success the token is saved and the
     * backend switches to the server.
     */
    fun pairWithServer(host: String, port: Int, useTls: Boolean, codeOrPayload: String) = viewModelScope.launch {
        val payload = com.homecore.smarthome.repository.HomeCoreServerProtocol.parsePairingPayload(codeOrPayload)
        val targetHost = payload?.host ?: host.trim()
        val targetPort = payload?.port ?: port
        val code = payload?.code ?: codeOrPayload.trim()
        if (targetHost.isBlank() || code.isBlank()) {
            _serverStatus.value = UiMessage(if (isArabic) "أدخل عنوان الخادم ورمز الإقران" else "Enter the server address and the pairing code", true)
            return@launch
        }
        _serverBusy.value = true
        // The LAN client never carries the current hub token to the new server.
        val result = com.homecore.smarthome.repository.ServerSmartHomeRepository.claimPairing(
            c.lanHttpClient, targetHost, targetPort, useTls, code, "HomeCore app (${c.platform.kind.name.lowercase()})",
        )
        _serverBusy.value = false
        result.fold(
            onSuccess = { pairing ->
                val token = pairing.token
                // The identity of this server (or none, for an older one): later address switching verifies against it.
                pairing.identity.let { found -> if (found != null) c.serverIdentityStore.save(found) else c.serverIdentityStore.clear() }
                prefs.setHubConfig(hubConfig.value.copy(
                    backend = com.homecore.smarthome.model.BackendType.HOMECORE_SERVER,
                    host = targetHost, httpPort = targetPort, useTls = useTls, apiToken = token,
                ))
                if (prefs.isMockModeEnabled.value) prefs.setMockModeEnabled(false)
                _serverStatus.value = UiMessage(if (isArabic) "تم الإقران مع $targetHost" else "Paired with $targetHost")
            },
            onFailure = { _serverStatus.value = UiMessage((if (isArabic) "فشل الإقران: " else "Pairing failed: ") + (it.message ?: ""), true) },
        )
    }
    fun setWebhookUrl(url: String) = prefs.setWebhookUrl(url)

    /** Returns remaining taps (0 when unlocked). */
    fun onVersionTapped(): Int {
        if (prefs.isDeveloperModeUnlocked.value) return 0
        versionTaps++
        haptics.tick()
        if (versionTaps >= 5) {
            prefs.setDeveloperModeUnlocked(true)
            haptics.success()
            viewModelScope.launch { _messages.send(UiMessage(if (isArabic) "تم تفعيل وضع المطور" else "Developer Mode unlocked")) }
            return 0
        }
        return 5 - versionTaps
    }

    fun lockDeveloperMode() { versionTaps = 0; prefs.setDeveloperModeUnlocked(false) }

    // ---- developer mode -------------------------------------------------------------------
    /** Settings sub-page to open next time the Settings tab shows (e.g. from the Home welcome card). */
    private val _settingsPage = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val settingsPage: StateFlow<String?> = _settingsPage
    fun openSettingsPage(page: String) { _settingsPage.value = page; selectTab(AppTab.SETTINGS) }
    fun consumeSettingsPage() { _settingsPage.value = null }

    fun setMockMode(enabled: Boolean) { haptics.tick(); _mockBannerDismissed.value = false; prefs.setMockModeEnabled(enabled) }
    fun setLatency(ms: Long) = prefs.setMockLatencyMs(ms)
    fun setSimulateErrors(enabled: Boolean) = prefs.setSimulateErrors(enabled)
    fun clearLogs() = c.logger.clear()

    fun testHubConnection() = viewModelScope.launch {
        _pingResult.value = UiMessage(if (isArabic) "جارٍ الاختبار…" else "Testing…")
        val target = if (isMockMode.value) "mock hub" else hubConfig.value.baseUrl
        c.logger.log(LogChannel.HTTP, LogDirection.OUT, "Ping $target")
        _pingResult.value = repo.ping().fold(
            { UiMessage("✓ $target reachable · ${it}ms") },
            { UiMessage("✗ $target: ${it.message}", true) },
        )
    }

    fun simulateDirective(kind: AssistantKind) = viewModelScope.launch {
        val list = devices.value
        val raw = when (kind) {
            AssistantKind.ALEXA -> {
                val ac = list.firstOrNull { it.type == com.homecore.smarthome.model.DeviceType.AC }
                val light = list.firstOrNull { it.type == com.homecore.smarthome.model.DeviceType.LIGHT }
                if (ac != null && (light == null || light.isOn)) c.voiceAssistantAdapter.sampleAlexaThermostatDirective(ac.id, 21)
                else c.voiceAssistantAdapter.sampleAlexaDirective(light?.id ?: list.first().id, true)
            }
            AssistantKind.GOOGLE -> {
                val light = list.firstOrNull { it.type == com.homecore.smarthome.model.DeviceType.LIGHT } ?: list.first()
                c.voiceAssistantAdapter.sampleGoogleExecute(light.id, (20..90).random())
            }
            AssistantKind.SIRI -> { DeepLinkRouter.handle("homecore://scene/${scenes.value.firstOrNull()?.id}"); return@launch }
            AssistantKind.WEBHOOK -> { c.assistantIntegrations.sync(AssistantKind.WEBHOOK); return@launch }
        }
        c.assistantIntegrations.simulateDirective(kind, raw)
            .onSuccess { _messages.send(UiMessage("${kind.title}: directive OK")) }
            .onFailure { _messages.send(UiMessage("${kind.title}: ${it.message}", true)) }
    }

    fun simulateRawDirective(kind: AssistantKind, raw: String) = viewModelScope.launch {
        c.assistantIntegrations.simulateDirective(kind, raw)
            .onFailure { _messages.send(UiMessage("${kind.title}: ${it.message}", true)) }
    }

    fun toggleAssistant(kind: AssistantKind) = c.assistantIntegrations.toggleLink(kind)
    fun syncAssistant(kind: AssistantKind) = c.assistantIntegrations.sync(kind)
}
