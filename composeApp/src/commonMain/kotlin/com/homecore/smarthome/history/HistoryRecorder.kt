package com.homecore.smarthome.history

import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.platform.currentTimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class LogbookEvent { TURNED_ON, TURNED_OFF, UNAVAILABLE, AVAILABLE, SETPOINT, MODE, BRIGHTNESS, ADDED }

/** One Home Assistant–style logbook line. */
data class LogbookEntry(val millis: Long, val deviceId: String, val name: String, val nameAr: String, val event: LogbookEvent, val detail: String? = null)

data class Sample(val millis: Long, val value: Float)

/**
 * Records state changes from whichever backend is active into:
 *  - a Logbook (who/what/when), like HA's Logbook panel
 *  - per-device History samples of the primary numeric value (temp / W / brightness)
 *  - an Energy estimate (kWh integrated from W over time) for the Energy dashboard
 * Kept in memory (bounded); a persistent store can replace it without touching the UI.
 */
class HistoryRecorder(
    scope: CoroutineScope,
    devices: StateFlow<List<SmartDevice>>,
    private val clock: () -> Long = ::currentTimeMillis,
) {
    private val _logbook = MutableStateFlow<List<LogbookEntry>>(emptyList())
    val logbook: StateFlow<List<LogbookEntry>> = _logbook.asStateFlow()

    private val _history = MutableStateFlow<Map<String, List<Sample>>>(emptyMap())
    val history: StateFlow<Map<String, List<Sample>>> = _history.asStateFlow()

    private val _energyKwh = MutableStateFlow<Map<String, Double>>(emptyMap())
    val energyKwh: StateFlow<Map<String, Double>> = _energyKwh.asStateFlow()

    val startedAt: Long = clock()

    private var previous: Map<String, SmartDevice> = emptyMap()
    private var lastTick: Long = clock()

    init {
        scope.launch { devices.collect { record(it) } }
    }

    fun record(list: List<SmartDevice>) {
        val now = clock()
        val dtHours = (now - lastTick).coerceAtLeast(0) / 3_600_000.0
        lastTick = now

        // Energy: integrate the previous snapshot's power over the elapsed interval.
        if (dtHours > 0 && previous.isNotEmpty()) {
            val energy = _energyKwh.value.toMutableMap()
            previous.values.forEach { d -> estimatedWatts(d).takeIf { it > 0 }?.let { w -> energy[d.id] = (energy[d.id] ?: 0.0) + w * dtHours / 1000.0 } }
            _energyKwh.value = energy
        }

        val newEntries = mutableListOf<LogbookEntry>()
        val history = _history.value.toMutableMap()
        for (d in list) {
            val p = previous[d.id]
            fun log(e: LogbookEvent, detail: String? = null) { newEntries += LogbookEntry(now, d.id, d.name, d.nameAr, e, detail) }
            when {
                p == null && previous.isNotEmpty() -> log(LogbookEvent.ADDED)
                p == null -> Unit
                else -> {
                    if (p.isOnline != d.isOnline) log(if (d.isOnline) LogbookEvent.AVAILABLE else LogbookEvent.UNAVAILABLE)
                    if (d.isControllable && p.isOn != d.isOn) log(if (d.isOn) LogbookEvent.TURNED_ON else LogbookEvent.TURNED_OFF)
                    if (d.type == DeviceType.AC && p.targetTempC != d.targetTempC) log(LogbookEvent.SETPOINT, "${d.targetTempC}°")
                    if (d.type == DeviceType.AC && p.acMode != d.acMode) log(LogbookEvent.MODE, d.acMode?.name?.lowercase())
                    if (d.type == DeviceType.LIGHT && d.isOn && p.isOn && p.brightness != d.brightness) log(LogbookEvent.BRIGHTNESS, "${d.brightness}%")
                }
            }
            primaryValue(d)?.let { v ->
                val series = history[d.id].orEmpty()
                if (series.lastOrNull()?.value != v || series.size < 2) history[d.id] = (series + Sample(now, v)).takeLast(MAX_SAMPLES)
            }
        }
        _history.value = history
        if (newEntries.isNotEmpty()) _logbook.value = (_logbook.value + newEntries).takeLast(MAX_LOG)
        previous = list.associateBy { it.id }
    }

    companion object {
        const val MAX_SAMPLES = 240
        const val MAX_LOG = 500

        fun primaryValue(d: SmartDevice): Float? = when (d.type) {
            DeviceType.SENSOR -> d.temperatureC?.toFloat()
            DeviceType.AC -> d.ambientTempC?.toFloat()
            DeviceType.SWITCH -> d.powerWatts?.toFloat()
            DeviceType.LIGHT -> (if (d.isOn) d.brightness ?: 0 else 0).toFloat()
            DeviceType.CAMERA -> null
        }

        /** Real reading for plugs; nominal estimates for lights / AC when the backend has no meter. */
        fun estimatedWatts(d: SmartDevice): Double = when {
            !d.isOn || !d.isOnline -> 0.0
            d.type == DeviceType.SWITCH -> d.powerWatts ?: 0.0
            d.type == DeviceType.LIGHT -> 9.0 * (d.brightness ?: 100) / 100.0
            d.type == DeviceType.AC -> when (d.acMode) { AcMode.FAN -> 60.0; AcMode.HEAT -> 1500.0; else -> 1200.0 }
            else -> 0.0
        }
    }
}
