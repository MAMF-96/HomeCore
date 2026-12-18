package com.homecore.smarthome.ui.automation

import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationCondition
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.Metric
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene

/** Human-readable (EN/AR) sentences for automation building blocks. */
class AutomationText(private val devices: List<SmartDevice>, private val scenes: List<SmartScene>, private val ar: Boolean) {
    fun device(id: String) = devices.firstOrNull { it.id == id }?.displayName(ar) ?: id
    fun scene(id: String) = scenes.firstOrNull { it.id == id }?.displayName(ar) ?: id

    fun metric(m: Metric) = when (m) {
        Metric.TEMPERATURE -> if (ar) "الحرارة" else "temperature"
        Metric.HUMIDITY -> if (ar) "الرطوبة" else "humidity"
        Metric.POWER -> if (ar) "الطاقة" else "power"
        Metric.BRIGHTNESS -> if (ar) "السطوع" else "brightness"
        Metric.TARGET_TEMP -> if (ar) "الحرارة المطلوبة" else "target temp"
    }

    private fun range(above: Double?, below: Double?) = listOfNotNull(
        above?.let { (if (ar) "أعلى من " else "above ") + fmt(it) },
        below?.let { (if (ar) "أقل من " else "below ") + fmt(it) },
    ).joinToString(if (ar) " و " else " and ")

    fun trigger(t: AutomationTrigger) = when (t) {
        is AutomationTrigger.Time -> if (ar) "الساعة ${t.at}" else "At ${t.at}"
        is AutomationTrigger.State -> "${device(t.deviceId)} " + if (ar) (if (t.on) "يعمل" else "يتوقف") else (if (t.on) "turns on" else "turns off")
        is AutomationTrigger.NumericState -> "${device(t.deviceId)} ${metric(t.metric)} ${range(t.above, t.below)}"
    }

    fun condition(c: AutomationCondition) = when (c) {
        is AutomationCondition.State -> "${device(c.deviceId)} " + if (ar) (if (c.on) "يعمل" else "مطفأ") else (if (c.on) "is on" else "is off")
        is AutomationCondition.NumericState -> "${device(c.deviceId)} ${metric(c.metric)} ${range(c.above, c.below)}"
        is AutomationCondition.TimeWindow -> if (ar) "بين ${c.after} و ${c.before}" else "Between ${c.after} and ${c.before}"
    }

    fun action(a: AutomationAction) = when (a) {
        is AutomationAction.Device -> "${device(a.command.deviceId)} → ${command(a.command)}"
        is AutomationAction.Scene -> (if (ar) "تشغيل " else "Activate ") + scene(a.sceneId)
        is AutomationAction.Delay -> (if (ar) "انتظر " else "Wait ") + duration(a.seconds)
        is AutomationAction.Notify -> (if (ar) "إشعار: " else "Notify: ") + a.message
    }

    fun command(c: DeviceCommand) = listOfNotNull(
        c.isOn?.let { if (ar) (if (it) "تشغيل" else "إيقاف") else (if (it) "on" else "off") },
        c.brightness?.let { "$it%" },
        c.colorTempKelvin?.let { "${it}K" },
        c.targetTempC?.let { "$it°" },
        c.acMode?.name?.lowercase(),
    ).joinToString(" · ")

    private fun duration(s: Int) = when {
        s >= 3600 && s % 3600 == 0 -> "${s / 3600}h"
        s >= 60 && s % 60 == 0 -> "${s / 60} min"
        else -> "${s}s"
    }

    companion object {
        fun fmt(v: Double) = if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
    }
}
