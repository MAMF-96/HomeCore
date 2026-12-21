package com.homecore.smarthome.energy

import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A price window of a time-of-use tariff: [startHour] (inclusive) to [endHour] (exclusive; may be smaller than start to wrap midnight). */
@Serializable
data class TariffBand(
    @SerialName("start_hour") val startHour: Int,
    @SerialName("end_hour") val endHour: Int,
    val price: Double,
    /** ISO weekdays 1 (Monday) to 7; empty = every day. */
    val weekdays: List<Int> = emptyList(),
) {
    fun covers(hour: Int, weekday: Int): Boolean {
        if (weekdays.isNotEmpty() && weekday !in weekdays) return false
        return if (startHour <= endHour) hour in startHour until endHour else hour >= startHour || hour < endHour
    }
}

/** Price per kWh: a [flat] price, overridden by the first matching time-of-use [bands]. */
@Serializable
data class Tariff(val flat: Double = 0.0, val bands: List<TariffBand> = emptyList()) {
    fun priceAt(at: Instant, zone: TimeZone): Double {
        if (bands.isEmpty()) return flat
        val local = at.toLocalDateTime(zone)
        val weekday = local.dayOfWeek.isoDayNumber()
        return bands.firstOrNull { it.covers(local.hour, weekday) }?.price ?: flat
    }

    private fun DayOfWeek.isoDayNumber(): Int = ordinal + 1
}

@Serializable
data class GridSource(
    @SerialName("import_stat") val importStat: String,
    @SerialName("export_stat") val exportStat: String? = null,
    @SerialName("import_tariff") val importTariff: Tariff = Tariff(),
    /** What the utility pays per exported kWh. */
    @SerialName("export_tariff") val exportTariff: Tariff = Tariff(),
)

@Serializable
data class BatterySource(@SerialName("energy_in") val energyIn: String, @SerialName("energy_out") val energyOut: String)

@Serializable
data class DeviceConsumption(val stat: String, val name: String? = null)

/** The Energy dashboard's configuration: where the energy comes from and goes. Statistic ids are `sensor.*` entity ids. */
@Serializable
data class EnergyPrefs(
    val grid: List<GridSource> = emptyList(),
    val solar: List<String> = emptyList(),
    val batteries: List<BatterySource> = emptyList(),
    val devices: List<DeviceConsumption> = emptyList(),
    val currency: String = "EUR",
) {
    /** Every statistic the screen needs. */
    fun statisticIds(): List<String> =
        (grid.flatMap { listOfNotNull(it.importStat, it.exportStat) } + solar + batteries.flatMap { listOf(it.energyIn, it.energyOut) } + devices.map { it.stat }).distinct()

    fun validate(): String? {
        val ids = statisticIds()
        if (ids.size > 100) return "At most 100 statistics"
        if (ids.any { !Regex("[a-z0-9_]+\\.[a-z0-9_]+").matches(it) }) return "Invalid statistic id"
        if (currency.length !in 1..8) return "Invalid currency"
        val prices = grid.flatMap { listOf(it.importTariff, it.exportTariff) }
        if (prices.any { t -> t.flat < 0 || t.flat > 1000 || t.bands.size > 24 || t.bands.any { b -> b.price < 0 || b.price > 1000 || b.startHour !in 0..24 || b.endHour !in 0..24 || b.weekdays.any { d -> d !in 1..7 } } }) return "Invalid tariff"
        return null
    }
}

/** Energy used in one hour (or other bucket) starting at [startMs], in kWh. */
data class EnergyBucket(val startMs: Long, val kwh: Double)

@Serializable
data class DeviceTotal(val stat: String, val name: String?, val kwh: Double, val share: Double)

@Serializable
data class EnergySeriesPoint(
    @SerialName("start") val startMs: Long,
    @SerialName("grid_import") val gridImport: Double,
    @SerialName("grid_export") val gridExport: Double,
    val solar: Double,
    val consumption: Double,
)

@Serializable
data class EnergySummary(
    @SerialName("grid_import") val gridImport: Double,
    @SerialName("grid_export") val gridExport: Double,
    val solar: Double,
    @SerialName("battery_in") val batteryIn: Double,
    @SerialName("battery_out") val batteryOut: Double,
    /** Everything the home used: import + solar + battery out - export - battery in. */
    val consumption: Double,
    /** Solar that was used in the home rather than exported. */
    @SerialName("solar_self_consumed") val solarSelfConsumed: Double,
    /** Share of the consumption not covered by the grid (0..1). */
    @SerialName("self_sufficiency") val selfSufficiency: Double,
    val cost: Double,
    val compensation: Double,
    @SerialName("net_cost") val netCost: Double,
    val currency: String,
    val devices: List<DeviceTotal>,
    /** Consumption not explained by the tracked devices. */
    val untracked: Double,
    val series: List<EnergySeriesPoint>,
)

/** Energy dashboard maths: turns hourly changes of the configured statistics into totals, costs and a series. */
object EnergyCalc {
    /**
     * [changes] maps a statistic id to its per-bucket consumption (kWh, buckets aligned on the same start times; usually hours).
     * Costs use each bucket's own tariff price. Negative buckets (a sum that went down) count as zero.
     */
    fun compute(prefs: EnergyPrefs, changes: Map<String, List<EnergyBucket>>, zone: TimeZone = TimeZone.UTC): EnergySummary {
        fun series(id: String?): Map<Long, Double> = id?.let { changes[it] }.orEmpty().associate { it.startMs to it.kwh.coerceAtLeast(0.0) }
        fun sum(ids: List<String>): Map<Long, Double> {
            val out = HashMap<Long, Double>()
            ids.forEach { id -> series(id).forEach { (t, v) -> out[t] = (out[t] ?: 0.0) + v } }
            return out
        }
        val imports = sum(prefs.grid.map { it.importStat })
        val exports = sum(prefs.grid.mapNotNull { it.exportStat })
        val solar = sum(prefs.solar)
        val batIn = sum(prefs.batteries.map { it.energyIn })
        val batOut = sum(prefs.batteries.map { it.energyOut })
        val times = (imports.keys + exports.keys + solar.keys + batIn.keys + batOut.keys).sorted()

        var cost = 0.0
        var compensation = 0.0
        for (g in prefs.grid) {
            for ((t, kwh) in series(g.importStat)) cost += kwh * g.importTariff.priceAt(Instant.fromEpochMilliseconds(t), zone)
            for ((t, kwh) in series(g.exportStat)) compensation += kwh * g.exportTariff.priceAt(Instant.fromEpochMilliseconds(t), zone)
        }
        val points = times.map { t ->
            val consumption = (imports[t] ?: 0.0) + (solar[t] ?: 0.0) + (batOut[t] ?: 0.0) - (exports[t] ?: 0.0) - (batIn[t] ?: 0.0)
            EnergySeriesPoint(t, imports[t] ?: 0.0, exports[t] ?: 0.0, solar[t] ?: 0.0, consumption.coerceAtLeast(0.0))
        }
        val gi = imports.values.sum()
        val ge = exports.values.sum()
        val so = solar.values.sum()
        val bi = batIn.values.sum()
        val bo = batOut.values.sum()
        val consumption = points.sumOf { it.consumption }
        val devices = prefs.devices.map { d -> series(d.stat).values.sum().let { DeviceTotal(d.stat, d.name, it, if (consumption > 0) it / consumption else 0.0) } }
        return EnergySummary(
            gridImport = gi, gridExport = ge, solar = so, batteryIn = bi, batteryOut = bo,
            consumption = consumption,
            solarSelfConsumed = (so - ge).coerceAtLeast(0.0),
            selfSufficiency = if (consumption > 0) (1.0 - gi / consumption).coerceIn(0.0, 1.0) else 0.0,
            cost = cost, compensation = compensation, netCost = cost - compensation, currency = prefs.currency,
            devices = devices,
            untracked = (consumption - devices.sumOf { it.kwh }).coerceAtLeast(0.0),
            series = points,
        )
    }
}
