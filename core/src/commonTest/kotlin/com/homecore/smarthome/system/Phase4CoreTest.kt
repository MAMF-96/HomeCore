package com.homecore.smarthome.system

import com.homecore.smarthome.automation.AutomationHarness
import com.homecore.smarthome.automation.HomeLocation
import com.homecore.smarthome.energy.EnergyBucket
import com.homecore.smarthome.energy.EnergyCalc
import com.homecore.smarthome.energy.EnergyPrefs
import com.homecore.smarthome.energy.GridSource
import com.homecore.smarthome.energy.Tariff
import com.homecore.smarthome.energy.TariffBand
import com.homecore.smarthome.entity.DeviceEntry
import com.homecore.smarthome.entity.EntityEntry
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.notify.NotifyMessage
import com.homecore.smarthome.notify.notificationActions
import com.homecore.smarthome.presence.Geo
import com.homecore.smarthome.presence.LocationThrottle
import com.homecore.smarthome.presence.Person
import com.homecore.smarthome.presence.Zone
import com.homecore.smarthome.statistics.Sample
import com.homecore.smarthome.statistics.StateClass
import com.homecore.smarthome.statistics.StatisticsCompiler
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class Phase4CoreTest {
    // ------------------------------------------------------------------ geo

    @Test
    fun haversineMatchesKnownDistance() {
        // Amsterdam Centraal to Utrecht Centraal is about 34.5 km.
        val d = Geo.distanceMeters(52.3791, 4.9003, 52.0894, 5.1101)
        assertTrue(d in 33_000.0..36_000.0, "distance was $d")
        assertEquals(0.0, Geo.distanceMeters(1.0, 2.0, 1.0, 2.0), 1e-6)
    }

    // ------------------------------------------------------------------ zones, trackers, persons

    private fun homeAt(h: AutomationHarness, lat: Double, lon: Double, accuracy: Double = 5.0) =
        h.system.presence.reportLocation("device_tracker.phone", lat, lon, accuracy)

    @Test
    fun trackerStateFollowsZonesAndPersonFollowsTracker() = runTest {
        val h = AutomationHarness(this)
        h.start()
        val p = h.system.presence
        assertEquals("device_tracker.phone", p.registerTracker("Phone", userId = "u1"))
        p.upsertPerson(Person("alex", "Alex", "u1", listOf("device_tracker.phone")))
        p.upsertZone(Zone("work", "Work", 52.40, 4.95, 150.0))
        h.advance(1.minutes)
        assertEquals("unknown", h.state("person.alex"))
        homeAt(h, 52.37, 4.89)
        h.advance(1.minutes)
        assertEquals("home", h.state("device_tracker.phone"))
        assertEquals("home", h.state("person.alex"))
        assertEquals("1", h.state("zone.home"))
        homeAt(h, 52.4001, 4.9501)
        h.advance(1.minutes)
        assertEquals("Work", h.state("person.alex"))
        assertEquals("1", h.state("zone.work"))
        assertEquals("0", h.state("zone.home"))
        homeAt(h, 52.5, 5.5)
        h.advance(1.minutes)
        assertEquals("not_home", h.state("person.alex"))
        // The person carries the coordinates of the fix while away.
        assertEquals("52.5", h.attr("person.alex", "latitude"))
        assertEquals(setOf("person.alex", "device_tracker.phone"), p.entitiesOwnedBy("u1"))
    }

    @Test
    fun stationaryTrackerAtHomeBeatsNewerGps() = runTest {
        val h = AutomationHarness(this)
        h.start()
        val p = h.system.presence
        p.registerTracker("Phone", "u1")
        p.upsertPerson(Person("alex", "Alex", null, listOf("device_tracker.phone", "device_tracker.router")))
        h.set("device_tracker.router", "home", buildJsonObject { put("source_type", "router") })
        homeAt(h, 52.5, 5.5)
        h.advance(1.minutes)
        assertEquals("home", h.state("person.alex"))
        h.set("device_tracker.router", "not_home", buildJsonObject { put("source_type", "router") })
        h.advance(1.minutes)
        assertEquals("not_home", h.state("person.alex"))
    }

    @Test
    fun zoneCrudValidatesAndHomeIsProtected() = runTest {
        val h = AutomationHarness(this)
        h.start()
        val p = h.system.presence
        assertFailsWith<IllegalArgumentException> { p.upsertZone(Zone("x", "X", 95.0, 0.0)) }
        assertFailsWith<IllegalArgumentException> { p.upsertZone(Zone("x", "X", 10.0, 0.0, radius = 0.0)) }
        assertFailsWith<IllegalArgumentException> { p.removeZone("home") }
        p.upsertZone(Zone("gym", "Gym", 52.0, 4.0))
        assertNotNull(h.runtime.states["zone.gym"])
        assertTrue(p.removeZone("gym"))
        assertNull(h.runtime.states["zone.gym"])
        // zone.home comes from the configured location, with its radius.
        assertEquals("52.37", h.attr("zone.home", "latitude"))
    }

    @Test
    fun presenceSurvivesRestart() = runTest {
        val store = InMemoryKeyValueStore()
        val first = AutomationHarness(this, store)
        first.start()
        first.system.presence.registerTracker("Phone", "u1")
        first.system.presence.upsertPerson(Person("sam", "Sam", "u1", listOf("device_tracker.phone")))
        first.system.presence.upsertZone(Zone("school", "School", 52.1, 4.1, 80.0))
        homeAt(first, 52.37, 4.89)
        val second = AutomationHarness(this, store)
        second.start()
        assertEquals("home", second.state("device_tracker.phone"))
        assertEquals("home", second.state("person.sam"))
        assertEquals("80.0", second.attr("zone.school", "radius"))
    }

    @Test
    fun zoneTriggerEnterAndLeaveOnVirtualTime() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.system.presence.registerTracker("Phone", null)
        homeAt(h, 52.5, 5.5)
        h.advance(1.minutes)
        h.automation("""
            triggers:
              - trigger: zone
                entity_id: device_tracker.phone
                zone: zone.home
                event: enter
            actions:
              - action: test.record
                data: {tag: "enter-{{ trigger.zone.attributes.friendly_name }}"}
        """.trimIndent(), "enter")
        h.automation("""
            triggers:
              - trigger: zone
                entity_id: device_tracker.phone
                zone: zone.home
                event: leave
            actions:
              - action: test.record
                data: {tag: "leave"}
        """.trimIndent(), "leave")
        // Already outside: nothing fires. Entering fires once, a second fix inside does not.
        homeAt(h, 52.37, 4.89)
        h.advance(5.minutes)
        homeAt(h, 52.3701, 4.8901)
        h.advance(5.minutes)
        assertEquals(listOf("enter-Home"), h.recorded())
        homeAt(h, 52.5, 5.5)
        h.advance(1.minutes)
        assertEquals(listOf("enter-Home", "leave"), h.recorded())
    }

    @Test
    fun zoneConditionAndPersonStateCondition() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.system.presence.registerTracker("Phone", null)
        homeAt(h, 52.37, 4.89)
        h.automation("""
            triggers:
              - trigger: state
                entity_id: input_boolean.go
                to: "on"
            conditions:
              - condition: zone
                entity_id: device_tracker.phone
                zone: zone.home
            actions:
              - action: test.record
                data: {tag: "home"}
        """.trimIndent())
        h.set("input_boolean.go", "on")
        assertEquals(listOf("home"), h.recorded())
        homeAt(h, 52.5, 5.5)
        h.set("input_boolean.go", "off")
        h.set("input_boolean.go", "on")
        assertEquals(listOf("home"), h.recorded())
    }

    @Test
    fun locationThrottleDropsChattyReports() {
        val t = LocationThrottle(minIntervalMs = 10_000, minMoveMeters = 25.0)
        assertTrue(t.allow("a", 52.0, 4.0, 0))
        assertFalse(t.allow("a", 52.0, 4.0, 500), "same place within a second")
        assertFalse(t.allow("a", 52.0, 4.0, 5_000), "same place within the interval")
        assertTrue(t.allow("a", 52.001, 4.0, 5_000), "moved 111 m")
        assertTrue(t.allow("a", 52.001, 4.0, 20_000), "interval over")
        assertTrue(t.allow("b", 52.0, 4.0, 20_001), "other device")
    }

    // ------------------------------------------------------------------ registries

    @Test
    fun registryUpdatesPersistAndAreAdminOnly() {
        val store = InMemoryKeyValueStore()
        val rt = EntityRuntime(store)
        rt.registries.upsertDevice(DeviceEntry("d1", "i", "Lamp"))
        rt.registries.getOrCreateEntity("light", "i", "u1", "lamp")
        rt.states.set("light.lamp", "on")
        val api = SystemApi(rt, null)
        val admin = Caller(isAdmin = true)
        val user = Caller(isAdmin = false)
        fun obj(vararg p: Pair<String, Any?>) = buildJsonObject { p.forEach { (k, v) -> when (v) { null -> put(k, JsonNull); is String -> put(k, v); is Int -> put(k, v); is List<*> -> put(k, kotlinx.serialization.json.JsonArray(v.map { JsonPrimitive(it as String) })) } } }

        val err = assertFailsWith<SystemApiException> { api.handle("config/area_registry/create", obj("name" to "Kitchen"), user) }
        assertEquals("unauthorized", err.code)
        assertEquals(0, rt.registries.areas.value.size)

        api.handle("config/floor_registry/create", obj("name" to "Ground", "level" to 0), admin)
        api.handle("config/area_registry/create", obj("name" to "Kitchen", "floor_id" to "ground"), admin)
        api.handle("config/label_registry/create", obj("name" to "Night"), admin)
        api.handle("config/device_registry/update", obj("device_id" to "d1", "name_by_user" to "Reading lamp", "area_id" to "kitchen", "labels" to listOf("night")), admin)
        api.handle("config/entity_registry/update", obj("entity_id" to "light.lamp", "name" to "Lamp", "icon" to "mdi:lamp", "hidden_by" to "user", "new_entity_id" to "light.reading"), admin)

        // A fresh registry over the same store sees everything.
        val again = EntityRuntime(store).registries
        assertEquals("ground", again.area("kitchen")?.floorId)
        assertEquals("Reading lamp", again.device("d1")?.nameByUser)
        assertEquals(listOf("night"), again.device("d1")?.labels)
        val e = again.entity("light.reading")
        assertNotNull(e)
        assertTrue(e.hidden)
        assertEquals("mdi:lamp", e.icon)
        assertNull(again.entity("light.lamp"))
        assertEquals("on", rt.states["light.reading"]?.state)
        assertNull(rt.states["light.lamp"])

        // Unknown references and renames over an existing id are refused.
        assertEquals("not_found", assertFailsWith<SystemApiException> { api.handle("config/device_registry/update", obj("device_id" to "d1", "area_id" to "nope"), admin) }.code)
        // Deleting the label and the area clears the references.
        api.handle("config/label_registry/delete", obj("label_id" to "night"), admin)
        assertEquals(emptyList(), rt.registries.device("d1")?.labels)
        api.handle("config/area_registry/delete", obj("area_id" to "kitchen"), admin)
        assertNull(rt.registries.device("d1")?.areaId)
    }

    @Test
    fun disablingAnEntityRemovesItsState() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.runtime.registries.upsertDevice(DeviceEntry("d1", "i", "Lamp"))
        h.runtime.registries.getOrCreateEntity("light", "i", "u1", "lamp")
        h.set("light.lamp", "on")
        h.system.systemApi.handle("config/entity_registry/update", buildJsonObject { put("entity_id", "light.lamp"); put("disabled_by", "user") }, Caller(true))
        assertNull(h.runtime.states["light.lamp"])
        // The integration reports it again: the guard drops it.
        h.set("light.lamp", "off")
        h.advance(1.minutes)
        assertNull(h.runtime.states["light.lamp"])
        assertEquals(true, h.runtime.registries.entity("light.lamp")?.disabled)
    }

    // ------------------------------------------------------------------ notify

    @Test
    fun notifyRoutesToTargetsAndPersistentList() = runTest {
        val h = AutomationHarness(this)
        h.start()
        val got = mutableListOf<NotifyMessage>()
        val center = h.system.notifications
        center.registerTarget("phone") { got += it }
        h.runtime.services.call("notify", "phone", buildJsonObject {
            put("message", "Door open"); put("title", "Alert")
            put("data", buildJsonObject { put("actions", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject { put("action", "CLOSE"); put("title", "Close") }))) })
        }).getOrThrow()
        assertEquals("Door open", got.single().message)
        assertEquals(listOf("CLOSE" to "Close"), got.single().data.notificationActions())
        // No message: rejected.
        assertTrue(h.runtime.services.call("notify", "phone", buildJsonObject { put("title", "x") }).isFailure)
        // Unknown target: the service does not exist.
        assertTrue(h.runtime.services.call("notify", "nobody", buildJsonObject { put("message", "x") }).isFailure)
        // Persistent notifications are entities, survive dismissal of others, and notify.notify falls back to one.
        h.runtime.services.call("persistent_notification", "create", buildJsonObject { put("message", "Hello"); put("notification_id", "n1") }).getOrThrow()
        h.runtime.services.call("notify", "notify", buildJsonObject { put("message", "Fallback") }).getOrThrow()
        assertEquals("notifying", h.state("persistent_notification.n1"))
        assertEquals(2, center.notifications().size)
        assertEquals(listOf("Fallback"), h.notifications)
        h.runtime.services.call("persistent_notification", "dismiss", buildJsonObject { put("notification_id", "n1") }).getOrThrow()
        assertNull(h.state("persistent_notification.n1"))
        center.dismissAll()
        assertEquals(0, center.notifications().size)
        // Default targets take over from the fallback.
        center.setDefaultTargets(setOf("phone"))
        h.runtime.services.call("notify", "notify", buildJsonObject { put("message", "To phone") }).getOrThrow()
        assertEquals("To phone", got.last().message)
        assertEquals(0, center.notifications().size)
    }

    @Test
    fun actionPressedFiresAutomationEvent() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.automation("""
            triggers:
              - trigger: event
                event_type: mobile_app_notification_action
                event_data: {action: CLOSE}
            actions:
              - action: test.record
                data: {tag: "{{ trigger.event.data.tag }}"}
        """.trimIndent())
        h.system.notifications.actionPressed("OTHER", "t0", "dev")
        h.system.notifications.actionPressed("CLOSE", "t1", "dev")
        h.advance(1.minutes)
        assertEquals(listOf("t1"), h.recorded())
    }

    // ------------------------------------------------------------------ statistics

    @Test
    fun measurementStatsAreTimeWeighted() {
        // 0-10 min: 10 (prior), 10-50: 20, 50-60: 30  -> mean = (10*10 + 20*40 + 30*10)/60 = 20
        val p = StatisticsCompiler.measurement(0, 3_600_000, 10.0, listOf(Sample(600_000, 20.0), Sample(3_000_000, 30.0)))!!
        assertEquals(20.0, p.mean!!, 1e-9)
        assertEquals(10.0, p.min)
        assertEquals(30.0, p.max)
        // No prior and no samples: no statistics. No prior: the mean starts at the first sample.
        assertNull(StatisticsCompiler.measurement(0, 1000, null, emptyList()))
        assertEquals(5.0, StatisticsCompiler.measurement(0, 1000, null, listOf(Sample(500, 5.0)))!!.mean)
        // Non-finite values are ignored.
        assertEquals(4.0, StatisticsCompiler.measurement(0, 1000, 4.0, listOf(Sample(100, Double.NaN)))!!.mean)
    }

    @Test
    fun totalIncreasingSumHandlesResets() {
        var carry = StatisticsCompiler.TotalState(null, 0.0, null)
        fun step(start: Long, vararg v: Double): Double {
            val (pt, next) = StatisticsCompiler.total(start, start + 3_600_000, StateClass.TOTAL_INCREASING, carry, v.mapIndexed { i, x -> Sample(start + i * 1000L, x) })!!
            carry = next
            return pt.sum!!
        }
        // First reading is only a baseline.
        assertEquals(2.0, step(0, 100.0, 101.0, 102.0))
        // Meter reset to 0.5: counts from zero (0.5), then continues.
        assertEquals(2.0 + 0.5 + 1.0, step(3_600_000, 0.5, 1.5))
        // A tiny dip (noise, less than 10%) adds nothing.
        assertEquals(3.5, step(7_200_000, 1.45))
        assertEquals(3.5 + 0.55, step(10_800_000, 2.0), 1e-9)
        assertEquals(2.0, carry.state)
    }

    @Test
    fun totalWithLastResetResetsOnlyWhenItChanges() {
        var carry = StatisticsCompiler.TotalState(null, 0.0, null)
        val (p1, c1) = StatisticsCompiler.total(0, 1000, StateClass.TOTAL, carry, listOf(Sample(0, 10.0, "a"), Sample(100, 12.0, "a"), Sample(200, 11.0, "a")))!!
        assertEquals(1.0, p1.sum)
        carry = c1
        val (p2, _) = StatisticsCompiler.total(1000, 2000, StateClass.TOTAL, carry, listOf(Sample(1000, 3.0, "b"), Sample(1100, 4.0, "b")))!!
        assertEquals(1.0 + 3.0 + 1.0, p2.sum)
    }

    @Test
    fun aggregateFoldsFiveMinutePoints() {
        val pts = listOf(
            com.homecore.smarthome.statistics.StatPoint(0, mean = 10.0, min = 8.0, max = 12.0),
            com.homecore.smarthome.statistics.StatPoint(300_000, mean = 20.0, min = 15.0, max = 25.0),
        )
        val h = StatisticsCompiler.aggregate(0, pts)!!
        assertEquals(15.0, h.mean)
        assertEquals(8.0, h.min)
        assertEquals(25.0, h.max)
        val t = StatisticsCompiler.aggregate(0, listOf(
            com.homecore.smarthome.statistics.StatPoint(0, state = 1.0, sum = 1.0),
            com.homecore.smarthome.statistics.StatPoint(300_000, state = 3.0, sum = 3.0),
        ))!!
        assertEquals(3.0, t.sum)
    }

    // ------------------------------------------------------------------ energy

    @Test
    fun energyTotalsAndTariffs() {
        val hour = 3_600_000L
        val prefs = EnergyPrefs(
            grid = listOf(GridSource("sensor.import", "sensor.export",
                importTariff = Tariff(flat = 0.20, bands = listOf(TariffBand(0, 6, 0.10))),
                exportTariff = Tariff(flat = 0.05))),
            solar = listOf("sensor.solar"),
            devices = listOf(com.homecore.smarthome.energy.DeviceConsumption("sensor.heater", "Heater")),
            currency = "EUR",
        )
        // Hour 0 (night, 00:00 UTC): import 2 kWh at 0.10. Hour 12: import 1 at 0.20, solar 3, export 2.
        val changes = mapOf(
            "sensor.import" to listOf(EnergyBucket(0, 2.0), EnergyBucket(12 * hour, 1.0)),
            "sensor.export" to listOf(EnergyBucket(12 * hour, 2.0)),
            "sensor.solar" to listOf(EnergyBucket(12 * hour, 3.0)),
            "sensor.heater" to listOf(EnergyBucket(0, 1.5), EnergyBucket(12 * hour, 0.5)),
        )
        val s = EnergyCalc.compute(prefs, changes, TimeZone.UTC)
        assertEquals(3.0, s.gridImport)
        assertEquals(2.0, s.gridExport)
        assertEquals(3.0, s.solar)
        assertEquals(2.0 + (1.0 + 3.0 - 2.0), s.consumption, 1e-9)
        assertEquals(1.0, s.solarSelfConsumed)
        assertEquals(2.0 * 0.10 + 1.0 * 0.20, s.cost, 1e-9)
        assertEquals(2.0 * 0.05, s.compensation, 1e-9)
        assertEquals(0.4 - 0.1, s.netCost, 1e-9)
        assertEquals(1.0 - 3.0 / 4.0, s.selfSufficiency, 1e-9)
        assertEquals(2.0, s.devices.single().kwh)
        assertEquals(2.0, s.untracked, 1e-9)
        assertEquals(2, s.series.size)
        // Negative buckets (a counter that went down) count as zero.
        val neg = EnergyCalc.compute(prefs, mapOf("sensor.import" to listOf(EnergyBucket(0, -5.0))), TimeZone.UTC)
        assertEquals(0.0, neg.gridImport)
        assertNull(prefs.validate())
        assertNotNull(prefs.copy(solar = listOf("bad id")).validate())
    }

    // ------------------------------------------------------------------ endpoints

    @Test
    fun endpointParsing() {
        assertEquals(ServerEndpoint("192.168.1.5", 8123, false, "internal"), ServerEndpoint.parse("192.168.1.5"))
        assertEquals(ServerEndpoint("home.example.com", 443, true, "external"), ServerEndpoint.parse("https://home.example.com", "external"))
        assertEquals(ServerEndpoint("home.example.com", 8443, true, "external"), ServerEndpoint.parse("home.example.com:8443", "external"))
        assertNull(ServerEndpoint.parse("http://user:pw@host"))
        assertNull(ServerEndpoint.parse("host:99999"))
        assertNull(ServerEndpoint.parse("bad host"))
    }

    @Test
    fun endpointSelectionBySsidAndReachability() = runTest {
        val lan = ServerEndpoint("192.168.1.5", 8123, kind = "internal", ssids = listOf("HomeWifi"))
        val wan = ServerEndpoint("home.example.com", 443, true, "external")
        val probes = mutableListOf<String>()
        suspend fun pick(ssid: String?, up: Set<String>, last: ServerEndpoint? = null) =
            EndpointSelector.choose(listOf(wan, lan), ssid, last) { e -> probes += e.host; e.host in up }

        // At home: LAN first.
        assertEquals(lan, pick("homewifi", setOf(lan.host, wan.host)))
        assertEquals(listOf("192.168.1.5"), probes)
        // Elsewhere: public address first, LAN is the last resort.
        probes.clear()
        assertEquals(wan, pick("Cafe", setOf(lan.host, wan.host)))
        assertEquals(listOf("home.example.com"), probes)
        // At home but the LAN is down: falls through to the public address.
        assertEquals(wan, pick("HomeWifi", setOf(wan.host)))
        // Nothing passes: stick with the last verified endpoint, else nothing (the address in use stays).
        assertEquals(lan, pick("HomeWifi", emptySet(), last = lan))
        assertNull(pick("HomeWifi", emptySet()))
        assertNull(pick("Cafe", emptySet()))
        // On a foreign Wi-Fi the LAN address is never even probed; with the Wi-Fi unknown it is, and must still pass.
        probes.clear()
        assertNull(pick("Cafe", setOf(lan.host)))
        assertEquals(listOf("home.example.com"), probes)
        probes.clear()
        assertEquals(lan, pick(null, setOf(lan.host)))
        // An external address without TLS is never a candidate, even if the probe would accept it.
        val clear = ServerEndpoint("home.example.com", 8123, false, "external")
        assertNull(EndpointSelector.choose(listOf(clear), null) { true })
        assertNull(ServerEndpoint.parse("http://home.example.com", ServerEndpoint.KIND_EXTERNAL))
        assertEquals(true, ServerEndpoint.parse("home.example.com", ServerEndpoint.KIND_EXTERNAL)?.useTls)
        assertEquals(false, ServerEndpoint.parse("http://192.168.1.5:8123")?.useTls)
        // Unknown network (no SSID): an internal endpoint without SSIDs counts as "home".
        val open = lan.copy(ssids = emptyList())
        assertEquals(open, EndpointSelector.choose(listOf(wan, open), null) { true })
    }
}
