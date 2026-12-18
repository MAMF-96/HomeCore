package com.homecore.smarthome.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AcUnit
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Power
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.ui.strings.Strings
import com.homecore.smarthome.ui.theme.HomeColors

fun DeviceType.icon(): ImageVector = when (this) {
    DeviceType.SWITCH -> Icons.Rounded.Power
    DeviceType.LIGHT -> Icons.Rounded.Lightbulb
    DeviceType.AC -> Icons.Rounded.AcUnit
    DeviceType.SENSOR -> Icons.Rounded.Sensors
}

fun SmartDevice.accent(): Color = when (type) {
    DeviceType.LIGHT -> rgbHex?.let(::parseHex)?.takeIf { it != Color.White } ?: HomeColors.Amber
    DeviceType.AC -> when (acMode) { AcMode.HEAT -> HomeColors.Coral; AcMode.FAN -> HomeColors.Mint; else -> HomeColors.Ice }
    DeviceType.SWITCH -> HomeColors.Mint
    DeviceType.SENSOR -> HomeColors.Violet
}

fun SmartDevice.statusLine(s: Strings): String = when (type) {
    DeviceType.SWITCH -> if (isOn) "${powerWatts?.let { formatOne(it) } ?: 0} W" else s.off
    DeviceType.LIGHT -> if (isOn) "${brightness ?: 0}% · ${colorTempKelvin ?: 0}K" else s.off
    DeviceType.AC -> if (isOn) "${targetTempC}° · ${acMode?.name?.lowercase()}" else "${s.off} · ${ambientTempC}°"
    DeviceType.SENSOR -> listOfNotNull(temperatureC?.let { "$it°" }, humidityPercent?.let { "$it%" }).joinToString(" · ").ifEmpty { "—" }
}

fun formatOne(v: Double): String {
    val r = kotlin.math.round(v * 10) / 10
    return if (r == r.toLong().toDouble()) r.toLong().toString() else r.toString()
}

fun parseHex(hex: String): Color? = runCatching {
    val clean = hex.removePrefix("#")
    Color(("FF$clean").toLong(16))
}.getOrNull()

fun Color.toHex(): String {
    fun c(f: Float) = (f * 255).toInt().coerceIn(0, 255).toString(16).padStart(2, '0').uppercase()
    return "#${c(red)}${c(green)}${c(blue)}"
}

/** Approximate black-body color for a Kelvin value (2700K..6500K). */
fun kelvinColor(k: Int): Color {
    val t = ((k - 2700f) / (6500f - 2700f)).coerceIn(0f, 1f)
    return Color(1f, 0.71f + 0.27f * t, 0.42f + 0.56f * t)
}
