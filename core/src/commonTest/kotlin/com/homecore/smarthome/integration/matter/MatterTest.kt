package com.homecore.smarthome.integration.matter

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.net.ScriptedJsonSocket
import com.homecore.smarthome.integration.net.ScriptedSocketFactory
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.str
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.IntegrationKind
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Recorded-style python-matter-server messages (attribute keys are `endpoint/cluster/attribute`). */
private const val SERVER_INFO = """{"fabric_id":1,"compressed_fabric_id":2,"schema_version":11,"min_supported_schema_version":1,"sdk_version":"1.4.0","wifi_credentials_set":false,"thread_credentials_set":false,"bluetooth_enabled":false}"""

private const val NODES = """[
 {"node_id":5,"available":true,"attributes":{"0/40/5":"Kitchen light","0/40/1":"Acme","1/6/0":true,"1/8/0":127,"1/768/7":370,"1/768/8":2}},
 {"node_id":6,"available":true,"attributes":{"1/257/0":1}},
 {"node_id":7,"available":true,"attributes":{"1/258/14":2500}},
 {"node_id":8,"available":true,"attributes":{"1/513/0":2150,"1/513/17":2400,"1/513/18":2200,"1/513/28":4}},
 {"node_id":9,"available":true,"attributes":{"1/1026/0":2150,"1/1029/0":4500,"1/1030/0":1,"1/69/0":true,"1/47/12":200}}
]"""

private fun ok(id: String?, result: String) = """{"message_id":"$id","result":$result}"""

/** The fake python-matter-server: a fabric with five nodes; commissioning adds a plug (node 10). */
private fun answer(msg: JsonObject): List<String> {
    val id = msg.str("message_id")
    return when (msg.str("command")) {
        "start_listening" -> listOf(ok(id, NODES))
        "device_command", "write_attribute", "remove_node" -> listOf(ok(id, "null"))
        "commission_with_code" -> listOf(ok(id, """{"node_id":10,"available":true,"attributes":{"1/6/0":false}}"""))
        else -> listOf("""{"message_id":"$id","error_code":1,"details":"unknown command"}""")
    }
}

private fun config() = IntegrationConfig(id = "mt", kind = IntegrationKind.MATTER, name = "Matter", host = "matter.local", port = 5580)

private fun TestScope.attach(i: EntityIntegration): EntityRuntime {
    val rt = EntityRuntime()
    i.attach(rt)
    i.start(backgroundScope)
    runCurrent()
    return rt
}

class MatterProtocolTest {
    @Test fun refusesAServerWhoseMinimumSchemaIsTooNew() {
        assertEquals(11, MatterProtocol.checkServerInfo(MatterProtocol.parse(SERVER_INFO)))
        assertFailsWith<MatterException> {
            MatterProtocol.checkServerInfo(MatterProtocol.parse("""{"schema_version":20,"min_supported_schema_version":15}"""))
        }
    }

    @Test fun errorAnswersCarryTheServerText() {
        val a = MatterProtocol.answer(MatterProtocol.parse("""{"message_id":"3","error_code":2,"details":"Node not found"}"""))
        assertEquals("3", a.messageId)
        assertEquals("Node not found", a.error)
    }

    @Test fun attributeUpdatesParseTheTriple() {
        val e = MatterProtocol.event(MatterProtocol.parse("""{"event":"attribute_updated","data":[5,"1/6/0",false]}"""))!!
        val (node, path, value) = MatterProtocol.attributeUpdate(e.data)!!
        assertEquals(5, node)
        assertEquals("1/6/0", path)
        assertEquals("false", value.jsonPrimitive.content)
    }

    @Test fun requestsUseMessageIdAndArgs() {
        val m = MatterProtocol.parse(MatterProtocol.request("9", "device_command", MatterProtocol.deviceCommand(5, 1, 6, "On")))
        assertEquals("9", m.str("message_id"))
        assertEquals("On", m.obj("args").str("command_name"))
        assertEquals("6", m.obj("args").str("cluster_id"))
    }
}

class MatterEntitiesTest {
    private val nodes = MatterProtocol.nodes(NODES_ARRAY)

    @Test fun mapsClustersToEntities() {
        val built = MatterEntities.build(nodes)
        val domains = built.specs.associate { spec -> spec.localId to spec.entities.associate { it.key to it.domain } }
        assertEquals("light", domains.getValue("node-5").getValue("main"))
        assertEquals("lock", domains.getValue("node-6").getValue("lock"))
        assertEquals("cover", domains.getValue("node-7").getValue("cover"))
        assertEquals("climate", domains.getValue("node-8").getValue("climate"))
        assertEquals("binary_sensor", domains.getValue("node-9").getValue("motion"))
        assertEquals("binary_sensor", domains.getValue("node-9").getValue("contact"))
        assertEquals("sensor", domains.getValue("node-9").getValue("humidity"))
        assertTrue(built.actions.containsKey("node-8#climate"))
    }

    @Test fun readsLevelsColourTemperatureAndPositions() {
        val entities = MatterEntities.build(nodes).specs.flatMap { spec -> spec.entities.map { "${spec.localId}#${it.key}" to it } }.toMap()
        val light = entities.getValue("node-5#main")
        assertEquals("on", light.state)
        assertEquals("128", light.attributes.getValue("brightness").jsonPrimitive.content)
        assertEquals("2703", light.attributes.getValue("color_temp_kelvin").jsonPrimitive.content)
        assertEquals("locked", entities.getValue("node-6#lock").state)
        assertEquals("75", entities.getValue("node-7#cover").attributes.getValue("current_position").jsonPrimitive.content)
        assertEquals("heat", entities.getValue("node-8#climate").state)
        assertEquals("21.5", entities.getValue("node-9#temperature").state)
        assertEquals("off", entities.getValue("node-9#contact").state, "contact closed is off")
        assertEquals("on", entities.getValue("node-9#motion").state)
    }

    private companion object {
        val NODES_ARRAY = kotlinx.serialization.json.Json.parseToJsonElement(NODES).jsonArray
    }
}

class MatterIntegrationTest {
    @Test fun publishesFabricAndSendsCommands() = runTest {
        val socket = ScriptedJsonSocket(SERVER_INFO, ::answer)
        val factory = ScriptedSocketFactory(socket)
        val m = MatterIntegration(config(), DebugLogger(), factory)
        val rt = attach(m)
        assertEquals(IntegrationHealth.Online, m.health.value)
        assertEquals("ws://matter.local:5580/ws", factory.urls.single())

        val light = rt.states.entityIds("light").single()
        rt.services.call("light", "turn_on", buildJsonObject { put("brightness", 255); put("color_temp_kelvin", 2700) }, ServiceTarget.entities(light)).getOrThrow()
        val commands = socket.sent.filter { it.str("command") == "device_command" }.map { it.obj("args").str("command_name") }
        assertEquals(listOf("MoveToLevelWithOnOff", "MoveToColorTemperature"), commands, "a level move also switches the light on")
        val level = socket.sent.first { it.obj("args").str("command_name") == "MoveToLevelWithOnOff" }.obj("args").obj("payload")
        assertEquals("254", level.str("level"))
        val mireds = socket.sent.first { it.obj("args").str("command_name") == "MoveToColorTemperature" }.obj("args").obj("payload")
        assertEquals("370", mireds.str("colorTemperatureMireds"))
    }

    @Test fun coverLockAndThermostatServices() = runTest {
        val socket = ScriptedJsonSocket(SERVER_INFO, ::answer)
        val rt = attach(MatterIntegration(config(), DebugLogger(), ScriptedSocketFactory(socket)))
        val cover = rt.states.entityIds("cover").single()
        rt.services.call("cover", "set_cover_position", buildJsonObject { put("position", 30) }, ServiceTarget.entities(cover)).getOrThrow()
        val lift = socket.sent.last { it.obj("args").str("command_name") == "GoToLiftPercentage" }.obj("args").obj("payload")
        assertEquals("7000", lift.str("liftPercent100thsValue"))

        val lock = rt.states.entityIds("lock").single()
        rt.services.call("lock", "unlock", JsonObject(emptyMap()), ServiceTarget.entities(lock)).getOrThrow()
        val unlock = socket.sent.last { it.obj("args").str("command_name") != null }.obj("args")
        assertEquals("UnlockDoor", unlock.str("command_name"))
        assertEquals("10000", unlock.str("timed_request_timeout_ms"))
        assertNull(unlock.obj("payload")!!["PINCode"], "no code, no PINCode")
        rt.services.call("lock", "lock", buildJsonObject { put("code", "1234") }, ServiceTarget.entities(lock)).getOrThrow()
        val locked = socket.sent.last { it.obj("args").str("command_name") != null }.obj("args")
        assertEquals("LockDoor", locked.str("command_name"))
        assertEquals("MTIzNA==", locked.obj("payload").str("PINCode"))
        assertTrue(rt.services.call("lock", "lock", buildJsonObject { put("code", "12ab") }, ServiceTarget.entities(lock)).isFailure)

        val climate = rt.states.entityIds("climate").single()
        rt.services.call("climate", "set_temperature", buildJsonObject { put("temperature", 22) }, ServiceTarget.entities(climate)).getOrThrow()
        val write = socket.sent.last { it.str("command") == "write_attribute" }.obj("args")
        assertEquals("1/513/18", write.str("attribute_path"))
        assertEquals("2200", write.str("value"))
    }

    @Test fun attributeEventsChangeStates() = runTest {
        val socket = ScriptedJsonSocket(SERVER_INFO, ::answer)
        val rt = attach(MatterIntegration(config(), DebugLogger(), ScriptedSocketFactory(socket)))
        val light = rt.states.entityIds("light").single()
        assertEquals("on", rt.states[light]!!.state)
        socket.push("""{"event":"attribute_updated","data":[5,"1/6/0",false]}""")
        runCurrent()
        advanceTimeBy(MatterIntegration.REBUILD_DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals("off", rt.states[light]!!.state)
    }

    @Test fun commissioningAndRemovalAreAdminActions() = runTest {
        val socket = ScriptedJsonSocket(SERVER_INFO, ::answer)
        val m = MatterIntegration(config(), DebugLogger(), ScriptedSocketFactory(socket))
        val rt = attach(m)
        val before = rt.states.entityIds("switch").size
        val out = m.runAction("commission", buildJsonObject { put("code", "MT:TEST-CODE") })
        assertEquals("10", out.str("node_id"))
        assertEquals("MT:TEST-CODE", socket.sent.last { it.str("command") == "commission_with_code" }.obj("args").str("code"))
        assertEquals(before + 1, rt.states.entityIds("switch").size)

        m.runAction("remove_node", buildJsonObject { put("node_id", 10) })
        assertEquals(before, rt.states.entityIds("switch").size)

        assertFailsWith<CommandFailedException> { m.runAction("commission", JsonObject(emptyMap())) }
    }
}
