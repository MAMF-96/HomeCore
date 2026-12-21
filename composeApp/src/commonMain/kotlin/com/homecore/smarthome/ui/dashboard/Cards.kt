package com.homecore.smarthome.ui.dashboard

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.homecore.smarthome.dashboard.CardSchemas
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.hub.TemplateRender
import com.homecore.smarthome.ui.camera.CameraFeedView
import com.homecore.smarthome.ui.camera.rememberCameraFeed
import com.homecore.smarthome.ui.components.CardTitle
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.HistoryChart
import com.homecore.smarthome.ui.components.HomeSlider
import com.homecore.smarthome.ui.components.IconTile
import com.homecore.smarthome.ui.components.Switch
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p3
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.display
import com.homecore.smarthome.ui.theme.mono
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Renders one Lovelace card config (any supported type; unknown types get a placeholder). */
@Composable
fun LovelaceCard(card: JsonObject, modifier: Modifier = Modifier, depth: Int = 0) {
    if (depth > 8) return
    when (card.s("type")) {
        "tile" -> TileCard(card, modifier)
        "button" -> ButtonCard(card, modifier)
        "entities" -> EntitiesCard(card, modifier)
        "glance" -> GlanceCard(card, modifier)
        "light" -> LightCard(card, modifier)
        "thermostat" -> ThermostatCard(card, modifier)
        "media-control" -> MediaCard(card, modifier)
        "gauge" -> GaugeCard(card, modifier)
        "sensor" -> SensorCard(card, modifier)
        "history-graph" -> HistoryGraphCard(card, modifier)
        "picture-entity" -> PictureEntityCard(card, modifier)
        "weather-forecast" -> WeatherCard(card, modifier)
        "calendar" -> CalendarCard(card, modifier)
        "markdown" -> MarkdownCard(card, modifier)
        "map" -> MapCard(card, modifier)
        "heading" -> HeadingCard(card, modifier)
        "conditional" -> ConditionalCard(card, modifier, depth)
        "horizontal-stack" -> Row(modifier, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            card.cards().forEach { LovelaceCard(it, Modifier.weight(1f), depth + 1) }
        }
        "vertical-stack" -> Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            card.cards().forEach { LovelaceCard(it, Modifier.fillMaxWidth(), depth + 1) }
        }
        "grid" -> GridCard(card, modifier, depth)
        else -> UnknownCard(card, modifier)
    }
}

@Composable
private fun Frame(modifier: Modifier, tint: Color? = null, padding: Int = 14, content: @Composable () -> Unit) {
    GlassPanel(modifier.fillMaxWidth(), tint = tint, contentPadding = padding.dp) { Column { content() } }
}

@Composable
private fun EntityMissing(entityId: String?, modifier: Modifier) = Frame(modifier) {
    Text(entityId ?: "—", style = MaterialTheme.typography.bodyMedium, fontFamily = mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text(if (entityId == null) "entity?" else "unavailable", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun Modifier.tap(enabled: Boolean, label: String, onClick: () -> Unit): Modifier =
    if (!enabled) this else this.clickable(role = Role.Button, onClickLabel = label, onClick = onClick)

/** Runs the card's `tap_action` (default: toggle / press for [entityId]). */
private fun runTap(card: JsonObject, entityId: String?, actions: CardActions, key: String = "tap_action") {
    val ta = card.obj(key)
    when (val a = ta?.s("action") ?: "default") {
        "none" -> {}
        "navigate" -> ta?.s("navigation_path")?.let { actions.navigate(it.substringAfterLast('/')) }
        "call-service", "perform-action" -> {
            if (ta == null) return
            val svc = ta.s("perform_action") ?: ta.s("service") ?: return
            val data = (ta.obj("data") ?: ta.obj("service_data") ?: JsonObject(emptyMap())).let { d ->
                ta.obj("target")?.let { JsonObject(d + it) } ?: d
            }
            actions.call(svc.substringBefore('.'), svc.substringAfter('.'), data)
        }
        else -> if (a == "default" || a == "toggle" || a == "more-info") entityId?.let {
            if (isToggleable(it) || isPressable(it)) actions.toggle(it)
        }
    }
}

// ---------------------------------------------------------------------- entity cards

@Composable
private fun TileCard(card: JsonObject, modifier: Modifier) {
    val id = card.s("entity")
    val st = rememberEntity(id) ?: return EntityMissing(id, modifier)
    val actions = LocalCardActions.current
    val editing = LocalEditing.current
    val color = domainColor(st.domain)
    val active = st.isActive()
    val name = card.s("name") ?: st.name()
    GlassPanel(
        modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.tap(!editing, name) { runTap(card, id, actions) },
        tint = if (active) color else null, contentPadding = 12.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(iconFor(card.s("icon") ?: st.attributes.s("icon"), id, st.attributes.s("device_class")), color, size = 40.dp, active = active)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (card.b("hide_state") != true) Text(
                    st.display(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ButtonCard(card: JsonObject, modifier: Modifier) {
    val id = card.s("entity")
    val st = rememberEntity(id)
    val actions = LocalCardActions.current
    val editing = LocalEditing.current
    val name = card.s("name") ?: st?.name() ?: id ?: "Button"
    val color = id?.let { domainColor(it.substringBefore('.')) } ?: HomeColors.Cyan
    val active = st?.isActive() == true
    GlassPanel(
        modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.tap(!editing, name) { runTap(card, id, actions) },
        tint = if (active) color else null, contentPadding = 14.dp,
    ) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (card.b("show_icon") != false) IconTile(iconFor(card.s("icon") ?: st?.attributes?.s("icon"), id), color, size = 52.dp, iconSize = 26.dp, active = active || st == null)
            if (card.b("show_name") != false) Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
            if (card.b("show_state") == true && st != null) Text(st.display(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun EntitiesCard(card: JsonObject, modifier: Modifier) = Frame(modifier) {
    card.s("title")?.let { CardTitle(it, Modifier.padding(bottom = 6.dp), icon = card.s("icon")?.let { i -> iconFor(i) }) }
    val rows = card.entityRows()
    if (rows.isEmpty()) Text(LocalStrings.current.p3.noEntities, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    rows.forEach { (id, row) -> EntityRow(id, row, card.b("state_color") ?: true) }
}

@Composable
private fun EntityRow(entityId: String, row: JsonObject, stateColor: Boolean) {
    val st = rememberEntity(entityId)
    val actions = LocalCardActions.current
    val editing = LocalEditing.current
    val domain = entityId.substringBefore('.')
    val name = row.s("name") ?: st?.name() ?: entityId
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        IconTile(iconFor(row.s("icon") ?: st?.attributes?.s("icon"), entityId, st?.attributes?.s("device_class")), domainColor(domain), size = 32.dp, iconSize = 16.dp, active = !stateColor || st?.isActive() == true, radius = 9.dp)
        Spacer(Modifier.width(10.dp))
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        when {
            st == null -> Text("unavailable", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            isToggleable(entityId) && domain !in setOf("lock", "cover", "media_player") ->
                Switch(st.state == "on", { if (!editing) actions.toggle(entityId) }, enabled = !editing && st.state != "unavailable")
            isPressable(entityId) -> TextAction(if (domain == "scene" || domain == "script") "Run" else "Press", !editing) { actions.toggle(entityId) }
            domain == "lock" -> TextAction(if (st.state == "locked") "Unlock" else "Lock", !editing) { actions.toggle(entityId) }
            else -> Text(st.display(), style = MaterialTheme.typography.bodyMedium, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun TextAction(text: String, enabled: Boolean, onClick: () -> Unit) {
    Text(
        text, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).tap(enabled, text, onClick).padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun GlanceCard(card: JsonObject, modifier: Modifier) = Frame(modifier) {
    card.s("title")?.let { CardTitle(it, Modifier.padding(bottom = 8.dp)) }
    val actions = LocalCardActions.current
    val editing = LocalEditing.current
    val cols = (card.d("columns")?.toInt() ?: 5).coerceIn(1, 8)
    card.entityRows().chunked(cols).forEach { line ->
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            line.forEach { (id, row) ->
                val st = rememberEntity(id)
                val name = row.s("name") ?: st?.name() ?: id
                Column(
                    Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).semantics(mergeDescendants = true) {}.tap(!editing, name) { runTap(row, id, actions) }.padding(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (card.b("show_name") != false) Text(name, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (card.b("show_icon") != false) Icon(
                        iconFor(row.s("icon") ?: st?.attributes?.s("icon"), id, st?.attributes?.s("device_class")), null,
                        tint = if (st?.isActive() == true) domainColor(id.substringBefore('.')) else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp).size(22.dp),
                    )
                    if (card.b("show_state") != false) Text(st?.display() ?: "—", style = MaterialTheme.typography.labelSmall, fontFamily = mono, maxLines = 1)
                }
            }
            repeat(cols - line.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun LightCard(card: JsonObject, modifier: Modifier) {
    val id = card.s("entity")
    val st = rememberEntity(id) ?: return EntityMissing(id, modifier)
    val actions = LocalCardActions.current
    val editing = LocalEditing.current
    val on = st.state == "on"
    val bri = (st.attrNum("brightness") ?: if (on) 255.0 else 0.0).toFloat() / 255f
    var local by remember(bri) { mutableStateOf(bri) }
    Frame(modifier, tint = if (on) HomeColors.Amber else null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(iconFor(card.s("icon"), id), HomeColors.Amber, active = on)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(card.s("name") ?: st.name(), style = MaterialTheme.typography.titleSmall, maxLines = 1)
                Text(if (on) "${(bri * 100).toInt()} %" else st.display(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(on, { if (!editing) actions.toggle(st.entityId) }, enabled = !editing)
        }
        HomeSlider(
            local, { local = it }, Modifier.fillMaxWidth().padding(top = 10.dp), enabled = !editing,
            onValueChangeFinished = { actions.call("light", "turn_on", jsonOf("entity_id" to st.entityId, "brightness" to (local * 255).toInt())) },
            accent = HomeColors.Amber,
        )
    }
}

@Composable
private fun ThermostatCard(card: JsonObject, modifier: Modifier) {
    val id = card.s("entity")
    val st = rememberEntity(id) ?: return EntityMissing(id, modifier)
    val actions = LocalCardActions.current
    val editing = LocalEditing.current
    val target = st.attrNum("temperature")
    val step = st.attrNum("target_temp_step") ?: 0.5
    Frame(modifier, tint = if (st.isActive()) HomeColors.Coral else null) {
        CardTitle(card.s("name") ?: st.name(), icon = Lucide.Thermometer)
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(target?.let { formatNum(it) + "°" } ?: "—", fontFamily = display, fontSize = 34.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    listOfNotNull(st.state.replace('_', ' '), st.attrNum("current_temperature")?.let { "· ${formatNum(it)}°" }).joinToString(" "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val set = { v: Double -> actions.call("climate", "set_temperature", jsonOf("entity_id" to st.entityId, "temperature" to v)) }
            IconButton({ target?.let { set(it - step) } }, enabled = !editing && target != null) { Icon(Lucide.Minus, "−") }
            IconButton({ target?.let { set(it + step) } }, enabled = !editing && target != null) { Icon(Lucide.Plus, "+") }
        }
    }
}

@Composable
private fun MediaCard(card: JsonObject, modifier: Modifier) {
    val id = card.s("entity")
    val st = rememberEntity(id) ?: return EntityMissing(id, modifier)
    val actions = LocalCardActions.current
    val editing = LocalEditing.current
    val playing = st.state == "playing"
    fun svc(s: String) = actions.call("media_player", s, jsonOf("entity_id" to st.entityId))
    Frame(modifier, tint = if (playing) HomeColors.Violet else null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(Lucide.Tv, HomeColors.Violet, active = st.isActive())
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(st.attributes.s("media_title") ?: st.name(), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(st.attributes.s("media_artist") ?: st.display(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.Center) {
            IconButton({ svc("media_previous_track") }, enabled = !editing) { Icon(Lucide.SkipBack, "Previous") }
            IconButton({ svc("media_play_pause") }, enabled = !editing) { Icon(if (playing) Lucide.Pause else Lucide.Play, if (playing) "Pause" else "Play") }
            IconButton({ svc("media_next_track") }, enabled = !editing) { Icon(Lucide.SkipForward, "Next") }
            IconButton({ svc("toggle") }, enabled = !editing) { Icon(Lucide.Power, "Power") }
        }
    }
}

// ---------------------------------------------------------------------- data cards

@Composable
private fun GaugeCard(card: JsonObject, modifier: Modifier) {
    val id = card.s("entity")
    val st = rememberEntity(id) ?: return EntityMissing(id, modifier)
    val min = card.d("min") ?: 0.0
    val max = (card.d("max") ?: 100.0).let { if (it <= min) min + 1 else it }
    val v = st.state.toDoubleOrNull()
    val frac = ((v ?: min) - min) / (max - min)
    val sev = card.obj("severity")
    val color = when {
        v == null -> HomeColors.Slate500
        sev?.d("red")?.let { v >= it } == true -> HomeColors.Coral
        sev?.d("yellow")?.let { v >= it } == true -> HomeColors.Amber
        sev?.d("green")?.let { v >= it } == true -> HomeColors.Mint
        else -> HomeColors.Cyan
    }
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)
    val label = card.s("name") ?: st.name()
    Frame(modifier.semantics { contentDescription = "$label ${st.display()}" }) {
        Box(Modifier.fillMaxWidth().height(110.dp), contentAlignment = Alignment.BottomCenter) {
            Canvas(Modifier.fillMaxWidth().height(110.dp).padding(6.dp)) {
                val stroke = 12.dp.toPx()
                val d = minOf(size.width, size.height * 2) - stroke
                val topLeft = Offset((size.width - d) / 2, stroke / 2)
                drawArc(track, 180f, 180f, false, topLeft, Size(d, d), style = Stroke(stroke, cap = StrokeCap.Round))
                drawArc(color, 180f, (180f * frac.coerceIn(0.0, 1.0)).toFloat(), false, topLeft, Size(d, d), style = Stroke(stroke, cap = StrokeCap.Round))
            }
            Text(v?.let { ltrIsolate(formatNum(it) + (card.s("unit") ?: st.unit()).let { u -> if (u.isEmpty()) "" else " $u" }) } ?: st.state, fontFamily = display, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        }
        Text(label, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 1)
    }
}

@Composable
private fun SensorCard(card: JsonObject, modifier: Modifier) {
    val id = card.s("entity")
    val st = rememberEntity(id) ?: return EntityMissing(id, modifier)
    val actions = LocalCardActions.current
    val color = domainColor(st.domain)
    Frame(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(iconFor(card.s("icon") ?: st.attributes.s("icon"), id, st.attributes.s("device_class")), null, tint = color, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(card.s("name") ?: st.name(), style = MaterialTheme.typography.titleSmall, maxLines = 1, modifier = Modifier.weight(1f))
        }
        Text(st.display(), fontFamily = display, fontSize = 28.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
        if (card.s("graph") != "none") {
            val samples = actions.history(st.entityId)
            if (samples.size >= 2) HistoryChart(samples, color, st.unit(), Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun HistoryGraphCard(card: JsonObject, modifier: Modifier) {
    val actions = LocalCardActions.current
    Frame(modifier) {
        CardTitle(card.s("title") ?: "History", icon = Lucide.ChartLine)
        card.entityRows().take(4).forEach { (id, row) ->
            val st = rememberEntity(id)
            Text(row.s("name") ?: st?.name() ?: id, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            val samples = actions.history(id)
            if (samples.size >= 2) HistoryChart(samples, domainColor(id.substringBefore('.')), st?.unit().orEmpty(), Modifier.fillMaxWidth())
            else Text(st?.display() ?: "—", fontFamily = mono, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun PictureEntityCard(card: JsonObject, modifier: Modifier) {
    val id = card.s("entity")
    val st = rememberEntity(id)
    val actions = LocalCardActions.current
    val device = remember(id) { id?.let(actions::cameraDevice) }
    GlassPanel(modifier.fillMaxWidth(), contentPadding = 0.dp) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)), contentAlignment = Alignment.Center) {
                val feed = device?.let { rememberCameraFeed(it) }
                if (feed != null && !LocalEditing.current) CameraFeedView(feed, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                else Icon(Lucide.Video, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(36.dp))
            }
            if (card.b("show_name") != false || card.b("show_state") != false) Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(card.s("name") ?: st?.name() ?: id ?: "Camera", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f), maxLines = 1)
                if (card.b("show_state") != false) Text(st?.display() ?: "—", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun WeatherCard(card: JsonObject, modifier: Modifier) {
    val id = card.s("entity")
    val st = rememberEntity(id) ?: return EntityMissing(id, modifier)
    val unit = st.attributes.s("temperature_unit") ?: "°"
    Frame(modifier, tint = HomeColors.Amber) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Lucide.CloudSun, null, tint = HomeColors.Amber, modifier = Modifier.size(40.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(card.s("name") ?: st.name(), style = MaterialTheme.typography.titleSmall)
                Text(st.state.replace('-', ' ').replace('_', ' ').replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(st.attrNum("temperature")?.let { ltrIsolate(formatNum(it) + unit) } ?: "—", fontFamily = display, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
        }
        val forecast = st.attributes.arr("forecast")?.mapNotNull { it as? JsonObject }.orEmpty()
        if (card.b("show_forecast") != false && forecast.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(top = 10.dp)) {
            forecast.take(5).forEach { f ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(f.s("datetime")?.let { it.substring(5, minOf(10, it.length)) } ?: "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(f.d("temperature")?.let { formatNum(it) + "°" } ?: "—", fontFamily = mono, style = MaterialTheme.typography.bodySmall)
                }
            }
        } else Text(
            listOfNotNull(st.attrNum("humidity")?.let { ltrIsolate("💧 ${formatNum(it)} %") }, st.attrNum("wind_speed")?.let { ltrIsolate("≋ ${formatNum(it)} ${st.attributes.s("wind_speed_unit").orEmpty()}") }).joinToString("   "),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun CalendarCard(card: JsonObject, modifier: Modifier) = Frame(modifier) {
    CardTitle(card.s("title") ?: "Calendar", icon = Lucide.Calendar)
    val rows = card.entityRows()
    if (rows.isEmpty()) Text("—", color = MaterialTheme.colorScheme.onSurfaceVariant)
    rows.forEach { (id, _) ->
        val st = rememberEntity(id)
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).then(Modifier.semantics { }), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(8.dp)) { drawCircle(if (st?.state == "on") HomeColors.Mint else HomeColors.Slate500) }
            }
            Spacer(Modifier.width(8.dp))
            Column {
                Text(st?.attributes?.s("message") ?: st?.name() ?: id, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                st?.attributes?.s("start_time")?.let { Text(it, style = MaterialTheme.typography.labelSmall, fontFamily = mono, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun MarkdownCard(card: JsonObject, modifier: Modifier) {
    val content = card.s("content").orEmpty()
    val actions = LocalCardActions.current
    val entities = LocalEntities.current
    val templated = content.contains("{{") || content.contains("{%")
    var text by remember(content) { mutableStateOf(if (templated) "" else content) }
    if (templated) LaunchedEffect(content) {
        var render: TemplateRender? = null
        var seen: Map<String, EntityState> = emptyMap()
        // Re-render only when an entity the template reads changed (and on the first pass), not on every state change.
        snapshotFlow { entities.value }.debounce(250).collect { now ->
            val last = render
            val changed = if (last == null) now.keys else (seen.keys + now.keys).filter { seen[it] != now[it] }
            seen = now
            if (last == null || changed.any(last::dependsOn)) {
                text = runCatching { actions.renderTemplateWithListeners(content).also { render = it }.text }
                    .getOrElse { e -> "⚠ ${e.message}" }
            }
        }
    }
    Frame(modifier) {
        card.s("title")?.let { CardTitle(it, Modifier.padding(bottom = 6.dp)) }
        MiniMarkdown(text)
    }
}

/** Headings (#), bullets (- / *), **bold** and *italic*; everything else as plain text. */
@Composable
fun MiniMarkdown(text: String) {
    text.lines().forEach { raw ->
        val line = raw.trimEnd()
        when {
            line.isBlank() -> Spacer(Modifier.height(6.dp))
            line.startsWith("#") -> {
                val level = line.takeWhile { it == '#' }.length
                Text(
                    inline(line.drop(level).trim()), fontFamily = display, fontWeight = FontWeight.SemiBold,
                    fontSize = when (level) { 1 -> 20.sp; 2 -> 17.sp; else -> 15.sp }, modifier = Modifier.padding(vertical = 2.dp),
                )
            }
            line.trimStart().startsWith("- ") || line.trimStart().startsWith("* ") ->
                Text(inline("•  " + line.trimStart().drop(2)), style = MaterialTheme.typography.bodyMedium)
            else -> Text(inline(line), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private fun inline(s: String) = buildAnnotatedString {
    var i = 0
    while (i < s.length) {
        when {
            s.startsWith("**", i) && s.indexOf("**", i + 2) > 0 -> {
                val end = s.indexOf("**", i + 2)
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(s.substring(i + 2, end)) }
                i = end + 2
            }
            s[i] == '*' && s.indexOf('*', i + 1) > i + 1 -> {
                val end = s.indexOf('*', i + 1)
                withStyle(SpanStyle(fontStyle = androidx.compose.ui.text.font.FontStyle.Italic)) { append(s.substring(i + 1, end)) }
                i = end + 1
            }
            else -> { append(s[i]); i++ }
        }
    }
}

@Composable
private fun MapCard(card: JsonObject, modifier: Modifier) = Frame(modifier) {
    CardTitle(card.s("title") ?: "Map", icon = Lucide.MapPin)
    Box(
        Modifier.fillMaxWidth().aspectRatio(2f).padding(top = 8.dp).clip(RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        val grid = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)
        Canvas(Modifier.fillMaxWidth().aspectRatio(2f)) {
            val step = 24.dp.toPx()
            var x = 0f
            while (x < size.width) { drawLine(grid, Offset(x, 0f), Offset(x, size.height)); x += step }
            var y = 0f
            while (y < size.height) { drawLine(grid, Offset(0f, y), Offset(size.width, y)); y += step }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            card.entityRows().take(6).forEach { (id, _) ->
                val st = rememberEntity(id)
                val lat = st?.attrNum("latitude"); val lon = st?.attrNum("longitude")
                Text("${st?.name() ?: id}  ${if (lat != null && lon != null) "${formatNum(lat)}, ${formatNum(lon)}" else st?.display() ?: "—"}", style = MaterialTheme.typography.labelSmall, fontFamily = mono)
            }
        }
    }
}

@Composable
private fun HeadingCard(card: JsonObject, modifier: Modifier) {
    val sub = card.s("heading_style") == "subtitle"
    Row(modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp).semantics { heading() }, verticalAlignment = Alignment.CenterVertically) {
        card.s("icon")?.let { Icon(iconFor(it), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(if (sub) 16.dp else 20.dp)); Spacer(Modifier.width(8.dp)) }
        Text(card.s("heading") ?: card.s("title") ?: "", fontFamily = display, fontWeight = FontWeight.SemiBold, fontSize = if (sub) 14.sp else 18.sp)
    }
}

// ---------------------------------------------------------------------- layout cards

@Composable
private fun ConditionalCard(card: JsonObject, modifier: Modifier, depth: Int) {
    val child = card.obj("card") ?: return UnknownCard(card, modifier)
    val entities = LocalEntities.current
    val conditions = card.arr("conditions")?.mapNotNull { it as? JsonObject }.orEmpty()
    val met by remember(card, entities) { androidx.compose.runtime.derivedStateOf { conditions.all { conditionMet(it, entities.value) } } }
    when {
        met -> LovelaceCard(child, modifier, depth + 1)
        LocalEditing.current -> Column(modifier.alpha(0.45f)) {
            Text(LocalStrings.current.p3.conditionalHidden, style = MaterialTheme.typography.labelSmall)
            LovelaceCard(child, Modifier.fillMaxWidth(), depth + 1)
        }
    }
}

/** HA conditional-card conditions: `state` / `numeric_state` (legacy `entity` + `state` / `state_not` too), `and`, `or`. */
internal fun conditionMet(c: JsonObject, states: Map<String, EntityState>): Boolean {
    fun stateList(k: String): List<String>? = c[k]?.let { e -> if (e is kotlinx.serialization.json.JsonArray) e.mapNotNull { (it as? JsonPrimitive)?.content } else listOfNotNull((e as? JsonPrimitive)?.content) }
    return when (c.s("condition") ?: if (c.containsKey("entity")) "state" else "screen") {
        "state" -> {
            val st = states[c.s("entity") ?: return true]?.state
            val yes = stateList("state"); val no = stateList("state_not")
            (yes == null || st in yes) && (no == null || st !in no)
        }
        "numeric_state" -> {
            val v = states[c.s("entity") ?: return true]?.state?.toDoubleOrNull() ?: return false
            (c.d("above")?.let { v > it } ?: true) && (c.d("below")?.let { v < it } ?: true)
        }
        "and" -> c.arr("conditions")?.all { (it as? JsonObject)?.let { o -> conditionMet(o, states) } ?: true } ?: true
        "or" -> c.arr("conditions")?.any { (it as? JsonObject)?.let { o -> conditionMet(o, states) } ?: false } ?: true
        else -> true
    }
}

@Composable
private fun GridCard(card: JsonObject, modifier: Modifier, depth: Int) {
    val cols = (card.d("columns")?.toInt() ?: 3).coerceIn(1, 6)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        card.s("title")?.let { CardTitle(it) }
        card.cards().chunked(cols).forEach { line ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                line.forEach { LovelaceCard(it, Modifier.weight(1f), depth + 1) }
                repeat(cols - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun UnknownCard(card: JsonObject, modifier: Modifier) = Frame(modifier, tint = HomeColors.Amber) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Lucide.TriangleAlert, null, tint = HomeColors.Amber, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Column {
            Text(LocalStrings.current.p3.unsupportedCard, style = MaterialTheme.typography.titleSmall)
            Text(card.s("type") ?: "?", fontFamily = mono, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Display name of a card type in the current language. */
@Composable
fun cardTypeLabel(type: String?): String = type?.let { LocalStrings.current.p3.cardTypes[it] } ?: type ?: "?"

/** Grid span of [card] in a grid with [columns] columns (HA sections use a 12-column grid). */
fun spanOf(card: JsonObject, columns: Int): Int =
    ((CardSchemas.columnsOf(card) * columns + 11) / 12).coerceIn(1, columns)
