package com.homecore.smarthome.ui.system

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.energy.DeviceConsumption
import com.homecore.smarthome.energy.EnergyPrefs
import com.homecore.smarthome.energy.EnergySeriesPoint
import com.homecore.smarthome.energy.EnergySummary
import com.homecore.smarthome.energy.GridSource
import com.homecore.smarthome.energy.Tariff
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.history.Sample
import com.homecore.smarthome.platform.currentTimeMillis
import com.homecore.smarthome.system.StatisticId
import com.homecore.smarthome.system.SystemClient
import com.homecore.smarthome.ui.LocalAppContainer
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.HistoryChart
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.components.Switch
import com.homecore.smarthome.ui.dashboard.domainColor
import com.homecore.smarthome.ui.dashboard.s
import com.homecore.smarthome.ui.editor.EditorDialog
import com.homecore.smarthome.ui.editor.SelectField
import com.homecore.smarthome.ui.editor.TextFieldRow
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

private val PERIODS = listOf("day", "week", "month")

/** The start of the energy [period] (today, the last 7 days, the last 30 days) in the local zone. */
internal fun periodStart(period: String, now: Instant = Instant.fromEpochMilliseconds(currentTimeMillis()), zone: TimeZone = TimeZone.currentSystemDefault()): Instant {
    val today = now.toLocalDateTime(zone).date
    val first = when (period) { "week" -> today.minus(DatePeriod(days = 6)); "month" -> today.minus(DatePeriod(days = 29)); else -> today }
    return first.atStartOfDayIn(zone)
}

@Composable
fun EnergySection(client: SystemClient, entities: Map<String, EntityState>, admin: Boolean, onMessage: (String) -> Unit) {
    val t = LocalStrings.current.p4
    val scope = rememberCoroutineScope()
    var period by remember { mutableStateOf("day") }
    var configuring by remember { mutableStateOf(false) }
    val prefs = rememberLoader(client, null as EnergyPrefs?) { client.energyPrefs() }
    val data = rememberLoader(listOf(client, period, prefs.value), null as EnergySummary?) {
        val p = prefs.value
        if (p == null || p.statisticIds().isEmpty()) null else client.energy(periodStart(period).toString(), null, TimeZone.currentSystemDefault().id)
    }
    Block(t["energy"], Lucide.Zap, actions = { if (admin) PillButton(t["configure"], { configuring = true }, icon = Lucide.Settings, style = PillStyle.Outline) }) {
        SegmentedTabs(PERIODS, period, { period = it }, { t["period_$it"] })
        ErrorText(prefs.error ?: data.error)
        val d = data.value
        if (d == null) Muted(if (prefs.value?.statisticIds().isNullOrEmpty()) t["energy_unconfigured"] else t["loading"])
        else EnergyBody(d)
    }
    if (configuring) EnergyConfigDialog(client, prefs.value ?: EnergyPrefs(), onDismiss = { configuring = false }) { new ->
        scope.launch { runCatching { client.saveEnergyPrefs(new) }.onSuccess { configuring = false; prefs.reload() }.onFailure { onMessage(it.message ?: "") } }
    }
}

@Composable
private fun EnergyBody(d: EnergySummary) {
    val t = LocalStrings.current.p4
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tile(t["consumption"], "${two(d.consumption)} kWh", HomeColors.Cyan, Modifier.weight(1f))
        Tile(t["grid_import"], "${two(d.gridImport)} kWh", HomeColors.Coral, Modifier.weight(1f))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tile(t["solar"], "${two(d.solar)} kWh", HomeColors.Amber, Modifier.weight(1f))
        Tile(t["grid_export"], "${two(d.gridExport)} kWh", HomeColors.Mint, Modifier.weight(1f))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tile(t["self_sufficiency"], "${one(d.selfSufficiency * 100)} %", HomeColors.Mint, Modifier.weight(1f))
        Tile(t["net_cost"], "${two(d.netCost)} ${d.currency}", HomeColors.Violet, Modifier.weight(1f))
    }
    if (d.series.size >= 2) {
        Text(t["usage_over_time"], style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        EnergyBars(d.series)
    }
    if (d.devices.isNotEmpty()) {
        Text(t["devices"], style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        d.devices.sortedByDescending { it.kwh }.forEach { dev ->
            Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                Row { Text(dev.name ?: dev.stat, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium); Text("${two(dev.kwh)} kWh", fontFamily = mono, style = MaterialTheme.typography.bodySmall) }
                Share(dev.share.toFloat().coerceIn(0f, 1f))
            }
        }
        if (d.untracked > 0.005) KeyValue(t["untracked"], "${two(d.untracked)} kWh")
    }
}

@Composable
private fun Tile(label: String, value: String, color: Color, modifier: Modifier) {
    GlassPanel(modifier, tint = color.copy(alpha = 0.10f), contentPadding = 12.dp) {
        Column {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, fontFamily = mono, style = MaterialTheme.typography.titleMedium, color = color)
        }
    }
}

@Composable
private fun Share(fraction: Float) {
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val bar = HomeColors.Cyan
    Canvas(Modifier.fillMaxWidth().height(6.dp)) {
        drawRoundRect(track, size = size, cornerRadius = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()))
        drawRoundRect(bar, size = Size(size.width * fraction, size.height), cornerRadius = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()))
    }
}

/** Consumption (cyan) with the solar production (amber) per bucket; more than 48 buckets are folded into days. */
@Composable
private fun EnergyBars(series: List<EnergySeriesPoint>) {
    val buckets = remember(series) {
        if (series.size <= 48) series.map { it.consumption to it.solar }
        else series.groupBy { it.startMs / 86_400_000L }.values.map { g -> g.sumOf { it.consumption } to g.sumOf { it.solar } }
    }
    val max = (buckets.maxOfOrNull { maxOf(it.first, it.second) } ?: 1.0).coerceAtLeast(0.001)
    val c1 = HomeColors.Cyan; val c2 = HomeColors.Amber
    Canvas(Modifier.fillMaxWidth().height(110.dp)) {
        val w = size.width / buckets.size
        buckets.forEachIndexed { i, (use, sun) ->
            val h1 = (use / max * size.height).toFloat(); val h2 = (sun / max * size.height).toFloat()
            drawRect(c2.copy(alpha = 0.55f), Offset(i * w + w * 0.15f, size.height - h2), Size(w * 0.7f, h2))
            drawRect(c1, Offset(i * w + w * 0.15f, size.height - h1), Size(w * 0.7f, h1.coerceAtLeast(1f)), alpha = 0.85f)
        }
    }
}

/** Energy dashboard setup: where the energy comes from (grid, solar), what to track and the price. */
@Composable
private fun EnergyConfigDialog(client: SystemClient, current: EnergyPrefs, onDismiss: () -> Unit, onSave: (EnergyPrefs) -> Unit) {
    val t = LocalStrings.current.p4
    val stats = rememberLoader(client, emptyList<StatisticId>()) { client.statisticIds().filter { it.stateClass.startsWith("total") || it.unit == "kWh" } }
    val ids = stats.value.map { it.id }
    val grid = current.grid.firstOrNull()
    var import by remember { mutableStateOf(grid?.importStat) }
    var export by remember { mutableStateOf(grid?.exportStat) }
    var solar by remember { mutableStateOf(current.solar.toSet()) }
    var devices by remember { mutableStateOf(current.devices.map { it.stat }.toSet()) }
    var price by remember { mutableStateOf(grid?.importTariff?.flat?.let(::two) ?: "") }
    var sellPrice by remember { mutableStateOf(grid?.exportTariff?.flat?.let(::two) ?: "") }
    var currency by remember { mutableStateOf(current.currency) }
    EditorDialog(t["energy_setup"], onDismiss, footer = {
        PillButton(t["save"], {
            val g = import?.let { GridSource(it, export, Tariff(price.toDoubleOrNull() ?: 0.0), Tariff(sellPrice.toDoubleOrNull() ?: 0.0)) }
            onSave(EnergyPrefs(grid = listOfNotNull(g), solar = solar.toList(), batteries = current.batteries, devices = devices.map { DeviceConsumption(it) }, currency = currency.trim().ifEmpty { "EUR" }))
        })
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ErrorText(stats.error)
            if (ids.isEmpty()) Muted(t["no_energy_stats"])
            SelectField(t["grid_import"], ids, import, { it }) { import = it }
            SelectField(t["grid_export"], listOf("") + ids, export ?: "", { it.ifEmpty { "—" } }) { export = it.ifEmpty { null } }
            TextFieldRow(t["price_import"], price, number = true) { price = it }
            TextFieldRow(t["price_export"], sellPrice, number = true) { sellPrice = it }
            TextFieldRow(t["currency"], currency) { currency = it.take(8) }
            Text(t["solar"], style = MaterialTheme.typography.labelMedium)
            ids.forEach { id -> ToggleRow(id, id in solar) { solar = if (it) solar + id else solar - id } }
            Text(t["devices"], style = MaterialTheme.typography.labelMedium)
            ids.forEach { id -> ToggleRow(id, id in devices) { devices = if (it) devices + id else devices - id } }
        }
    }
}

@Composable
private fun ToggleRow(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, fontFamily = mono)
        Switch(on, onChange)
    }
}

// ---------------------------------------------------------------------- dashboard cards

/** Dashboard card `statistics-graph`: the long-term mean (or the change of a total) of one or more sensors. */
@Composable
fun StatisticsGraphCard(card: JsonObject, modifier: Modifier = Modifier) {
    val t = LocalStrings.current.p4
    val c = LocalAppContainer.current
    val hub by (c?.hub ?: return).collectAsState()
    val client = remember(hub) { SystemClient { type, body -> hub.command(type, body) } }
    val ids = (card["entities"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content ?: (it as? JsonObject)?.s("entity") }.orEmpty().take(4)
    val period = card.s("period") ?: "hour"
    val days = (card["days_to_show"] as? JsonPrimitive)?.doubleOrNull?.toInt()?.coerceIn(1, 400) ?: 7
    val data = rememberLoader(listOf(hub, ids, period, days), emptyMap<String, List<com.homecore.smarthome.system.StatRowInfo>>()) {
        if (ids.isEmpty()) emptyMap() else client.statistics(ids, Instant.fromEpochMilliseconds(currentTimeMillis() - days * 86_400_000L).toString(), null, period, TimeZone.currentSystemDefault().id)
    }
    GlassPanel(modifier.fillMaxWidth()) {
        Column {
            com.homecore.smarthome.ui.components.CardTitle(card.s("title") ?: t["statistics"], icon = Lucide.ChartLine)
            if (hub.kind != "server") Muted(t["needs_server"]) else ErrorText(data.error)
            ids.forEach { id ->
                val rows = data.value[id].orEmpty()
                val st = hub.entities.value[id]
                Text(st?.attributes?.s("friendly_name") ?: id, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                val samples = rows.mapNotNull { r -> (r.mean ?: r.change)?.let { Sample(r.startMs, it.toFloat()) } }
                if (samples.size >= 2) HistoryChart(samples, domainColor(id.substringBefore('.')), st?.attributes?.s("unit_of_measurement").orEmpty(), Modifier.fillMaxWidth())
                else Muted(t["no_statistics"])
            }
        }
    }
}

/** Dashboard card `energy-summary`: today's (or the week's, month's) totals. */
@Composable
fun EnergySummaryCard(card: JsonObject, modifier: Modifier = Modifier) {
    val t = LocalStrings.current.p4
    val c = LocalAppContainer.current
    val hub by (c?.hub ?: return).collectAsState()
    val client = remember(hub) { SystemClient { type, body -> hub.command(type, body) } }
    val period = card.s("period") ?: "day"
    val data = rememberLoader(listOf(hub, period), null as EnergySummary?) {
        val p = client.energyPrefs()
        if (p.statisticIds().isEmpty()) null else client.energy(periodStart(period).toString(), null, TimeZone.currentSystemDefault().id)
    }
    GlassPanel(modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            com.homecore.smarthome.ui.components.CardTitle(card.s("title") ?: t["energy"], icon = Lucide.Zap)
            if (hub.kind != "server") Muted(t["needs_server"]) else ErrorText(data.error)
            val d = data.value
            if (d == null && hub.kind == "server" && data.error == null) Muted(t["energy_unconfigured"])
            if (d != null) EnergyBody(d)
        }
    }
}
