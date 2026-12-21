package com.homecore.smarthome.system

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/** A point on the map in "world pixels" at some zoom: 256 px tiles, x to the east, y to the south (Web Mercator, as OpenStreetMap). */
data class WorldPoint(val x: Double, val y: Double)

data class TileId(val z: Int, val x: Int, val y: Int) {
    /** Standard `z/x/y` slippy-map path, e.g. `12/2200/1343`. */
    val path: String get() = "$z/$x/$y"
}

data class MapPoint(val lat: Double, val lon: Double)

/** Slippy-map maths, kept free of UI so it is testable. */
object MapMath {
    const val TILE = 256
    const val MAX_LAT = 85.05112878

    fun worldSize(zoom: Int): Double = TILE * 2.0.pow(zoom)

    fun project(lat: Double, lon: Double, zoom: Int): WorldPoint {
        val l = lat.coerceIn(-MAX_LAT, MAX_LAT)
        val size = worldSize(zoom)
        val x = (lon + 180.0) / 360.0 * size
        val rad = l * PI / 180.0
        val y = (1.0 - ln(tan(rad) + 1.0 / cos(rad)) / PI) / 2.0 * size
        return WorldPoint(x, y)
    }

    fun unproject(x: Double, y: Double, zoom: Int): MapPoint {
        val size = worldSize(zoom)
        val lon = x / size * 360.0 - 180.0
        val n = PI - 2.0 * PI * y / size
        val lat = atan(sinh(n)) * 180.0 / PI
        return MapPoint(lat, lon)
    }

    /** The tiles that cover the viewport of [width] x [height] px centred on [center] at [zoom] (x wraps around the date line). */
    fun tilesFor(center: MapPoint, zoom: Int, width: Double, height: Double): List<TileId> {
        val c = project(center.lat, center.lon, zoom)
        val n = 1 shl zoom
        val x0 = floor((c.x - width / 2) / TILE).toInt()
        val x1 = floor((c.x + width / 2) / TILE).toInt()
        val y0 = max(0, floor((c.y - height / 2) / TILE).toInt())
        val y1 = min(n - 1, floor((c.y + height / 2) / TILE).toInt())
        return buildList {
            for (ty in y0..y1) for (tx in x0..x1) add(TileId(zoom, ((tx % n) + n) % n, ty))
        }
    }

    /** The highest zoom (at most [maxZoom]) at which all [points] fit into [width] x [height] px with [padding] px around them. */
    fun fitZoom(points: List<MapPoint>, width: Double, height: Double, padding: Double = 32.0, maxZoom: Int = 17, minZoom: Int = 2): Int {
        if (points.size < 2) return min(maxZoom, 15)
        for (z in maxZoom downTo minZoom) {
            val ps = points.map { project(it.lat, it.lon, z) }
            val w = ps.maxOf { it.x } - ps.minOf { it.x }
            val h = ps.maxOf { it.y } - ps.minOf { it.y }
            if (w <= width - 2 * padding && h <= height - 2 * padding) return z
        }
        return minZoom
    }

    fun centerOf(points: List<MapPoint>): MapPoint {
        if (points.isEmpty()) return MapPoint(0.0, 0.0)
        val ps = points.map { project(it.lat, it.lon, 10) }
        return unproject((ps.minOf { it.x } + ps.maxOf { it.x }) / 2, (ps.minOf { it.y } + ps.maxOf { it.y }) / 2, 10)
    }

    /** Metres per pixel at [lat] and [zoom] (to draw a zone's radius). */
    fun metersPerPixel(lat: Double, zoom: Int): Double = 156543.03392 * cos(lat * PI / 180.0) / 2.0.pow(zoom)

    const val ATTRIBUTION = "© OpenStreetMap contributors"
    const val TILE_URL = "https://tile.openstreetmap.org/%z/%x/%y.png"
    fun tileUrl(t: TileId): String = TILE_URL.replace("%z", t.z.toString()).replace("%x", t.x.toString()).replace("%y", t.y.toString())
}

/**
 * A small least-recently-used cache (tiles, decoded images). Not thread-safe: use it from one coroutine context (the UI) or guard it.
 */
class LruCache<K, V>(private val capacity: Int) {
    private val map = LinkedHashMap<K, V>()
    val size: Int get() = map.size
    operator fun get(key: K): V? = map.remove(key)?.also { map[key] = it }
    operator fun set(key: K, value: V) {
        map.remove(key)
        map[key] = value
        while (map.size > capacity) map.remove(map.keys.first())
    }
    fun containsKey(key: K) = map.containsKey(key)
    fun clear() = map.clear()
}
