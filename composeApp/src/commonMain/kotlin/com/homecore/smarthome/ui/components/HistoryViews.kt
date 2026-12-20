package com.homecore.smarthome.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.history.LogbookEntry
import com.homecore.smarthome.history.LogbookEvent
import com.homecore.smarthome.history.Sample
import com.homecore.smarthome.platform.currentTimeMillis
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.mono
import androidx.compose.ui.unit.sp
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

fun clockTime(millis: Long): String {
    val t = Instant.fromEpochMilliseconds(millis).toLocalDateTime(TimeZone.currentSystemDefault())
    return "${t.hour.toString().padStart(2, '0')}:${t.minute.toString().padStart(2, '0')}:${t.second.toString().padStart(2, '0')}"
}

/** History area chart with mono max/min and start/end labels (reference "History (1h)" panel). */
@Composable
fun HistoryChart(samples: List<Sample>, color: Color, unit: String, modifier: Modifier = Modifier) {
    if (samples.size < 2) {
        Text("…", modifier = modifier.padding(8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val min = samples.minOf { it.value }; val max = samples.maxOf { it.value }
    val span = (max - min).takeIf { it > 0.001f } ?: 1f
    val t0 = samples.first().millis; val t1 = samples.last().millis.coerceAtLeast(t0 + 1)
    val grid = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier) {
        Row {
            Text("${formatOne(max.toDouble())}$unit max", fontFamily = mono, fontSize = 10.5.sp, color = muted, modifier = Modifier.weight(1f))
            Text("${formatOne(min.toDouble())}$unit min", fontFamily = mono, fontSize = 10.5.sp, color = muted)
        }
        Canvas(Modifier.fillMaxWidth().height(96.dp).padding(vertical = 8.dp)) {
            drawLine(grid, androidx.compose.ui.geometry.Offset(0f, 0f), androidx.compose.ui.geometry.Offset(size.width, 0f))
            val path = Path()
            samples.forEachIndexed { i, s ->
                val x = (s.millis - t0).toFloat() / (t1 - t0) * size.width
                val y = size.height - (s.value - min) / span * size.height * 0.8f - size.height * 0.1f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            val fill = Path().apply { addPath(path); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
            drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = 0.32f), color.copy(alpha = 0.02f))))
            drawPath(path, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        }
        Row {
            Text(clockTime(t0).dropLast(3), fontFamily = mono, fontSize = 10.5.sp, color = muted, modifier = Modifier.weight(1f))
            Text(clockTime(t1).dropLast(3), fontFamily = mono, fontSize = 10.5.sp, color = muted)
        }
    }
}

fun LogbookEntry.sentence(arabic: Boolean): String {
    val n = if (arabic) nameAr else name
    return when (event) {
        LogbookEvent.TURNED_ON -> if (arabic) "$n تم تشغيله" else "$n turned on"
        LogbookEvent.TURNED_OFF -> if (arabic) "$n تم إيقافه" else "$n turned off"
        LogbookEvent.UNAVAILABLE -> if (arabic) "$n أصبح غير متاح" else "$n became unavailable"
        LogbookEvent.AVAILABLE -> if (arabic) "$n عاد متاحاً" else "$n is available again"
        LogbookEvent.SETPOINT -> if (arabic) "$n ضُبط على $detail" else "$n set to $detail"
        LogbookEvent.MODE -> if (arabic) "$n الوضع: $detail" else "$n mode changed to $detail"
        LogbookEvent.BRIGHTNESS -> if (arabic) "$n السطوع $detail" else "$n brightness $detail"
        LogbookEvent.ADDED -> if (arabic) "$n أُضيف" else "$n was added"
    }
}

private fun LogbookEvent.color() = when (this) {
    LogbookEvent.TURNED_ON, LogbookEvent.AVAILABLE, LogbookEvent.ADDED -> HomeColors.Mint
    LogbookEvent.TURNED_OFF -> Color(0xFF9AA6C2)
    LogbookEvent.UNAVAILABLE -> HomeColors.Coral
    else -> HomeColors.Cyan
}

/** HA-style Logbook timeline (newest first): hairline-separated rows with a mono time. */
@Composable
fun LogbookList(entries: List<LogbookEntry>, arabic: Boolean, max: Int = 30) {
    if (entries.isEmpty()) {
        Text(if (arabic) "لا توجد أحداث بعد" else "No events recorded yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column {
        entries.asReversed().take(max).forEachIndexed { i, e ->
            if (i > 0) HairlineDivider()
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(e.event.color()))
                Text(e.sentence(arabic), Modifier.weight(1f).padding(horizontal = 10.dp), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Text(clockTime(e.millis).dropLast(3), fontFamily = mono, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Energy dashboard: total + per-device bars (HA Energy panel, simplified). */
@Composable
fun EnergyBreakdown(kwh: Map<String, Double>, names: Map<String, String>, sinceMillis: Long, arabic: Boolean) {
    val total = kwh.values.sum()
    val hours = ((currentTimeMillis() - sinceMillis) / 3_600_000.0).coerceAtLeast(1.0 / 60)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(formatKwh(total), fontFamily = mono, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = HomeColors.Amber)
            Text(
                "  " + (if (arabic) "منذ ${clockTime(sinceMillis)} · متوسط ${formatOne(total / hours * 1000)} واط" else "since ${clockTime(sinceMillis)} · avg ${formatOne(total / hours * 1000)} W"),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        val top = kwh.entries.sortedByDescending { it.value }.take(6)
        val max = top.firstOrNull()?.value?.takeIf { it > 0 } ?: 1.0
        top.forEach { (id, v) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(names[id] ?: id, Modifier.width(130.dp), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                Box(Modifier.weight(1f).height(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))) {
                    Box(Modifier.fillMaxWidth((v / max).toFloat()).height(8.dp).clip(CircleShape).background(HomeColors.Amber))
                }
                Text(formatKwh(v), Modifier.padding(start = 8.dp).width(72.dp), fontFamily = mono, fontSize = 11.sp)
            }
        }
    }
}

fun formatKwh(v: Double): String = if (v < 1) "${formatOne(v * 1000)} Wh" else "${formatOne(v)} kWh"
