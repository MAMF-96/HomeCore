package com.homecore.smarthome.system

import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapAndSettingsTest {
    @Test
    fun projectionRoundTripsAndMatchesKnownTile() {
        // Cairo (30.0444, 31.2357) at zoom 10 is in tile 600/422 (OpenStreetMap tile scheme).
        val p = MapMath.project(30.0444, 31.2357, 10)
        assertEquals(600, (p.x / 256).toInt())
        assertEquals(422, (p.y / 256).toInt())
        val back = MapMath.unproject(p.x, p.y, 10)
        assertTrue(abs(back.lat - 30.0444) < 1e-6 && abs(back.lon - 31.2357) < 1e-6)
        assertEquals("10/600/422", MapMath.tilesFor(MapPoint(30.0444, 31.2357), 10, 10.0, 10.0).first { it.x == 600 }.path)
        assertEquals("https://tile.openstreetmap.org/10/600/422.png", MapMath.tileUrl(TileId(10, 600, 422)))
    }

    @Test
    fun tilesCoverTheViewportAndWrapAtTheDateLine() {
        val tiles = MapMath.tilesFor(MapPoint(0.0, 179.9), 3, 600.0, 300.0)
        assertTrue(tiles.all { it.x in 0..7 && it.y in 0..7 })
        assertTrue(tiles.any { it.x == 7 } && tiles.any { it.x == 0 }, tiles.toString())
        assertEquals(tiles.size, tiles.toSet().size)
    }

    @Test
    fun fitZoomShrinksUntilAllPointsFit() {
        val a = MapPoint(30.0, 31.0); val b = MapPoint(30.01, 31.01)
        val near = MapMath.fitZoom(listOf(a, b), 400.0, 300.0)
        val far = MapMath.fitZoom(listOf(a, MapPoint(40.0, 41.0)), 400.0, 300.0)
        assertTrue(near > far)
        assertEquals(15, MapMath.fitZoom(listOf(a), 400.0, 300.0))
        val z = near
        val pa = MapMath.project(a.lat, a.lon, z); val pb = MapMath.project(b.lat, b.lon, z)
        assertTrue(abs(pa.x - pb.x) <= 400 - 64 && abs(pa.y - pb.y) <= 300 - 64)
    }

    @Test
    fun lruEvictsTheLeastRecentlyUsed() {
        val c = LruCache<Int, String>(2)
        c[1] = "a"; c[2] = "b"
        assertEquals("a", c[1])
        c[3] = "c"
        assertNull(c[2])
        assertEquals("a", c[1]); assertEquals("c", c[3])
        assertEquals(2, c.size)
    }

    @Test
    fun exportHasNoSecretAndImportOfAnotherServerSignsOut() {
        val a = FakePrefs().apply { webhookUrl.value = "https://hooks.example.com/SECRET-HOOK" }
        val endpoints = listOf(ServerEndpoint("home.local", 8123), ServerEndpoint("home.example.com", 443, useTls = true, kind = ServerEndpoint.KIND_EXTERNAL))
        val text = AppSettingsBackup.export(a, endpoints)
        assertFalse(text.contains("SECRET-TOKEN"))
        assertFalse(text.contains("SECRET-HOOK"), "the webhook address is not exported")
        val b = FakePrefs().apply { hubConfig.value = HubConfig(BackendType.LOCAL_HUB, "x", 1, apiToken = "OTHER-TOKEN"); languageCode.value = "ar" }
        val store = EndpointStore(InMemoryKeyValueStore())
        val identities = ServerIdentityStore(InMemoryKeyValueStore()).also { it.save(ServerIdentity("i", "k", "s")) }
        val preview = AppSettingsBackup.preview(text, b, store)
        assertTrue(preview.signsOut)
        assertTrue(preview.addresses.any { it.host == "home.example.com" })
        val result = AppSettingsBackup.import(text, b, store, identityStore = identities)
        assertTrue(result.signedOut)
        assertEquals("192.168.1.5", b.hubConfig.value.host)
        assertEquals(BackendType.HOMECORE_SERVER, b.hubConfig.value.backend)
        assertEquals("", b.hubConfig.value.apiToken, "a file that points the app elsewhere must not carry the token along")
        assertNull(identities.load(), "and the old server's identity goes with it")
        assertEquals("en", b.languageCode.value)
        assertEquals(2, store.load().size)
    }

    @Test
    fun importKeepsTheTokenWhenTheTargetIsUnchangedOrTheIdentityMatches() {
        val a = FakePrefs()
        val store = EndpointStore(InMemoryKeyValueStore())
        val ep = listOf(ServerEndpoint("home.local", 8123))
        store.save(ep)
        // Same server address, same address list: only language / theme change.
        val same = AppSettingsBackup.export(a.also { it.languageCode.value = "ar" }, ep)
        a.languageCode.value = "en"
        val r = AppSettingsBackup.import(same, a, store)
        assertFalse(r.signedOut)
        assertEquals("SECRET-TOKEN", a.hubConfig.value.apiToken)
        assertEquals("ar", a.languageCode.value)
        // A new address: signs out, unless the caller proved the identity of the new addresses.
        val more = AppSettingsBackup.export(a, ep + ServerEndpoint("home.example.com", 443, useTls = true, kind = ServerEndpoint.KIND_EXTERNAL))
        assertTrue(AppSettingsBackup.preview(more, a, store).signsOut)
        assertFalse(AppSettingsBackup.import(more, a, store, identityMatches = true).signedOut)
        assertEquals("SECRET-TOKEN", a.hubConfig.value.apiToken)
        assertEquals(2, store.load().size)
        val evil = more.replace("home.example.com", "evil.example.org")
        assertTrue(AppSettingsBackup.import(evil, a, store).signedOut)
        assertEquals("", a.hubConfig.value.apiToken)
        // A public address without TLS is refused as a whole.
        val cleartext = more.replace("\"use_tls\": true", "\"use_tls\": false")
        assertFailsWith<AppSettingsBackup.ImportException> { AppSettingsBackup.import(cleartext, a, store) }
    }

    @Test
    fun badImportsChangeNothing() {
        val p = FakePrefs()
        val before = p.hubConfig.value
        val store = EndpointStore(InMemoryKeyValueStore())
        val good = AppSettingsBackup.export(p, emptyList())
        for (bad in listOf("not json", "{}", good.replace("\"homecore-app\"", "\"other\""), good.replace("8123", "99999"), good.replace("192.168.1.5", "a b;c"), good.replace("\"format\": 1", "\"format\": 9"), "x".repeat(70_000))) {
            assertFailsWith<AppSettingsBackup.ImportException>(bad.take(40)) { AppSettingsBackup.import(bad, p, store) }
        }
        assertEquals(before, p.hubConfig.value)
    }
}

class EndpointManagerTest {
    private val home = ServerEndpoint("192.168.1.5", 8123, kind = ServerEndpoint.KIND_INTERNAL)
    private val away = ServerEndpoint("home.example.com", 443, useTls = true, kind = ServerEndpoint.KIND_EXTERNAL)

    private fun setup(reachable: MutableSet<String>): Triple<FakePrefs, EndpointManager, EndpointStore> {
        val prefs = FakePrefs()
        val store = EndpointStore(InMemoryKeyValueStore())
        store.save(listOf(home, away))
        return Triple(prefs, EndpointManager(prefs, store, { it.host in reachable }), store)
    }

    @Test
    fun switchesBetweenInternalAndExternalByReachabilityAndKeepsTheToken() = kotlinx.coroutines.test.runTest {
        val reachable = mutableSetOf("192.168.1.5")
        val (prefs, mgr, _) = setup(reachable)
        assertEquals(home, mgr.reselect())
        assertEquals("192.168.1.5", prefs.hubConfig.value.host)
        // Left home: the internal address stops answering, the external one works.
        reachable.clear(); reachable += "home.example.com"
        assertEquals(away, mgr.reselect())
        assertEquals("home.example.com", prefs.hubConfig.value.host)
        assertEquals(443, prefs.hubConfig.value.httpPort)
        assertTrue(prefs.hubConfig.value.useTls)
        assertEquals("SECRET-TOKEN", prefs.hubConfig.value.apiToken)
        // Back home.
        reachable.clear(); reachable += "192.168.1.5"
        assertEquals(home, mgr.reselect())
        assertEquals(8123, prefs.hubConfig.value.httpPort)
    }

    @Test
    fun nothingReachableKeepsTheLastWorkingAddress() = kotlinx.coroutines.test.runTest {
        val reachable = mutableSetOf("home.example.com")
        val (prefs, mgr, _) = setup(reachable)
        mgr.reselect()
        reachable.clear()
        assertEquals(away, mgr.reselect())
        assertEquals("home.example.com", prefs.hubConfig.value.host)
    }

    @Test
    fun doesNothingOutsideServerModeOrWithOneAddress() = kotlinx.coroutines.test.runTest {
        val (prefs, mgr, store) = setup(mutableSetOf("192.168.1.5"))
        prefs.hubConfig.value = prefs.hubConfig.value.copy(backend = BackendType.LOCAL_HUB, host = "keep")
        assertNull(mgr.reselect())
        assertEquals("keep", prefs.hubConfig.value.host)
        prefs.hubConfig.value = prefs.hubConfig.value.copy(backend = BackendType.HOMECORE_SERVER)
        store.save(listOf(home))
        assertNull(mgr.reselect())
    }
}
