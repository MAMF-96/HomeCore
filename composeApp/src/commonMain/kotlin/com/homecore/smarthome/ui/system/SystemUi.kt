package com.homecore.smarthome.ui.system

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.ui.components.CardTitle
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.theme.mono
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs

/** A value loaded from the hub, with its error and a [reload]. */
class Loader<T>(initial: T) {
    var value by mutableStateOf(initial)
    var error by mutableStateOf<String?>(null)
    var loading by mutableStateOf(true)
    var tick by mutableIntStateOf(0)
    fun reload() { tick++ }
}

@Composable
fun <T> rememberLoader(key: Any?, initial: T, block: suspend () -> T): Loader<T> {
    val loader = remember(key) { Loader(initial) }
    LaunchedEffect(key, loader.tick) {
        loader.loading = true
        try {
            loader.value = block()
            loader.error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loader.error = e.message ?: e.toString()
        }
        loader.loading = false
    }
    return loader
}

/** A glass card with a heading. */
@Composable
fun Block(title: String, icon: ImageVector? = null, modifier: Modifier = Modifier, actions: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    GlassPanel(modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CardTitle(title, Modifier.weight(1f), icon)
                actions()
            }
            content()
        }
    }
}

@Composable
fun KeyValue(key: String, value: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(key, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        Text(value, fontFamily = mono, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun ErrorText(text: String?, modifier: Modifier = Modifier) {
    if (text != null) Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = modifier.padding(vertical = 4.dp))
}

@Composable
fun Muted(text: String, modifier: Modifier = Modifier) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, modifier = modifier.padding(vertical = 4.dp))
}

@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(8.dp).clip(CircleShape).background(color))
}

// ---------------------------------------------------------------------- formatting

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = -1
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    return one(v) + " " + units[i]
}

/** One decimal, no locale surprises (the app's mono figures). */
fun one(v: Double): String {
    val r = kotlin.math.round(v * 10) / 10
    val s = r.toString()
    return if (s.endsWith(".0")) s.dropLast(2) else s
}

fun two(v: Double): String {
    val r = kotlin.math.round(v * 100) / 100
    val whole = r.toLong()
    val frac = kotlin.math.round(abs(r - whole) * 100).toInt()
    return if (frac == 0) whole.toString() else "${if (r < 0 && whole == 0L) "-" else ""}$whole.${frac.toString().padStart(2, '0')}".trimEnd('0')
}

/** `2025-03-02 14:05` in the device's time zone; the input is an ISO instant. */
fun formatTime(iso: String?): String {
    if (iso == null) return "—"
    val i = runCatching { Instant.parse(iso) }.getOrNull() ?: return iso
    return formatInstant(i)
}

fun formatInstant(i: Instant): String {
    val d = i.toLocalDateTime(TimeZone.currentSystemDefault())
    fun p(n: Int) = n.toString().padStart(2, '0')
    return "${d.year}-${p(d.monthNumber)}-${p(d.dayOfMonth)} ${p(d.hour)}:${p(d.minute)}"
}

fun formatClock(epochSec: Double): String {
    val d = Instant.fromEpochMilliseconds((epochSec * 1000).toLong()).toLocalDateTime(TimeZone.currentSystemDefault())
    fun p(n: Int) = n.toString().padStart(2, '0')
    return "${p(d.hour)}:${p(d.minute)}:${p(d.second)}"
}

fun formatUptime(seconds: Long): String {
    val d = seconds / 86_400; val h = seconds % 86_400 / 3_600; val m = seconds % 3_600 / 60
    return if (d > 0) "${d}d ${h}h" else if (h > 0) "${h}h ${m}m" else "${m}m"
}
