package com.homecore.smarthome.ui.system

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.system.LruCache
import com.homecore.smarthome.system.MapMath
import com.homecore.smarthome.system.MapPoint
import com.homecore.smarthome.system.TileId
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.decodeToImageBitmap

/** What the map shows: a person or phone, or a zone circle. */
data class MapMarker(val id: String, val label: String, val lat: Double, val lon: Double, val kind: Kind, val radiusM: Double = 0.0) {
    enum class Kind { PERSON, TRACKER, ZONE, HOME }
}

/**
 * OpenStreetMap tiles with a memory cache. Tiles are requested with a plain client (never one that carries the hub's
 * access token) and with a User-Agent that names the app, as the OSM tile policy asks. A failed tile is not retried for
 * [RETRY_AFTER_MS]. Nothing is requested until the user agreed to load tiles (see [mapTilesAllowed]).
 */
@OptIn(org.jetbrains.compose.resources.ExperimentalResourceApi::class)
class TileSource(private val client: HttpClient, private val now: () -> Long = { com.homecore.smarthome.platform.currentTimeMillis() }) {
    private val cache = LruCache<TileId, ImageBitmap>(300)
    private val failed = HashMap<TileId, Long>()
    private val gate = Semaphore(4)

    fun cached(id: TileId): ImageBitmap? = cache[id]

    suspend fun load(id: TileId): ImageBitmap? {
        cache[id]?.let { return it }
        failed[id]?.let { if (now() - it < RETRY_AFTER_MS) return null }
        return gate.withPermit {
            cache[id]?.let { return@withPermit it }
            val bitmap = runCatching {
                val response = client.get(MapMath.tileUrl(id)) { header("User-Agent", "HomeCore/1.0 (self-hosted home automation)") }
                if (!response.status.isSuccess()) null else response.bodyAsBytes().let { bytes -> withContext(Dispatchers.Default) { bytes.decodeToImageBitmap() } }
            }.getOrNull()
            if (bitmap != null) { cache[id] = bitmap; failed.remove(id) } else failed[id] = now()
            bitmap
        }
    }

    companion object { const val RETRY_AFTER_MS = 30_000L }
}

private const val CONSENT_KEY = "app.map_tiles_allowed"

fun mapTilesAllowed(c: AppContainer?): Boolean = c?.preferences?.readBlob(CONSENT_KEY) == "1"

/**
 * A map of [markers]. Loading tiles tells the tile server (OpenStreetMap) which area you look at, so it only happens after
 * the user allows it once; before that a placeholder with the markers' coordinates is drawn. The attribution is always shown.
 */
@Composable
fun MapView(markers: List<MapMarker>, container: AppContainer?, modifier: Modifier = Modifier, height: androidx.compose.ui.unit.Dp = 260.dp, previewAllowed: Boolean = false) {
    val t = LocalStrings.current.p4
    var allowed by remember { mutableStateOf(previewAllowed || mapTilesAllowed(container)) }
    val points = remember(markers) { markers.map { MapPoint(it.lat, it.lon) } }
    var zoom by remember(points) { mutableStateOf<Int?>(null) }
    var center by remember(points) { mutableStateOf<MapPoint?>(null) }
    val density = LocalDensity.current.density
    val tiles = remember(container) { container?.tiles }
    val bitmaps = remember { mutableStateMapOf<TileId, ImageBitmap>() }
    val measurer = rememberTextMeasurer()
    val scheme = MaterialTheme.colorScheme
    var size by remember { mutableStateOf(IntSize.Zero) }

    Box(modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(12.dp)).background(scheme.surfaceVariant.copy(alpha = 0.4f)).onSizeChanged { size = it }) {
        val wDp = size.width / density.toDouble()
        val hDp = size.height / density.toDouble()
        val z = zoom ?: if (size.width > 0) MapMath.fitZoom(points, wDp, hDp) else 14
        val c = center ?: MapMath.centerOf(points)
        val visible = remember(c, z, size) { if (size.width > 0 && allowed) MapMath.tilesFor(c, z, wDp, hDp) else emptyList() }
        LaunchedEffect(visible, tiles) {
            if (tiles == null) return@LaunchedEffect
            visible.forEach { id -> if (id !in bitmaps) tiles.load(id)?.let { bitmaps[id] = it } }
        }
        Canvas(
            Modifier.fillMaxSize().pointerInput(z, c) {
                detectDragGestures { change, drag ->
                    change.consume()
                    val w = MapMath.project(c.lat, c.lon, z)
                    center = MapMath.unproject(w.x - drag.x / density, w.y - drag.y / density, z)
                    zoom = z
                }
            },
        ) {
            val origin = MapMath.project(c.lat, c.lon, z)
            val left = origin.x - wDp / 2; val top = origin.y - hDp / 2
            visible.forEach { id ->
                bitmaps[id]?.let { img ->
                    drawImage(img, dstOffset = IntOffset(((id.x * 256.0 - left) * density).toInt(), ((id.y * 256.0 - top) * density).toInt()), dstSize = IntSize((256 * density).toInt() + 1, (256 * density).toInt() + 1))
                }
            }
            if (visible.isEmpty() || bitmaps.isEmpty()) {
                val grid = scheme.onSurface.copy(alpha = 0.07f)
                var x = 0f
                while (x < this.size.width) { drawLine(grid, Offset(x, 0f), Offset(x, this.size.height)); x += 24.dp.toPx() }
                var y = 0f
                while (y < this.size.height) { drawLine(grid, Offset(0f, y), Offset(this.size.width, y)); y += 24.dp.toPx() }
            }
            markers.forEach { m ->
                val p = MapMath.project(m.lat, m.lon, z)
                val at = Offset(((p.x - left) * density).toFloat(), ((p.y - top) * density).toFloat())
                val color = when (m.kind) { MapMarker.Kind.ZONE -> HomeColors.Cyan; MapMarker.Kind.HOME -> HomeColors.Mint; MapMarker.Kind.PERSON -> HomeColors.Amber; MapMarker.Kind.TRACKER -> HomeColors.Coral }
                if (m.radiusM > 0) {
                    val r = (m.radiusM / MapMath.metersPerPixel(m.lat, z) * density).toFloat()
                    drawCircle(color.copy(alpha = 0.14f), r, at)
                    drawCircle(color.copy(alpha = 0.7f), r, at, style = Stroke(1.5f * density))
                }
                if (m.kind != MapMarker.Kind.ZONE) {
                    drawCircle(Color.White, 8f * density, at)
                    drawCircle(color, 6f * density, at)
                }
                label(measurer, m.label, at + Offset(10f * density, -8f * density), scheme.onSurface)
            }
        }
        if (!allowed) Column(Modifier.align(Alignment.Center).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(t["map_consent"], style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            PillButton(t["load_map"], { container?.preferences?.writeBlob(CONSENT_KEY, "1"); allowed = true }, icon = Lucide.MapPin, style = PillStyle.Outline, modifier = Modifier.padding(top = 8.dp))
        }
        if (allowed) Row(Modifier.align(Alignment.TopEnd).padding(6.dp)) {
            PillButton("+", { zoom = (z + 1).coerceAtMost(18); center = c }, style = PillStyle.Outline)
            PillButton("−", { zoom = (z - 1).coerceAtLeast(2); center = c }, style = PillStyle.Outline, modifier = Modifier.padding(start = 4.dp))
        }
        Text(MapMath.ATTRIBUTION, fontSize = 10.sp, color = scheme.onSurfaceVariant, modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp))
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.label(measurer: TextMeasurer, text: String, at: Offset, color: Color) {
    val layout = measurer.measure(text, androidx.compose.ui.text.TextStyle(fontSize = 11.sp, color = color))
    drawText(layout, topLeft = at)
}

/** Dashboard card `map`: the persons, phones and zones (of the card's `entities`, or all of them) on the map. */
@Composable
fun MapCardView(card: kotlinx.serialization.json.JsonObject, modifier: Modifier = Modifier) {
    val t = LocalStrings.current.p4
    val c = com.homecore.smarthome.ui.LocalAppContainer.current
    val entities = com.homecore.smarthome.ui.dashboard.LocalEntities.current.value
    val wanted = (card["entities"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content ?: (it as? kotlinx.serialization.json.JsonObject)?.get("entity")?.let { e -> (e as? kotlinx.serialization.json.JsonPrimitive)?.content } }?.toSet()
    val markers = remember(entities, wanted) {
        presenceMarkers(entities).filter { wanted.isNullOrEmpty() && it.kind != MapMarker.Kind.TRACKER || (wanted != null && it.id in wanted) || (it.kind == MapMarker.Kind.HOME) }
    }
    com.homecore.smarthome.ui.components.GlassPanel(modifier.fillMaxWidth()) {
        Column {
            com.homecore.smarthome.ui.components.CardTitle((card["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: t["map"], icon = Lucide.MapPin)
            Box(Modifier.padding(top = 8.dp)) {
                if (markers.isEmpty()) Text(t["no_locations"], style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) else MapView(markers, c)
            }
        }
    }
}
