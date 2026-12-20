package com.homecore.smarthome.integration

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.SmartDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * One device ecosystem spoken to directly by the Local Hub.
 * Device ids it publishes are prefixed with `"<config.id>:"` so the hub can route commands back.
 */
interface Integration {
    val config: IntegrationConfig
    val devices: StateFlow<List<SmartDevice>>
    val health: StateFlow<IntegrationHealth>
    fun start(scope: CoroutineScope)
    suspend fun stop()
    suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit>
    suspend fun ping(): Result<Long>
}

fun IntegrationConfig.deviceId(local: String) = "$id:$local"

/** Shared loop for HTTP devices that are polled (Shelly, Tasmota): backoff, health, quick re-poll after a command. */
abstract class PollingIntegration(
    final override val config: IntegrationConfig,
    protected val logger: DebugLogger,
    private val intervalMs: Long = 5_000,
) : Integration {
    protected val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()
    protected val _health = MutableStateFlow<IntegrationHealth>(IntegrationHealth.Stopped)
    override val health: StateFlow<IntegrationHealth> = _health.asStateFlow()
    private var job: Job? = null
    private val wake = MutableStateFlow(0)

    protected abstract suspend fun poll(): List<SmartDevice>

    override fun start(scope: CoroutineScope) {
        job?.cancel()
        _health.value = IntegrationHealth.Connecting
        job = scope.launch {
            var failures = 0
            while (isActive) {
                runCatching { poll() }
                    .onSuccess { list ->
                        if (_health.value !is IntegrationHealth.Online) log("${config.name} online · ${list.size} entities")
                        failures = 0; _devices.value = list; _health.value = IntegrationHealth.Online
                    }
                    .onFailure { e ->
                        failures++
                        _health.value = IntegrationHealth.Failed(e.message ?: e::class.simpleName ?: "error")
                        _devices.value = _devices.value.map { it.copy(isOnline = false) }
                    }
                val wait = if (failures == 0) intervalMs else (intervalMs * (1 shl failures.coerceAtMost(4))).coerceAtMost(60_000)
                val seen = wake.value
                var waited = 0L
                while (waited < wait && wake.value == seen) { delay(100); waited += 100 }
            }
        }
    }

    /** Re-poll right away (after a command) instead of waiting for the next tick. */
    protected fun pollSoon() { wake.value++ }

    override suspend fun stop() { job?.cancel(); job = null; _health.value = IntegrationHealth.Stopped }

    protected fun log(msg: String, payload: String? = null) =
        logger.log(LogChannel.HTTP, LogDirection.INFO, msg, payload, RepositorySource.LIVE)
}

// ---- tiny JSON navigation helpers shared by the parsers ----

fun JsonElement?.obj(key: String): JsonObject? = (this as? JsonObject)?.get(key) as? JsonObject
fun JsonElement?.arr(key: String): JsonArray? = (this as? JsonObject)?.get(key) as? JsonArray
fun JsonElement?.prim(key: String): JsonPrimitive? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }
fun JsonElement?.str(key: String): String? = prim(key)?.content
fun JsonElement?.num(key: String): Double? = prim(key)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() }
fun JsonElement?.int(key: String): Int? = prim(key)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
fun JsonElement?.bool(key: String): Boolean? = prim(key)?.let { p ->
    p.booleanOrNull ?: when (p.content.uppercase()) { "ON", "TRUE", "1", "OPEN" -> true; "OFF", "FALSE", "0", "CLOSED" -> false; else -> null }
}

fun miredsToKelvin(m: Int?): Int? = m?.takeIf { it > 0 }?.let { 1_000_000 / it }
fun kelvinToMireds(k: Int): Int = 1_000_000 / k.coerceAtLeast(1000)

/** Turns `kitchen_ceiling-light` into `Kitchen Ceiling Light`. */
fun prettify(raw: String): String =
    raw.replace('_', ' ').replace('-', ' ').split(' ').filter { it.isNotBlank() }
        .joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }

fun hexRgb(hex: String): Triple<Int, Int, Int> {
    val h = hex.removePrefix("#").padEnd(6, 'F').take(6)
    val v = h.toIntOrNull(16) ?: 0xFFFFFF
    return Triple((v shr 16) and 0xFF, (v shr 8) and 0xFF, v and 0xFF)
}
