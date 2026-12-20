package com.homecore.smarthome.ui.automation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ExpandMore
import com.homecore.smarthome.ui.components.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.homecore.smarthome.ui.components.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import com.homecore.smarthome.ui.components.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.homecore.smarthome.model.AC_MAX_TEMP
import com.homecore.smarthome.model.AC_MIN_TEMP
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationCondition
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.Metric
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.platform.currentTimeMillis
import com.homecore.smarthome.ui.components.GlassPanel

private fun SmartDevice.metrics(): List<Metric> = when (type) {
    DeviceType.SENSOR -> listOf(Metric.TEMPERATURE, Metric.HUMIDITY)
    DeviceType.AC -> listOf(Metric.TEMPERATURE, Metric.TARGET_TEMP)
    DeviceType.SWITCH -> listOf(Metric.POWER)
    DeviceType.LIGHT -> listOf(Metric.BRIGHTNESS)
    DeviceType.CAMERA -> emptyList()
}

/**
 * Home Assistant–style visual automation editor: WHEN (triggers, any) → AND IF (conditions, all) → THEN DO (actions, in order).
 */
@Composable
fun AutomationEditor(
    initial: AutomationRule?,
    devices: List<SmartDevice>,
    scenes: List<SmartScene>,
    arabic: Boolean,
    onSave: (AutomationRule) -> Unit,
    onDismiss: () -> Unit,
) {
    val txt = AutomationText(devices, scenes, arabic)
    fun t(en: String, ar: String) = if (arabic) ar else en
    var name by remember { mutableStateOf(initial?.name ?: "") }
    val triggers = remember { mutableStateListOf<AutomationTrigger>().apply { addAll(initial?.triggers.orEmpty()) } }
    val conditions = remember { mutableStateListOf<AutomationCondition>().apply { addAll(initial?.conditions.orEmpty()) } }
    val actions = remember { mutableStateListOf<AutomationAction>().apply { addAll(initial?.actions.orEmpty()) } }
    val firstDevice = devices.firstOrNull()?.id ?: ""
    val firstSensor = devices.firstOrNull { it.type == DeviceType.SENSOR } ?: devices.firstOrNull()
    val firstControllable = devices.firstOrNull { it.isControllable }?.id ?: firstDevice

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassPanel(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(12.dp), strong = true, opaque = true, contentPadding = 20.dp) {
            Column(Modifier.heightIn(max = 760.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (initial == null) t("New automation", "أتمتة جديدة") else t("Edit automation", "تعديل الأتمتة"),
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                OutlinedTextField(name, { name = it }, label = { Text(t("Name", "الاسم")) }, singleLine = true, modifier = Modifier.fillMaxWidth())

                // ---------------- WHEN ----------------
                Block(t("When (any trigger)", "عندما (أي مُشغّل)"), t("Add trigger", "إضافة مُشغّل"), listOf(
                    t("Time", "وقت") to { triggers += AutomationTrigger.Time("18:00") },
                    t("Device turns on/off", "تشغيل/إيقاف جهاز") to { triggers += AutomationTrigger.State(firstControllable, true) },
                    t("Numeric value", "قيمة رقمية") to { firstSensor?.let { triggers += AutomationTrigger.NumericState(it.id, it.metrics().first(), above = 25.0) } },
                )) {
                    triggers.forEachIndexed { i, tr ->
                        ItemRow(txt.trigger(tr), onDelete = { triggers.removeAt(i) }) {
                            when (tr) {
                                is AutomationTrigger.Time -> TimeField(tr.at) { triggers[i] = tr.copy(at = it) }
                                is AutomationTrigger.State -> {
                                    DevicePicker(devices.filter { it.isControllable }, tr.deviceId, arabic) { triggers[i] = tr.copy(deviceId = it) }
                                    OnOff(tr.on, arabic) { triggers[i] = tr.copy(on = it) }
                                }
                                is AutomationTrigger.NumericState -> NumericEditor(devices, tr.deviceId, tr.metric, tr.above, tr.below, txt, arabic) { d, m, a, b ->
                                    triggers[i] = AutomationTrigger.NumericState(d, m, a, b)
                                }
                            }
                        }
                    }
                }

                // ---------------- AND IF ----------------
                Block(t("And if (all conditions)", "وإذا (كل الشروط)"), t("Add condition", "إضافة شرط"), listOf(
                    t("Device state", "حالة جهاز") to { conditions += AutomationCondition.State(firstControllable, true) },
                    t("Numeric value", "قيمة رقمية") to { firstSensor?.let { conditions += AutomationCondition.NumericState(it.id, it.metrics().first(), below = 30.0) } },
                    t("Time window", "فترة زمنية") to { conditions += AutomationCondition.TimeWindow("07:00", "23:00") },
                )) {
                    conditions.forEachIndexed { i, c ->
                        ItemRow(txt.condition(c), onDelete = { conditions.removeAt(i) }) {
                            when (c) {
                                is AutomationCondition.State -> {
                                    DevicePicker(devices.filter { it.isControllable }, c.deviceId, arabic) { conditions[i] = c.copy(deviceId = it) }
                                    OnOff(c.on, arabic) { conditions[i] = c.copy(on = it) }
                                }
                                is AutomationCondition.NumericState -> NumericEditor(devices, c.deviceId, c.metric, c.above, c.below, txt, arabic) { d, m, a, b ->
                                    conditions[i] = AutomationCondition.NumericState(d, m, a, b)
                                }
                                is AutomationCondition.TimeWindow -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TimeField(c.after, Modifier.weight(1f)) { conditions[i] = c.copy(after = it) }
                                    TimeField(c.before, Modifier.weight(1f)) { conditions[i] = c.copy(before = it) }
                                }
                            }
                        }
                    }
                }

                // ---------------- THEN DO ----------------
                Block(t("Then do (in order)", "ثم نفّذ (بالترتيب)"), t("Add action", "إضافة إجراء"), listOf(
                    t("Control device", "التحكم بجهاز") to { actions += AutomationAction.Device(DeviceCommand(firstControllable, isOn = true)) },
                    t("Activate scene", "تشغيل مشهد") to { scenes.firstOrNull()?.let { actions += AutomationAction.Scene(it.id) } },
                    t("Wait", "انتظار") to { actions += AutomationAction.Delay(60) },
                    t("Send notification", "إرسال إشعار") to { actions += AutomationAction.Notify(t("Automation ran", "تم تنفيذ الأتمتة")) },
                )) {
                    actions.forEachIndexed { i, a ->
                        ItemRow(txt.action(a), onDelete = { actions.removeAt(i) }) {
                            when (a) {
                                is AutomationAction.Device -> CommandEditor(devices, a.command, arabic) { actions[i] = AutomationAction.Device(it) }
                                is AutomationAction.Scene -> Picker(scenes.map { it.id to it.displayName(arabic) }, a.sceneId) { actions[i] = AutomationAction.Scene(it) }
                                is AutomationAction.Delay -> NumberField(t("Seconds", "ثوانٍ"), a.seconds.toDouble()) { v -> v?.let { actions[i] = AutomationAction.Delay(it.toInt().coerceAtLeast(0)) } }
                                is AutomationAction.Notify -> OutlinedTextField(a.message, { actions[i] = AutomationAction.Notify(it) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text(t("Cancel", "إلغاء")) }
                    Button(
                        enabled = name.isNotBlank() && triggers.isNotEmpty() && actions.isNotEmpty(),
                        onClick = {
                            onSave(AutomationRule(
                                id = initial?.id ?: "homecore_${currentTimeMillis()}",
                                name = name.trim(), triggers = triggers.toList(), conditions = conditions.toList(), actions = actions.toList(),
                                enabled = initial?.enabled ?: true, lastTriggeredMillis = initial?.lastTriggeredMillis,
                            ))
                        },
                    ) { Text(t("Save", "حفظ")) }
                }
            }
        }
    }
}

@Composable
private fun Block(title: String, addLabel: String, addOptions: List<Pair<String, () -> Unit>>, content: @Composable () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    HorizontalDivider()
    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    content()
    Box {
        OutlinedButton(onClick = { menu = true }) { Icon(Icons.Rounded.Add, null); Text(" $addLabel") }
        DropdownMenu(menu, { menu = false }) {
            addOptions.forEach { (label, action) -> DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; action() }) }
        }
    }
}

@Composable
private fun ItemRow(summary: String, onDelete: () -> Unit, editor: @Composable () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 12.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(summary, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = onDelete) { Icon(Icons.Rounded.Delete, null, tint = MaterialTheme.colorScheme.error) }
            }
            editor()
        }
    }
}

@Composable
private fun <T> Picker(options: List<Pair<T, String>>, selected: T, modifier: Modifier = Modifier, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(options.firstOrNull { it.first == selected }?.second ?: selected.toString(), Modifier.weight(1f), maxLines = 1)
            Icon(Icons.Rounded.ExpandMore, null)
        }
        DropdownMenu(open, { open = false }) {
            options.forEach { (value, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { open = false; onSelect(value) }) }
        }
    }
}

@Composable
private fun DevicePicker(devices: List<SmartDevice>, selected: String, arabic: Boolean, onSelect: (String) -> Unit) =
    Picker(devices.map { it.id to it.displayName(arabic) }, selected, Modifier.fillMaxWidth(), onSelect)

@Composable
private fun OnOff(on: Boolean, arabic: Boolean, onChange: (Boolean) -> Unit) =
    Picker(listOf(true to (if (arabic) "تشغيل" else "On"), false to (if (arabic) "إيقاف" else "Off")), on, Modifier.fillMaxWidth(), onChange)

@Composable
private fun TimeField(value: String, modifier: Modifier = Modifier.fillMaxWidth(), onChange: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    val valid = Regex("^([01]\\d|2[0-3]):[0-5]\\d$").matches(text)
    OutlinedTextField(
        text, { text = it; if (Regex("^([01]\\d|2[0-3]):[0-5]\\d$").matches(it)) onChange(it) },
        label = { Text("HH:mm") }, isError = !valid, singleLine = true, modifier = modifier,
    )
}

@Composable
private fun NumberField(label: String, value: Double?, modifier: Modifier = Modifier.fillMaxWidth(), onChange: (Double?) -> Unit) {
    var text by remember(value) { mutableStateOf(value?.let(AutomationText::fmt) ?: "") }
    OutlinedTextField(
        text, { text = it; onChange(it.toDoubleOrNull()) }, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = modifier,
    )
}

@Composable
private fun NumericEditor(
    devices: List<SmartDevice>, deviceId: String, metric: Metric, above: Double?, below: Double?,
    txt: AutomationText, arabic: Boolean, onChange: (String, Metric, Double?, Double?) -> Unit,
) {
    val candidates = devices.filter { it.type != DeviceType.SWITCH || it.powerWatts != null }
    DevicePicker(candidates, deviceId, arabic) { id ->
        val m = devices.first { it.id == id }.metrics()
        onChange(id, if (metric in m) metric else m.first(), above, below)
    }
    val metrics = devices.firstOrNull { it.id == deviceId }?.metrics() ?: Metric.entries
    Picker(metrics.map { it to txt.metric(it) }, metric, Modifier.fillMaxWidth()) { onChange(deviceId, it, above, below) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField(if (arabic) "أعلى من" else "Above", above, Modifier.weight(1f)) { onChange(deviceId, metric, it, below) }
        NumberField(if (arabic) "أقل من" else "Below", below, Modifier.weight(1f)) { onChange(deviceId, metric, above, it) }
    }
}

@Composable
private fun CommandEditor(devices: List<SmartDevice>, cmd: DeviceCommand, arabic: Boolean, onChange: (DeviceCommand) -> Unit) {
    val controllable = devices.filter { it.isControllable }
    DevicePicker(controllable, cmd.deviceId, arabic) { onChange(DeviceCommand(it, isOn = true)) }
    val device = devices.firstOrNull { it.id == cmd.deviceId } ?: return
    OnOff(cmd.isOn != false, arabic) { on -> onChange(if (on) cmd.copy(isOn = true) else DeviceCommand(cmd.deviceId, isOn = false)) }
    if (cmd.isOn == false) return
    when (device.type) {
        DeviceType.LIGHT -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberField(if (arabic) "السطوع %" else "Brightness %", cmd.brightness?.toDouble(), Modifier.weight(1f)) {
                onChange(cmd.copy(brightness = it?.toInt()?.coerceIn(1, 100)))
            }
            NumberField("Kelvin", cmd.colorTempKelvin?.toDouble(), Modifier.weight(1f)) {
                onChange(cmd.copy(colorTempKelvin = it?.toInt()?.coerceIn(2700, 6500)))
            }
        }
        DeviceType.AC -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            NumberField("°C ($AC_MIN_TEMP–$AC_MAX_TEMP)", cmd.targetTempC?.toDouble(), Modifier.weight(1f)) {
                onChange(cmd.copy(targetTempC = it?.toInt()?.coerceIn(AC_MIN_TEMP, AC_MAX_TEMP)))
            }
            Picker(listOf<Pair<AcMode?, String>>(null to "—") + AcMode.entries.map { it to it.name.lowercase() }, cmd.acMode, Modifier.weight(1f)) {
                onChange(cmd.copy(acMode = it))
            }
        }
        else -> Unit
    }
}

