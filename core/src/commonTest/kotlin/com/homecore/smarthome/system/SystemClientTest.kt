package com.homecore.smarthome.system

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SystemClientTest {
    private class Fake(val replies: Map<String, JsonElement>) {
        val sent = mutableListOf<Pair<String, JsonObject>>()
        val client = SystemClient { type, body -> sent += type to body; replies[type] ?: JsonNull }
    }

    @Test
    fun backupsAreParsedAndRestoreRequiresConfirmation() = runTest {
        val f = Fake(mapOf(
            "backup/list" to buildJsonObject {
                put("backups", JsonArray(listOf(buildJsonObject { put("slug", "a.hcbackup.enc"); put("kind", "manual"); put("size_bytes", 1234); put("created_at", "2025-01-01T00:00:00Z"); put("encrypted", true) })))
                put("schedule", buildJsonObject { put("enabled", true); put("interval_hours", 12); put("retention", 3); put("encrypt", true); put("has_password", true) })
                put("restore_pending", false); put("can_restart", true)
            },
            "backup/restore" to buildJsonObject { put("files", 7) },
        ))
        val o = f.client.backups()
        assertEquals(1, o.items.size)
        assertTrue(o.items[0].encrypted)
        assertEquals(12, o.schedule.intervalHours)
        assertTrue(o.canRestart)
        assertEquals(7, f.client.restore("a.hcbackup.enc", "pw pw pw pw"))
        val (_, body) = f.sent.last()
        assertEquals("true", (body["confirm"] as JsonPrimitive).content)
        assertEquals("pw pw pw pw", (body["password"] as JsonPrimitive).content)
    }

    @Test
    fun registryPatchClearsWithNullAndOmitsAbsentFields() = runTest {
        val f = Fake(emptyMap())
        f.client.updateEntity("light.lamp", SystemClient.patch("area_id" to null, "labels" to listOf("a", "b")))
        val (type, body) = f.sent.single()
        assertEquals("config/entity_registry/update", type)
        assertEquals(JsonNull, body["area_id"])
        assertNull(body["name"])
        assertEquals(2, (body["labels"] as JsonArray).size)
        assertEquals("light.lamp", (body["entity_id"] as JsonPrimitive).content)
    }

    @Test
    fun logbookAndStatisticsParse() = runTest {
        val f = Fake(mapOf(
            "logbook/get_events" to JsonArray(listOf(buildJsonObject { put("when", 1700000000.5); put("entity_id", "light.a"); put("state", "on"); put("name", "A") })),
            "recorder/statistics_during_period" to buildJsonObject {
                put("sensor.t", JsonArray(listOf(buildJsonObject { put("start", 1000); put("end", 2000); put("mean", 20.5); put("min", 19.0); put("max", 22.0) })))
            },
        ))
        val e = f.client.logbook("2025-01-01T00:00:00Z").single()
        assertEquals("on", e.state)
        assertEquals(1700000000.5, e.whenSec)
        val s = f.client.statistics(listOf("sensor.t"), "2025-01-01T00:00:00Z", null, "hour")["sensor.t"]!!.single()
        assertEquals(20.5, s.mean)
        assertNull(s.sum)
        assertNull(f.sent.last().second["end_time"], "an absent end is not sent")
    }
}
