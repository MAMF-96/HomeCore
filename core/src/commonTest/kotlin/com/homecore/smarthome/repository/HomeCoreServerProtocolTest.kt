package com.homecore.smarthome.repository

import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class HomeCoreServerProtocolTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun appliesSnapshotDiffsAndRemovals() {
        var states = HomeCoreServerProtocol.applyEntityEvent(emptyMap(), obj(
            """{"a":{"light.desk":{"s":"on","a":{"brightness":100,"color_mode":"brightness"},"c":"ctx1","lc":1700000000.5,"lu":1700000001.0},
                     "switch.plug":{"s":"off","a":{},"c":"ctx0","lc":1700000000.0}}}""",
        ))
        val desk = states.getValue("light.desk")
        assertEquals("on", desk.state)
        assertEquals(Instant.fromEpochMilliseconds(1_700_000_000_500), desk.lastChanged)
        assertEquals(Instant.fromEpochMilliseconds(1_700_000_001_000), desk.lastUpdated)
        assertEquals(states.getValue("switch.plug").lastChanged, states.getValue("switch.plug").lastUpdated)

        states = HomeCoreServerProtocol.applyEntityEvent(states, obj(
            """{"c":{"light.desk":{"+":{"s":"off","lc":1700000010.0,"a":{"brightness":0},"c":"ctx2"},"-":{"a":["color_mode"]}}}}""",
        ))
        val off = states.getValue("light.desk")
        assertEquals("off", off.state)
        assertEquals("0", off.attributes["brightness"]!!.jsonPrimitive.content)
        assertFalse("color_mode" in off.attributes)
        assertEquals(Instant.fromEpochMilliseconds(1_700_000_010_000), off.lastUpdated)
        assertEquals("ctx2", off.context.id)

        states = HomeCoreServerProtocol.applyEntityEvent(states, obj("""{"r":["switch.plug"]}"""))
        assertEquals(setOf("light.desk"), states.keys)
    }

    @Test
    fun parsesRegistriesAndPairingPayloads() {
        val device = HomeCoreServerProtocol.deviceEntry(obj(
            """{"id":"mqtt1:plug","name":"Plug","config_entries":["mqtt1"],"hc_legacy_type":"SWITCH","hc_protocol":"MQTT","area_id":"kitchen"}""",
        ))!!
        assertEquals("mqtt1", device.integrationId)
        assertEquals("SWITCH", device.legacyType)
        val entity = HomeCoreServerProtocol.entityEntry(obj(
            """{"entity_id":"switch.plug","unique_id":"mqtt1:plug#main","platform":"mqtt1","device_id":"mqtt1:plug","translation_key":"main","disabled_by":null}""",
        ))!!
        assertEquals("main", entity.translationKey)
        assertFalse(entity.disabled)

        val payload = HomeCoreServerProtocol.parsePairingPayload("homecore://pair?host=192.168.1.5&port=8123&code=AB12-CD34")!!
        assertEquals(HomeCoreServerProtocol.PairingPayload("192.168.1.5", 8123, "AB12-CD34"), payload)
        assertEquals("fe80::1", HomeCoreServerProtocol.parsePairingPayload("homecore://pair?host=fe80%3A%3A1&port=1&code=x")!!.host)
        assertNull(HomeCoreServerProtocol.parsePairingPayload("AB12-CD34"))
        assertNull(HomeCoreServerProtocol.parsePairingPayload("homecore://pair?host=h&port=99999&code=x"))
    }
}
