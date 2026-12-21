package com.homecore.smarthome.presence

import com.homecore.smarthome.automation.HomeLocation
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.entity.slugify
import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Great-circle maths and zone membership (HA `zone.in_zone`), shared by the zone trigger, condition and trackers. */
object Geo {
    private const val EARTH_RADIUS_M = 6_371_000.0

    /** Haversine distance in metres. */
    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        fun rad(d: Double) = d * PI / 180.0
        val dLat = rad(lat2 - lat1)
        val dLon = rad(lon2 - lon1)
        val a = sin(dLat / 2).let { it * it } + cos(rad(lat1)) * cos(rad(lat2)) * sin(dLon / 2).let { it * it }
        return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(a)))
    }

    /** The point's accuracy circle touches the zone circle (like HA: `distance - accuracy < radius`). */
    fun inZone(zoneLat: Double, zoneLon: Double, zoneRadius: Double, lat: Double, lon: Double, accuracy: Double = 0.0): Boolean =
        distanceMeters(zoneLat, zoneLon, lat, lon) - max(0.0, accuracy) < zoneRadius

    private fun JsonObject.num(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull

    /**
     * Whether [tracker] (an entity with `latitude` / `longitude`) is inside the `zone.*` entity [zone]; null when it
     * cannot be told (no coordinates anywhere). Entities without coordinates fall back to their state being the zone's name.
     */
    fun contains(zone: EntityState, tracker: EntityState): Boolean? {
        val zl = zone.attributes.num("latitude")
        val zo = zone.attributes.num("longitude")
        val r = zone.attributes.num("radius")
        val lat = tracker.attributes.num("latitude")
        val lon = tracker.attributes.num("longitude")
        if (zl != null && zo != null && r != null && lat != null && lon != null) {
            return inZone(zl, zo, r, lat, lon, tracker.attributes.num("gps_accuracy") ?: 0.0)
        }
        if (tracker.state == States.UNAVAILABLE || tracker.state == States.UNKNOWN) return null
        val name = (zone.attributes["friendly_name"] as? JsonPrimitive)?.content
        return tracker.state == name || (zone.entityId == "zone.home" && tracker.state == "home")
    }
}

@Serializable
data class Zone(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val radius: Double = 100.0,
    val icon: String? = null,
    /** A passive zone only drives triggers and conditions: a tracker is never "in" it as a state. */
    val passive: Boolean = false,
)

@Serializable
data class Person(
    val id: String,
    val name: String,
    /** The HomeCore user this person is (only they, owners and admins see where the person is). */
    val userId: String? = null,
    val deviceTrackers: List<String> = emptyList(),
)

/** The last known fix of a device tracker, persisted so trackers survive a restart. */
@Serializable
data class TrackerRecord(
    val entityId: String,
    val name: String,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val accuracy: Double = 0.0,
    val battery: Int? = null,
    val updatedAt: String? = null,
    /** The HomeCore user who owns the phone (for the location privacy rules). */
    val userId: String? = null,
)

/** Decides whether a location report is processed or dropped (per device, so a chatty phone cannot flood the hub). */
class LocationThrottle(
    private val minIntervalMs: Long = 10_000,
    private val minMoveMeters: Double = 25.0,
) {
    private class Last(val atMs: Long, val lat: Double, val lon: Double)
    private val last = HashMap<String, Last>()

    /** True when the report should be applied. A report within [minIntervalMs] of the last one passes only if it moved at least [minMoveMeters]. */
    fun allow(deviceId: String, lat: Double, lon: Double, nowMs: Long): Boolean {
        val prev = last[deviceId]
        if (prev != null && nowMs - prev.atMs < minIntervalMs) {
            val moved = Geo.distanceMeters(prev.lat, prev.lon, lat, lon)
            // Always keep the throttle window to at least a second, whatever the movement.
            if (moved < minMoveMeters || nowMs - prev.atMs < 1_000) return false
        }
        last[deviceId] = Last(nowMs, lat, lon)
        return true
    }
}

/**
 * Presence: `zone.*` (with `zone.home` from the home location), `device_tracker.*` (fed by [reportLocation], e.g. from the
 * mobile app) and `person.*` (their state follows their trackers). Zones, persons and the last fix of each tracker persist
 * through [store]. Call [start] once to publish the entities and keep them up to date.
 */
class PresenceSystem(
    private val runtime: EntityRuntime,
    store: KeyValueStore?,
    private val location: StateFlow<HomeLocation>,
    private val homeName: () -> String = { "Home" },
) {
    private val docs = Docs(store)
    private val lock = com.homecore.smarthome.platform.PlatformLock()
    private var zones: List<Zone> = docs.zones()
    private var homeRadius: Double = docs.homeRadius()
    private var persons: List<Person> = docs.persons()
    private var trackers: Map<String, TrackerRecord> = docs.trackers().associateBy { it.entityId }
    private var started = false

    // ------------------------------------------------------------------ zones

    /** `zone.home` (when the home location is known) followed by the user's zones. */
    fun allZones(): List<Zone> = homeZone().let { h -> if (h == null) zones else listOf(h) + zones }

    private fun homeZone(): Zone? {
        val l = location.value
        return if (l.hasCoordinates) Zone("home", homeName(), l.latitude!!, l.longitude!!, homeRadius, "mdi:home") else null
    }

    fun upsertZone(zone: Zone): Zone {
        require(zone.latitude in -90.0..90.0 && zone.longitude in -180.0..180.0) { "Invalid coordinates" }
        require(zone.radius in 1.0..100_000.0) { "radius must be between 1 and 100000 metres" }
        require(zone.name.isNotBlank() && zone.name.length <= 64) { "name is required" }
        require(Regex("[a-z0-9_]{1,40}").matches(zone.id)) { "Invalid zone id" }
        lock.locked {
            if (zone.id == "home") { homeRadius = zone.radius; docs.saveHomeRadius(homeRadius) } else {
                zones = zones.filter { it.id != zone.id } + zone
                docs.saveZones(zones)
            }
        }
        publishAll()
        return zone
    }

    /** `zone.home` cannot be removed (move it by changing the home location). */
    fun removeZone(id: String): Boolean {
        require(id != "home") { "zone.home cannot be deleted" }
        val removed = lock.locked {
            val had = zones.any { it.id == id }
            zones = zones.filter { it.id != id }
            if (had) docs.saveZones(zones)
            had
        }
        if (removed) { runtime.states.remove("zone.$id"); publishAll() }
        return removed
    }

    /** The innermost zone containing the point: the nearest centre among the non-passive zones that contain it. */
    fun zoneAt(lat: Double, lon: Double, accuracy: Double = 0.0): Zone? =
        allZones().filter { !it.passive && Geo.inZone(it.latitude, it.longitude, it.radius, lat, lon, accuracy) }
            .minWithOrNull(compareBy<Zone>({ Geo.distanceMeters(it.latitude, it.longitude, lat, lon) }, { it.radius }))

    // ------------------------------------------------------------------ persons

    fun persons(): List<Person> = persons

    fun person(id: String): Person? = persons.firstOrNull { it.id == id }

    fun upsertPerson(person: Person): Person {
        require(Regex("[a-z0-9_]{1,40}").matches(person.id)) { "Invalid person id" }
        require(person.name.isNotBlank() && person.name.length <= 64) { "name is required" }
        require(person.deviceTrackers.size <= 20 && person.deviceTrackers.all { it.startsWith("device_tracker.") && com.homecore.smarthome.entity.StateMachine.isValidEntityId(it) }) { "device_trackers must be device_tracker.* entities" }
        lock.locked {
            persons = persons.filter { it.id != person.id } + person
            docs.savePersons(persons)
        }
        publishPersons()
        return person
    }

    fun removePerson(id: String): Boolean {
        val removed = lock.locked {
            val had = persons.any { it.id == id }
            persons = persons.filter { it.id != id }
            if (had) docs.savePersons(persons)
            had
        }
        if (removed) { runtime.states.remove("person.$id"); publishAll() }
        return removed
    }

    /** Entity ids (`person.*` and their trackers, trackers of [userId]'s phones) the user may see the location of. */
    fun entitiesOwnedBy(userId: String): Set<String> {
        val out = HashSet<String>()
        persons.filter { it.userId == userId }.forEach { p -> out += "person.${p.id}"; out += p.deviceTrackers }
        trackers.values.filter { it.userId == userId }.forEach { out += it.entityId }
        return out
    }

    // ------------------------------------------------------------------ trackers

    fun trackerRecords(): List<TrackerRecord> = trackers.values.toList()

    /**
     * Registers (or renames) the tracker `device_tracker.<slug(name)>` for a phone; returns its entity id. A new tracker
     * with that name gets a numeric suffix, unless [existing] (the phone's previous tracker) is given.
     */
    fun registerTracker(name: String, userId: String?, existing: String? = null): String {
        val id = lock.locked {
            if (existing != null && trackers.containsKey(existing)) return@locked existing
            val base = "device_tracker." + slugify(name).ifEmpty { "phone" }
            var id = base
            var n = 2
            while (trackers.containsKey(id)) id = "${base}_${n++}"
            trackers = trackers + (id to TrackerRecord(id, name, userId = userId))
            docs.saveTrackers(trackers.values.toList())
            id
        }
        publishTracker(id)
        return id
    }

    /**
     * Applies a location report: the tracker's state becomes the zone it is in (`home`, a zone's name) or `not_home`.
     * Returns the new state. Unknown trackers are rejected.
     */
    fun reportLocation(trackerId: String, lat: Double, lon: Double, accuracy: Double = 0.0, battery: Int? = null, at: Instant? = null, context: Context = Context()): EntityState {
        require(lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) { "Invalid coordinates" }
        require(accuracy.isFinite()) { "Invalid accuracy" }
        val rec = lock.locked {
            val cur = trackers[trackerId] ?: throw IllegalArgumentException("Unknown tracker")
            val next = cur.copy(latitude = lat, longitude = lon, accuracy = accuracy.coerceIn(0.0, 100_000.0), battery = battery?.coerceIn(0, 100) ?: cur.battery, updatedAt = (at ?: runtime.time.now()).toString())
            // Persist first: if the write fails the in-memory fix stays as it was.
            val updated = trackers + (trackerId to next)
            docs.saveTrackers(updated.values.toList())
            trackers = updated
            next
        }
        return publishTracker(trackerId, rec, context)
    }

    private fun publishTracker(id: String, rec: TrackerRecord? = trackers[id], context: Context = Context()): EntityState {
        rec ?: throw IllegalArgumentException("Unknown tracker")
        val lat = rec.latitude
        val lon = rec.longitude
        val state = if (lat == null || lon == null) States.UNKNOWN else {
            val z = zoneAt(lat, lon, rec.accuracy)
            when {
                z == null -> "not_home"
                z.id == "home" -> "home"
                else -> z.name
            }
        }
        val attrs = buildJsonObject {
            put("friendly_name", rec.name)
            put("source_type", "gps")
            if (lat != null && lon != null) { put("latitude", lat); put("longitude", lon); put("gps_accuracy", rec.accuracy) }
            rec.battery?.let { put("battery_level", it) }
            rec.userId?.let { put("user_id", it) }
            put("icon", "mdi:cellphone")
        }
        return runtime.states.set(id, state, attrs, context = context)
    }

    // ------------------------------------------------------------------ publishing

    /** Publishes every zone, tracker and person, then keeps them current (location changes, tracker changes). */
    fun start(scope: CoroutineScope) {
        if (started) return
        started = true
        publishAll()
        // A new home location moves zone.home and may change where trackers are.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { location.drop(1).collect { publishAll() } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runtime.states.changes.collect { ch ->
                val domain = ch.entityId.substringBefore('.')
                if (domain == "device_tracker" && persons.any { ch.entityId in it.deviceTrackers }) publishPersons()
                else if (domain == "person") publishZoneCounts()
            }
        }
    }

    private fun publishAll() {
        val zs = allZones()
        val counts = zoneCounts()
        for (z in zs) publishZone(z, counts[z.id].orEmpty())
        // The home zone vanished (location unset): drop its entity.
        if (zs.none { it.id == "home" }) runtime.states.remove("zone.home")
        trackers.keys.forEach { publishTracker(it) }
        publishPersons()
    }

    private fun zoneCounts(): Map<String, List<String>> {
        val out = HashMap<String, MutableList<String>>()
        for (p in persons) {
            val st = runtime.states["person.${p.id}"] ?: continue
            val z = allZones().firstOrNull { (if (it.id == "home") "home" else it.name) == st.state } ?: continue
            out.getOrPut(z.id) { mutableListOf() } += "person.${p.id}"
        }
        return out
    }

    private fun publishZoneCounts() {
        val counts = zoneCounts()
        allZones().forEach { publishZone(it, counts[it.id].orEmpty()) }
    }

    private fun publishZone(z: Zone, personsHere: List<String>) {
        runtime.states.set("zone.${z.id}", personsHere.size.toString(), buildJsonObject {
            put("friendly_name", z.name)
            put("latitude", z.latitude)
            put("longitude", z.longitude)
            put("radius", z.radius)
            put("passive", z.passive)
            put("editable", true)
            put("icon", z.icon ?: "mdi:map-marker")
            put("persons", JsonArray(personsHere.map(::JsonPrimitive)))
        })
    }

    private fun publishPersons() {
        for (p in persons) runtime.states.set("person.${p.id}", personState(p).first, personState(p).second)
        publishZoneCounts()
    }

    /** State and attributes of [p] from its trackers: a stationary tracker at home wins, else the latest-updated one. */
    internal fun personState(p: Person): Pair<String, JsonObject> {
        val ts = p.deviceTrackers.mapNotNull { runtime.states[it] }
        fun src(t: EntityState) = (t.attributes["source_type"] as? JsonPrimitive)?.content
        val usable = ts.filter { it.state != States.UNAVAILABLE && it.state != States.UNKNOWN }
        val stationaryHome = usable.firstOrNull { src(it) in STATIONARY && it.state == "home" }
        val chosen = stationaryHome ?: usable.maxByOrNull { it.lastUpdated }
        val state = chosen?.state ?: States.UNKNOWN
        val gps = (if (chosen != null && chosen.attributes["latitude"] != null) chosen else usable.filter { it.attributes["latitude"] != null }.maxByOrNull { it.lastUpdated })
        val attrs = buildJsonObject {
            put("friendly_name", p.name)
            put("id", p.id)
            p.userId?.let { put("user_id", it) }
            put("device_trackers", JsonArray(p.deviceTrackers.map(::JsonPrimitive)))
            chosen?.let { put("source", it.entityId) }
            if (gps != null && state != "home") {
                // At home the exact fix adds nothing; away, it is what the map card draws.
                gps.attributes["latitude"]?.let { put("latitude", it) }
                gps.attributes["longitude"]?.let { put("longitude", it) }
                gps.attributes["gps_accuracy"]?.let { put("gps_accuracy", it) }
            } else if (gps != null) {
                gps.attributes["latitude"]?.let { put("latitude", it) }
                gps.attributes["longitude"]?.let { put("longitude", it) }
            }
            put("icon", "mdi:account")
            put("editable", true)
        }
        return state to attrs
    }

    // ------------------------------------------------------------------ persistence

    private class Docs(private val store: KeyValueStore?) {
        @Serializable private data class ZonesDoc(val version: Int = 1, val zones: List<Zone> = emptyList(), val homeRadius: Double = 100.0)
        @Serializable private data class PersonsDoc(val version: Int = 1, val persons: List<Person> = emptyList())
        @Serializable private data class TrackersDoc(val version: Int = 1, val trackers: List<TrackerRecord> = emptyList())

        private fun <T> read(key: String, serializer: kotlinx.serialization.KSerializer<T>): T? =
            store?.read(key)?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }

        private fun zonesDoc() = read(KEY_ZONES, ZonesDoc.serializer()) ?: ZonesDoc()
        fun zones() = zonesDoc().zones
        fun homeRadius() = zonesDoc().homeRadius
        fun saveZones(z: List<Zone>) { store?.write(KEY_ZONES, json.encodeToString(ZonesDoc.serializer(), zonesDoc().copy(zones = z))) }
        fun saveHomeRadius(r: Double) { store?.write(KEY_ZONES, json.encodeToString(ZonesDoc.serializer(), zonesDoc().copy(homeRadius = r))) }
        fun persons() = read(KEY_PERSONS, PersonsDoc.serializer())?.persons.orEmpty()
        fun savePersons(p: List<Person>) { store?.write(KEY_PERSONS, json.encodeToString(PersonsDoc.serializer(), PersonsDoc(persons = p))) }
        fun trackers() = read(KEY_TRACKERS, TrackersDoc.serializer())?.trackers.orEmpty()
        fun saveTrackers(t: List<TrackerRecord>) { store?.write(KEY_TRACKERS, json.encodeToString(TrackersDoc.serializer(), TrackersDoc(trackers = t))) }
    }

    companion object {
        const val KEY_ZONES = "core.zones"
        const val KEY_PERSONS = "core.persons"
        const val KEY_TRACKERS = "core.device_trackers"
        private val STATIONARY = setOf("router", "bluetooth", "bluetooth_le")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

/** JSON view of a zone for the WebSocket API and the app. */
fun Zone.toJson(): JsonObject = buildJsonObject {
    put("id", id); put("name", name); put("latitude", latitude); put("longitude", longitude); put("radius", radius)
    put("passive", passive); put("icon", icon)
}

fun Person.toJson(): JsonObject = buildJsonObject {
    put("id", id); put("name", name); put("user_id", userId)
    put("device_trackers", JsonArray(deviceTrackers.map(::JsonPrimitive)))
}

internal fun JsonElement?.asDouble(): Double? = (this as? JsonPrimitive)?.doubleOrNull
