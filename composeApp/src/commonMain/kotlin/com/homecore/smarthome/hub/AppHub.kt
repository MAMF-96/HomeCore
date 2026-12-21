package com.homecore.smarthome.hub

import com.homecore.smarthome.automation.AutomationSystem
import com.homecore.smarthome.dashboard.DashboardStore
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.LegacyIntegrationBridge
import com.homecore.smarthome.integration.Integration
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Keys of [inner] under [prefix], so the workspace never collides with the hub state saved in the same preferences. */
class PrefixedKeyValueStore(private val inner: KeyValueStore, private val prefix: String) : KeyValueStore {
    override fun read(key: String): String? = inner.read(prefix + key)
    override fun write(key: String, value: String) = inner.write(prefix + key, value)
}

/**
 * The app's own entity layer for backends that have none (mock, HomeCore hub, Home Assistant REST, or a Local Hub
 * without the entity layer): the current backend's devices are mirrored as entities (through [LegacyIntegrationBridge]),
 * and dashboards, HA-style automations, scripts, scenes and helpers run in-process against them. Device commands go
 * back through [send], i.e. through the active repository. Nothing starts until [start].
 */
class AppWorkspace(
    private val scope: CoroutineScope,
    store: KeyValueStore,
    devices: StateFlow<List<SmartDevice>>,
    send: suspend (DeviceCommand) -> Result<*>,
    onWarning: (String) -> Unit = {},
    notify: (String) -> Unit = {},
) {
    private val kv = PrefixedKeyValueStore(store, "workspace.")
    val runtime = EntityRuntime(kv, onWarning = onWarning)
    private val appIntegration = object : Integration {
        override val config = IntegrationConfig(id = "app", kind = IntegrationKind.MQTT, name = "App devices", host = "")
        override val devices: StateFlow<List<SmartDevice>> = devices
        override val health: StateFlow<IntegrationHealth> = MutableStateFlow<IntegrationHealth>(IntegrationHealth.Online).asStateFlow()
        override fun start(scope: CoroutineScope) {}
        override suspend fun stop() {}
        override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = send(command).map { }
        override suspend fun ping(): Result<Long> = Result.success(0)
    }
    private val bridge = LegacyIntegrationBridge(scope, MutableStateFlow(mapOf("app" to appIntegration)), runtime.states, runtime.registries, runtime.services)
    val automation = AutomationSystem(
        runtime = runtime, store = kv,
        log = { if (it.level != com.homecore.smarthome.automation.AutomationLog.Level.INFO) onWarning(it.message) },
        notify = { title, msg -> notify(listOfNotNull(title, msg).joinToString(": ")) },
    )
    val dashboards = DashboardStore(kv, onWarning)
    val api = LocalHubApi(runtime, automation, dashboards)

    /** The running workspace's own child scope; null while stopped. Cancelling it stops the mirroring and automations. */
    private var runScope: CoroutineScope? = null

    /**
     * Last start/stop operation. Start and stop are chained on it, so the automation engine can never start after a
     * stop that was requested later, and a restart waits for the previous stop to finish.
     */
    private var lifecycle: Job? = null

    /** Starts mirroring and the automation engine in a fresh child scope (idempotent while running). */
    fun start() {
        if (runScope != null) return
        val child = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
        runScope = child
        val previous = lifecycle
        lifecycle = scope.launch {
            previous?.join()
            bridge.start(child)
            automation.start(child)
        }
    }

    /** Stops the automation engine and the mirroring, then cancels the child scope. No-op when not running. */
    fun stop() {
        val child = runScope ?: return
        runScope = null
        val previous = lifecycle
        lifecycle = scope.launch {
            previous?.join()
            automation.stop()
            bridge.stop()
            child.cancel()
        }
    }

    val isRunning: Boolean get() = runScope != null
}
