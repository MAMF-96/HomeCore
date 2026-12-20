package com.homecore.smarthome.integration.weather

import com.homecore.smarthome.integration.arr
import com.homecore.smarthome.integration.num
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

class WeatherException(message: String) : Exception(message)

/** Open-Meteo `v1/forecast`: request URL and parsing into the HA weather model (no API key). */
object OpenMeteo {
    const val DEFAULT_HOST = "api.open-meteo.com"
    private val json = Json { ignoreUnknownKeys = true }
    private const val CURRENT = "temperature_2m,relative_humidity_2m,apparent_temperature,is_day,precipitation,weather_code,cloud_cover,pressure_msl,wind_speed_10m,wind_direction_10m,wind_gusts_10m"
    private const val HOURLY = "temperature_2m,apparent_temperature,precipitation_probability,precipitation,weather_code,wind_speed_10m,wind_direction_10m,wind_gusts_10m,cloud_cover,pressure_msl,relative_humidity_2m,is_day"
    private const val DAILY = "weather_code,temperature_2m_max,temperature_2m_min,precipitation_sum,precipitation_probability_max,wind_speed_10m_max,wind_gusts_10m_max,wind_direction_10m_dominant,uv_index_max,sunrise,sunset"

    class Units(val temperature: String, val wind: String, val precipitation: String) {
        companion object {
            val METRIC = Units("°C", "km/h", "mm")
            val IMPERIAL = Units("°F", "mph", "in")
            fun of(name: String?) = if (name.equals("imperial", true)) IMPERIAL else METRIC
        }
    }

    fun requestPath(lat: Double, lon: Double, units: Units, forecastDays: Int = 7): String {
        require(lat in -90.0..90.0 && lon in -180.0..180.0) { "Latitude / longitude out of range" }
        val unitParams = if (units === Units.IMPERIAL) "&temperature_unit=fahrenheit&wind_speed_unit=mph&precipitation_unit=inch" else "&wind_speed_unit=kmh"
        return "/v1/forecast?latitude=${coord(lat)}&longitude=${coord(lon)}&current=$CURRENT&hourly=$HOURLY&daily=$DAILY" +
            "&timezone=auto&forecast_days=${forecastDays.coerceIn(1, 16)}&forecast_hours=48$unitParams"
    }

    private fun coord(v: Double): String { val r = kotlin.math.round(v * 10000) / 10000.0; return r.toString() }

    class Point(
        val datetime: String, val condition: String?, val temperature: Double?, val templow: Double?, val apparent: Double?,
        val humidity: Double?, val pressure: Double?, val precipitation: Double?, val precipitationProbability: Double?,
        val windSpeed: Double?, val windGust: Double?, val windBearing: Double?, val cloud: Double?, val uv: Double?, val isDay: Boolean? = null,
    )

    class Weather(
        val latitude: Double, val longitude: Double, val timezone: String?, val units: Units,
        val current: Point, val hourly: List<Point>, val daily: List<Point>,
        val sunrise: String?, val sunset: String?,
    )

    fun parse(body: String, units: Units): Weather {
        val root = try { json.parseToJsonElement(body) as? JsonObject } catch (e: Exception) { null } ?: throw WeatherException("Open-Meteo did not answer with JSON")
        if ((root["error"] as? JsonPrimitive)?.content == "true") throw WeatherException(root.str("reason") ?: "Open-Meteo refused the request")
        val offset = root.num("utc_offset_seconds")?.toInt() ?: 0
        val cur = root.obj("current") ?: throw WeatherException("Open-Meteo sent no current weather")
        val isDay = cur.num("is_day")?.let { it > 0.5 }
        val current = Point(
            datetime = iso(cur.str("time"), offset) ?: "", condition = condition(cur.num("weather_code")?.toInt(), isDay ?: true),
            temperature = cur.num("temperature_2m"), templow = null, apparent = cur.num("apparent_temperature"), humidity = cur.num("relative_humidity_2m"),
            pressure = cur.num("pressure_msl"), precipitation = cur.num("precipitation"), precipitationProbability = null,
            windSpeed = cur.num("wind_speed_10m"), windGust = cur.num("wind_gusts_10m"), windBearing = cur.num("wind_direction_10m"), cloud = cur.num("cloud_cover"),
            uv = null, isDay = isDay,
        )
        val h = root.obj("hourly")
        val hourly = columns(h, "time").mapIndexed { i, t ->
            val day = col(h, "is_day", i)?.let { it > 0.5 } ?: true
            Point(
                iso(t, offset) ?: t, condition(col(h, "weather_code", i)?.toInt(), day), col(h, "temperature_2m", i), null, col(h, "apparent_temperature", i),
                col(h, "relative_humidity_2m", i), col(h, "pressure_msl", i), col(h, "precipitation", i), col(h, "precipitation_probability", i),
                col(h, "wind_speed_10m", i), col(h, "wind_gusts_10m", i), col(h, "wind_direction_10m", i), col(h, "cloud_cover", i), null, day,
            )
        }
        val d = root.obj("daily")
        val sunrises = strings(d, "sunrise")
        val sunsets = strings(d, "sunset")
        val daily = columns(d, "time").mapIndexed { i, t ->
            Point(
                iso("${t}T00:00", offset) ?: t, condition(col(d, "weather_code", i)?.toInt(), true), col(d, "temperature_2m_max", i), col(d, "temperature_2m_min", i), null,
                null, null, col(d, "precipitation_sum", i), col(d, "precipitation_probability_max", i),
                col(d, "wind_speed_10m_max", i), col(d, "wind_gusts_10m_max", i), col(d, "wind_direction_10m_dominant", i), null, col(d, "uv_index_max", i),
            )
        }
        return Weather(
            root.num("latitude") ?: 0.0, root.num("longitude") ?: 0.0, root.str("timezone"), units, current, hourly, daily,
            sunrise = iso(sunrises.firstOrNull(), offset), sunset = iso(sunsets.firstOrNull(), offset),
        )
    }

    private fun columns(o: JsonObject?, key: String): List<String> = strings(o, key)
    private fun strings(o: JsonObject?, key: String): List<String> = o.arr(key)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content }.orEmpty()
    private fun col(o: JsonObject?, key: String, i: Int): Double? = (o.arr(key)?.getOrNull(i) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull

    /** `2025-03-01T12:00` (local, as `timezone=auto` returns) → `2025-03-01T12:00:00+01:00`. */
    fun iso(local: String?, offsetSeconds: Int): String? {
        if (local == null) return null
        val t = if (local.length == 16) "$local:00" else local
        val sign = if (offsetSeconds < 0) "-" else "+"
        val a = kotlin.math.abs(offsetSeconds)
        return "$t$sign${(a / 3600).toString().padStart(2, '0')}:${(a / 60 % 60).toString().padStart(2, '0')}"
    }

    /** WMO weather interpretation code → Home Assistant weather condition. */
    fun condition(code: Int?, isDay: Boolean): String? = when (code) {
        null -> null
        0 -> if (isDay) "sunny" else "clear-night"
        1 -> if (isDay) "sunny" else "clear-night"
        2 -> "partlycloudy"
        3 -> "cloudy"
        45, 48 -> "fog"
        51, 53, 55, 61, 63, 80, 81 -> "rainy"
        65, 82 -> "pouring"
        56, 57, 66, 67 -> "snowy-rainy"
        71, 73, 75, 77, 85, 86 -> "snowy"
        95 -> "lightning-rainy"
        96, 99 -> "hail"
        else -> "exceptional"
    }
}
