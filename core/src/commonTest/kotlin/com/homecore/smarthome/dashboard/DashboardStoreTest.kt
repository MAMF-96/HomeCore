package com.homecore.smarthome.dashboard

import com.homecore.smarthome.storage.InMemoryKeyValueStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DashboardStoreTest {
    @Test fun crudAndPersistence() {
        val kv = InMemoryKeyValueStore()
        val store = DashboardStore(kv)
        assertNull(store.config(null))
        val d = store.create("dash-kitchen", "Kitchen", "mdi:silverware")
        assertEquals("dash_kitchen", d.id)
        val cfg = Lovelace.fromYaml("views:\n  - title: K\n    cards:\n      - {type: tile, entity: light.kitchen}\n").config
        store.saveConfig("dash-kitchen", cfg)
        store.saveConfig(null, LovelaceConfig(title = "Default"))
        val rev = store.revision.value

        val reopened = DashboardStore(kv)
        assertEquals(listOf(d), reopened.list())
        assertEquals(cfg, reopened.config("dash-kitchen"))
        assertEquals("Default", reopened.config(null)!!.title)

        val upd = reopened.update(d.id, JsonObject(mapOf("title" to JsonPrimitive("Cooking"), "require_admin" to JsonPrimitive(true), "icon" to kotlinx.serialization.json.JsonNull)))
        assertEquals("Cooking", upd.title)
        assertTrue(upd.requireAdmin)
        assertNull(upd.icon)
        reopened.delete(d.id)
        assertEquals(emptyList(), reopened.list())
        assertNull(reopened.config("dash-kitchen"))
        assertTrue(store.revision.value >= rev)
    }

    @Test fun validation() {
        val store = DashboardStore(InMemoryKeyValueStore())
        assertFailsWith<DashboardException> { store.create("nodash", "X") }
        assertFailsWith<DashboardException> { store.create("Bad-Path", "X") }
        assertFailsWith<DashboardException> { store.create("a-b", " ") }
        store.create("a-b", "X")
        assertFailsWith<DashboardException> { store.create("a-b", "Y") }
        assertFailsWith<DashboardException> { store.saveConfig("missing-one", LovelaceConfig()) }
        assertFailsWith<DashboardException> { store.update("nope", JsonObject(emptyMap())) }
        assertFailsWith<DashboardException> { store.delete("nope") }
    }

    @Test fun visibility() {
        val store = DashboardStore(InMemoryKeyValueStore())
        store.create("shared-one", "Shared")
        store.create("admin-one", "Admin", requireAdmin = true)
        store.create("mine-one", "Mine", userId = "u1")
        store.create("theirs-one", "Theirs", userId = "u2")
        assertEquals(listOf("shared-one", "mine-one"), store.visibleTo("u1", isAdmin = false).map { it.urlPath })
        assertEquals(listOf("shared-one", "admin-one", "theirs-one"), store.visibleTo("u2", isAdmin = true).map { it.urlPath })
    }
}
