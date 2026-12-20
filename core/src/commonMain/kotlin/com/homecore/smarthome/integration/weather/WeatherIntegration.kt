package com.homecore.smarthome.integration.weather

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.EntityServiceHandler
import com.homecore.smarthome.entity.LegacyKeys
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.integration.entity.DeviceSpec
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.entity.EntitySpec
import com.homecore.smarthome.integration.net.NetHttp
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/**
 * Open-Meteo weather (no API key): `weather.<name>` plus sensors, and `weather.get_forecasts` (daily / hourly).
 * Coordinates come from `options["latitude"]` / `["longitude"]`, else from the home location ([homeLocation]).
 * Refreshes every `options["interval_min"]` minutes (default 15, at least 5). The host may be changed (`config.host`,
 * `options["scheme"]`) to point at a self-hosted Open-Meteo or the simulator.
 */
class WeatherIntegration(
    config: IntegrationConfig,
    logger: DebugLogger,
    private val http: NetHttp,
    private val homeLocation: () -> Pair<Double, Double>? = { null },
) : EntityIntegration(config, logger) {

    private val units = OpenMeteo.Units.of(config.options["units"])
    private var last: OpenMeteo.Weather? = null
    private val refreshNow = MutableStateFlow(0)
    private val intervalMs = ((config.options["interval_min"]?.toLongOrNull() ?: 15).coerceAtLeast(5)) * 60_000L

    override fun registerServices() {
        publisher.service("weather", "get_forecasts", EntityServiceHandler { call ->
            val type = (call.data["type"] as? JsonPrimitive)?.content ?: throw IllegalArgumentException("type is required (daily or hourly)")
            val w = last ?: throw IllegalStateException("No weather data yet")
            val points = when (type) {
                "daily" -> w.daily
                "hourly" -> w.hourly
                else -> throw IllegalArgumentException("This weather service supports daily and hourly forecasts, not '$type'")
            }
            val out = JsonObject(mapOf("forecast" to JsonArray(points.map { forecastJson(it, type) })))
            call.entityIds.associateWith { out as JsonElement }
        })
    }

    private fun location(): Pair<Double, Double> {
        val lat = config.options["latitude"]?.toDoubleOrNull()
        val lon = config.options["longitude"]?.toDoubleOrNull()
        if (lat != null && lon != null) return lat to lon
        return homeLocation() ?: throw IllegalStateException("Set a latitude and longitude for the weather (or the home location)")
    }

    private val base: String get() {
        val scheme = config.options["scheme"]?.takeIf { it == "http" || it == "https" } ?: "https"
        val host = config.host.ifBlank { OpenMeteo.DEFAULT_HOST }
        val port = if ((scheme == "https" && config.port == 443) || (scheme == "http" && config.port == 80)) "" else ":${config.port}"
        return "$scheme://$host$port"
    }

    override suspend fun CoroutineScope.run() {
        var failures = 0
        while (isActive) {
            try {
                val (lat, lon) = location()
                val r = http.request("GET", base + OpenMeteo.requestPath(lat, lon, units), mapOf("Accept" to "application/json"), timeoutMs = 15_000, maxBytes = 2_000_000)
                if (!r.ok) throw WeatherException("Open-Meteo answered HTTP ${r.status}")
                val w = OpenMeteo.parse(r.body, units)
                last = w
                publish(w)
                _health.value = IntegrationHealth.Online
                failures = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failures++
                _health.value = IntegrationHealth.Failed(safeMessage(e))
                if (failures >= 3) publisher.markUnavailable()
            }
            val wait = if (failures == 0) intervalMs else (60_000L shl failures.coerceAtMost(4)).coerceAtMost(intervalMs)
            val seen = refreshNow.value
            var waited = 0L
            while (waited < wait && refreshNow.value == seen) { delay(500); waited += 500 }
        }
    }

    private fun forecastJson(p: OpenMeteo.Point, type: String): JsonObject = buildJsonObject {
        put("datetime", p.datetime)
        p.condition?.let { put("condition", it) }
        p.temperature?.let { put("temperature", round1(it)) }
        p.templow?.let { put("templow", round1(it)) }
        p.apparent?.let { put("apparent_temperature", round1(it)) }
        p.precipitation?.let { put("precipitation", round1(it)) }
        p.precipitationProbability?.let { put("precipitation_probability", it.roundToInt()) }
        p.windSpeed?.let { put("wind_speed", round1(it)) }
        p.windGust?.let { put("wind_gust_speed", round1(it)) }
        p.windBearing?.let { put("wind_bearing", it.roundToInt()) }
        p.cloud?.let { put("cloud_coverage", it.roundToInt()) }
        p.humidity?.let { put("humidity", it.roundToInt()) }
        p.pressure?.let { put("pressure", round1(it)) }
        p.uv?.let { put("uv_index", round1(it)) }
        p.isDay?.let { if (type == "hourly") put("is_daytime", it) }
    }

    private fun round1(v: Double) = (v * 10).roundToInt() / 10.0

    private fun publish(w: OpenMeteo.Weather) {
        val c = w.current
        val cond = c.condition ?: States.UNKNOWN
        val attrs = buildJsonObject {
            c.temperature?.let { put("temperature", it) }
            c.apparent?.let { put("apparent_temperature", it) }
            c.humidity?.let { put("humidity", it.roundToInt()) }
            c.pressure?.let { put("pressure", it) }
            c.windSpeed?.let { put("wind_speed", it) }
            c.windGust?.let { put("wind_gust_speed", it) }
            c.windBearing?.let { put("wind_bearing", it.roundToInt()) }
            c.cloud?.let { put("cloud_coverage", it.roundToInt()) }
            put("temperature_unit", w.units.temperature); put("pressure_unit", "hPa"); put("wind_speed_unit", w.units.wind)
            put("precipitation_unit", w.units.precipitation); put("visibility_unit", "km")
            put("attribution", "Weather data by Open-Meteo.com")
            put("supported_features", 3)
            put("latitude", w.latitude); put("longitude", w.longitude)
        }
        fun sensor(key: String, suffix: String, v: Double?, unit: String?, deviceClass: String?, digits: Int = 1) = EntitySpec(
            key, "sensor", v?.let { fmt(it, digits) } ?: States.UNKNOWN,
            buildJsonObject { deviceClass?.let { put("device_class", it) }; unit?.let { put("unit_of_measurement", it) }; put("state_class", "measurement") },
            nameSuffix = suffix, deviceClass = deviceClass, unit = unit,
        )
        val entities = listOf(
            EntitySpec("weather", "weather", cond, attrs),
            sensor(LegacyKeys.TEMPERATURE, "Temperature", c.temperature, w.units.temperature, "temperature"),
            sensor("apparent_temperature", "Apparent temperature", c.apparent, w.units.temperature, "temperature"),
            sensor(LegacyKeys.HUMIDITY, "Humidity", c.humidity, "%", "humidity", 0),
            sensor("pressure", "Pressure", c.pressure, "hPa", "pressure"),
            sensor("wind_speed", "Wind speed", c.windSpeed, w.units.wind, "wind_speed"),
            sensor("wind_gust", "Wind gust", c.windGust, w.units.wind, "wind_speed"),
            sensor("wind_bearing", "Wind bearing", c.windBearing, "°", null, 0),
            sensor("cloud_coverage", "Cloud coverage", c.cloud, "%", null, 0),
            sensor("precipitation", "Precipitation", c.precipitation, w.units.precipitation, "precipitation"),
            sensor("uv_index", "UV index", w.daily.firstOrNull()?.uv, "UV index", null),
        )
        publisher.sync(listOf(DeviceSpec("weather", config.name, entities, manufacturer = "Open-Meteo", model = "Forecast", legacyType = "SENSOR")))
    }

    private fun fmt(v: Double, digits: Int): String =
        if (digits == 0) v.roundToInt().toString() else { val f = 10.0.pow(digits); val r = (v * f).roundToInt() / f; if (r == r.toLong().toDouble()) r.toLong().toString() else r.toString() }

    private fun Double.pow(n: Int): Double { var r = 1.0; repeat(n) { r *= this }; return r }
}
