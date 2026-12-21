package com.homecore.smarthome.integration.zwave

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.net.ScriptedJsonSocket
import com.homecore.smarthome.integration.net.ScriptedSocketFactory
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.str
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.model.CommandFailedException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Recorded-style zwave-js-server messages (see docs/INTEGRATIONS.md, Z-Wave JS). */
private const val STATE = """{"nodes":[
 {"nodeId":2,"status":"alive","name":"Kitchen plug","deviceConfig":{"manufacturer":"Aeotec","label":"Smart Switch 7"},"values":{
   "37-0-currentValue":{"commandClass":37,"endpoint":0,"property":"currentValue","metadata":{"type":"boolean","readable":true,"writeable":false},"value":false},
   "37-0-targetValue":{"commandClass":37,"endpoint":0,"property":"targetValue","metadata":{"type":"boolean","readable":true,"writeable":true},"value":false}}},
 {"nodeId":3,"status":"alive","name":"Ceiling","values":[
   {"commandClass":38,"endpoint":0,"property":"currentValue","metadata":{"type":"number","readable":true,"writeable":false},"value":50},
   {"commandClass":38,"endpoint":0,"property":"targetValue","metadata":{"type":"number","readable":true,"writeable":true},"value":50}]},
 {"nodeId":4,"status":"alive","name":"Front door","values":[
   {"commandClass":98,"endpoint":0,"property":"currentMode","metadata":{"readable":true,"writeable":false},"value":255},
   {"commandClass":98,"endpoint":0,"property":"targetMode","metadata":{"readable":true,"writeable":true},"value":255}]},
 {"nodeId":5,"status":"alive","name":"Hall thermostat","values":[
   {"commandClass":64,"endpoint":0,"property":"mode","metadata":{"readable":true,"writeable":true},"value":1},
   {"commandClass":67,"endpoint":0,"property":"setpoint","propertyKey":1,"metadata":{"readable":true,"writeable":true,"unit":"°C"},"value":21.5},
   {"commandClass":67,"endpoint":0,"property":"setpoint","propertyKey":2,"metadata":{"readable":true,"writeable":true,"unit":"°C"},"value":24},
   {"commandClass":49,"endpoint":0,"property":"Air temperature","propertyKey":"Celsius","metadata":{"readable":true,"writeable":false,"unit":"°C"},"value":20.0}]},
 {"nodeId":6,"status":"dead","name":"Outdoor sensor","values":[
   {"commandClass":49,"endpoint":0,"property":"Humidity","metadata":{"readable":true,"unit":"%"},"value":61},
   {"commandClass":128,"endpoint":0,"property":"level","metadata":{"readable":true,"unit":"%"},"value":87}]}
]}"""

private const val GREETING = """{"type":"version","driverVersion":"14.0.0","serverVersion":"2.0.0","homeId":1,"minSchemaVersion":30,"maxSchemaVersion":42}"""

private fun ok(id: String?, result: String = "{}") = """{"type":"result","success":true,"messageId":"$id","result":$result}"""

/** The fake zwave-js-server: answers the commands the integration sends. */
private fun answer(msg: JsonObject): List<String> {
    val id = msg.str("messageId")
    return when (msg.str("command")) {
        "initialize" -> listOf(ok(id))
        "start_listening" -> listOf(ok(id, """{"state":$STATE}"""))
        "node.set_value", "controller.begin_inclusion", "controller.stop_inclusion", "controller.begin_exclusion",
        "controller.stop_exclusion", "node.refresh_info", "node.poll_value", "controller.grant_security_classes",
        "controller.validate_dsk_and_enter_pin" -> listOf(ok(id))
        else -> listOf("""{"type":"result","success":false,"messageId":"$id","errorCode":"unknown_command"}""")
    }
}

private fun config(options: Map<String, String> = emptyMap()) =
    IntegrationConfig(id = "zw", kind = IntegrationKind.ZWAVE, name = "Z-Wave", host = "zwave.local", port = 3000, options = options)

private fun TestScope.attach(i: EntityIntegration): EntityRuntime {
    val rt = EntityRuntime()
    i.attach(rt)
    i.start(backgroundScope)
    runCurrent()
    return rt
}

class ZwaveProtocolTest {
    @Test fun negotiatesTheHighestSchemaBothSupport() {
        assertEquals(40, ZwaveProtocol.negotiate(ZwaveProtocol.parseVersion(GREETING)))
        assertEquals(35, ZwaveProtocol.negotiate(ZwaveProtocol.Version(20, 35, null)))
    }

    @Test fun refusesAServerThatIsTooNew() {
        assertFailsWith<ZwaveException> { ZwaveProtocol.negotiate(ZwaveProtocol.Version(41, 50, null)) }
    }

    @Test fun readsNestedAndFlatEvents() {
        val e = ZwaveProtocol.event(ZwaveProtocol.parse(
            """{"type":"event","event":{"source":"node","event":"value updated","nodeId":3,"args":{"commandClass":38,"endpoint":0,"property":"currentValue","newValue":12}}}"""))
        assertEquals("value updated", e.name)
        assertEquals(3, e.nodeId)
        val (id, value) = ZwaveProtocol.valueUpdate(e)!!
        assertEquals("38/0/currentValue/", id.key)
        assertEquals("12", value!!.jsonPrimitive.content)

        val flat = ZwaveProtocol.event(ZwaveProtocol.parse("""{"type":"event","source":"node","event":"dead","nodeId":6}"""))
        assertEquals("dead", flat.name)
        assertEquals(6, flat.nodeId)
    }

    @Test fun commandsCarryTheMessageIdAndFields() {
        val m = ZwaveProtocol.parse(ZwaveProtocol.command("7", "node.set_value", ZwaveProtocol.setValueFields(2, ZwaveValueId.of(37, 0, "targetValue").toJson(), JsonPrimitive(true))))
        assertEquals("7", m.str("messageId"))
        assertEquals("node.set_value", m.str("command"))
        assertEquals("2", m.str("nodeId"))
        assertEquals("targetValue", m.obj("valueId").str("property"))
    }

}

class ZwaveEntitiesTest {
    private val nodes = ZwaveProtocol.nodes(ZwaveProtocol.parse(STATE))

    @Test fun mapsCommandClassesToEntities() {
        val built = ZwaveEntities.build(nodes)
        val domains = built.specs.associate { spec -> spec.localId to spec.entities.associate { it.key to it.domain } }
        assertEquals("switch", domains.getValue("node-2").getValue("main"))
        assertEquals("light", domains.getValue("node-3").getValue("main"))
        assertEquals("lock", domains.getValue("node-4").getValue("main"))
        assertEquals("climate", domains.getValue("node-5").getValue("main"))
        assertEquals("sensor", domains.getValue("node-5").getValue("sensor-air_temperature"))
        assertEquals("sensor", domains.getValue("node-6").getValue("sensor-humidity"))
        assertTrue(built.actions.containsKey("node-2#main"))
        assertTrue(built.actions.containsKey("node-5#main"))
    }

    @Test fun statesAndAttributesFollowTheValues() {
        val entities = ZwaveEntities.build(nodes).specs.flatMap { spec -> spec.entities.map { "${spec.localId}#${it.key}" to it } }.toMap()
        assertEquals("129", entities.getValue("node-3#main").attributes.getValue("brightness").jsonPrimitive.content)
        assertEquals("locked", entities.getValue("node-4#main").state)
        assertEquals("heat", entities.getValue("node-5#main").state)
        assertEquals("20", entities.getValue("node-5#sensor-air_temperature").state)
        assertEquals("unavailable", entities.getValue("node-6#sensor-humidity").state, "a dead node is unavailable")
    }
}

class ZwaveIntegrationTest {
    @Test fun publishesTheNetworkAndWritesServiceCalls() = runTest {
        val socket = ScriptedJsonSocket(GREETING, ::answer)
        val z = ZwaveIntegration(config(), DebugLogger(), ScriptedSocketFactory(socket))
        val rt = attach(z)
        assertEquals(IntegrationHealth.Online, z.health.value)
        val plug = rt.states.entityIds("switch").single()
        assertEquals("off", rt.states[plug]!!.state)

        rt.services.call("switch", "turn_on", JsonObject(emptyMap()), ServiceTarget.entities(plug)).getOrThrow()
        val write = socket.sent.last { it.str("command") == "node.set_value" }
        assertEquals("2", write.str("nodeId"))
        assertEquals("targetValue", write.obj("valueId").str("property"))
        assertEquals("true", write.str("value"))
        assertEquals("on", rt.states[plug]!!.state)
    }

    @Test fun lockAndDimmerServicesWriteTheRightValues() = runTest {
        val socket = ScriptedJsonSocket(GREETING, ::answer)
        val rt = attach(ZwaveIntegration(config(), DebugLogger(), ScriptedSocketFactory(socket)))
        val lock = rt.states.entityIds("lock").single()
        rt.services.call("lock", "unlock", JsonObject(emptyMap()), ServiceTarget.entities(lock)).getOrThrow()
        assertEquals("0", socket.sent.last { it.str("command") == "node.set_value" }.str("value"))

        val light = rt.states.entityIds("light").single()
        rt.services.call("light", "turn_on", buildJsonObject { put("brightness", 255) }, ServiceTarget.entities(light)).getOrThrow()
        assertEquals("99", socket.sent.last { it.str("command") == "node.set_value" }.str("value"))
        assertEquals("on", rt.states[light]!!.state)
    }

    private fun setValue(node: Int, cc: Int, property: String, value: Boolean = true) = buildJsonObject {
        put("node_id", node); put("command_class", cc); put("property", property); put("value", value)
    }

    @Test fun rawValueWritesAreAdminActionsNotPublicServices() = runTest {
        val socket = ScriptedJsonSocket(GREETING, ::answer)
        val z = ZwaveIntegration(config(), DebugLogger(), ScriptedSocketFactory(socket))
        val rt = attach(z)
        // H3: no global zwave_js.* service a non-admin could call; the raw writes live behind the admin-only action command.
        assertTrue(!rt.services.has("zwave_js", "set_value"))
        assertTrue(!rt.services.has("zwave_js", "refresh_value"))
        assertTrue(rt.services.call("zwave_js", "set_value", setValue(2, 37, "targetValue")).isFailure)
        assertNull(socket.sent.firstOrNull { it.str("command") == "node.set_value" })

        z.runAction("set_value", setValue(2, 37, "targetValue"))
        assertEquals("node.set_value", socket.sent.last().str("command"))
        // Only values the node dump marks writeable, of the right type.
        assertFailsWith<CommandFailedException> { z.runAction("set_value", setValue(2, 37, "currentValue")) }
        assertFailsWith<CommandFailedException> { z.runAction("set_value", setValue(9, 37, "targetValue")) }
        assertFailsWith<CommandFailedException> {
            z.runAction("set_value", buildJsonObject { put("node_id", 3); put("command_class", 38); put("property", "targetValue"); put("value", "loud") })
        }
        assertEquals(1, socket.sent.count { it.str("command") == "node.set_value" })
    }

    @Test fun refreshValuePollsOneValueId() = runTest {
        val socket = ScriptedJsonSocket(GREETING, ::answer)
        val z = ZwaveIntegration(config(), DebugLogger(), ScriptedSocketFactory(socket))
        attach(z)
        z.runAction("refresh_value", buildJsonObject { put("node_id", 2); put("command_class", 37); put("property", "currentValue") })
        val poll = socket.sent.last()
        assertEquals("node.poll_value", poll.str("command"))
        assertEquals("currentValue", poll.obj("valueId").str("property"))
        assertTrue(socket.sent.none { it.str("command") == "node.refresh_info" })
        assertFailsWith<CommandFailedException> {
            z.runAction("refresh_value", buildJsonObject { put("node_id", 2); put("command_class", 37); put("property", "nope") })
        }
    }

    @Test fun twoZwaveIntegrationsKeepTheirOwnServices() = runTest {
        val rt = EntityRuntime()
        val a = ZwaveIntegration(config(), DebugLogger(), ScriptedSocketFactory(ScriptedJsonSocket(GREETING, ::answer)))
        val b = ZwaveIntegration(config().copy(id = "zw2"), DebugLogger(), ScriptedSocketFactory(ScriptedJsonSocket(GREETING, ::answer)))
        a.attach(rt); b.attach(rt)
        a.start(backgroundScope); b.start(backgroundScope)
        runCurrent()
        assertEquals(2, rt.states.entityIds("switch").size)
        b.stop()
        runCurrent()
        assertTrue(rt.services.has("switch", "turn_on"), "stopping one integration keeps the other's services")
    }

    @Test fun valueEventsUpdateStateAndNodeAddedResyncsOnce() = runTest {
        val socket = ScriptedJsonSocket(GREETING, ::answer)
        val rt = attach(ZwaveIntegration(config(), DebugLogger(), ScriptedSocketFactory(socket)))
        val plug = rt.states.entityIds("switch").single()
        socket.push("""{"type":"event","event":{"source":"node","event":"value updated","nodeId":2,"args":{"commandClass":37,"endpoint":0,"property":"currentValue","newValue":true}}}""")
        runCurrent()
        advanceTimeBy(ZwaveIntegration.REBUILD_DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals("on", rt.states[plug]!!.state)

        // M7: a burst of structure events costs one start_listening, not one per event.
        val before = socket.sent.count { it.str("command") == "start_listening" }
        repeat(5) { socket.push("""{"type":"event","event":{"source":"controller","event":"node added","nodeId":${7 + it}}}""") }
        runCurrent()
        advanceTimeBy(ZwaveIntegration.RESYNC_DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(before + 1, socket.sent.count { it.str("command") == "start_listening" })
    }

    @Test fun resultsArriveEvenWhenTheEventQueueIsFull() = runTest {
        // M7: the pump never blocks on a full events channel, so a request issued while nobody drains events still completes.
        val socket = ScriptedJsonSocket(GREETING, ::answer)
        val zc = ZwaveClient(socket)
        backgroundScope.launch { zc.pump() }
        repeat(ZwaveClient.EVENT_QUEUE + 50) { socket.push("""{"type":"event","event":{"source":"node","event":"alive","nodeId":2}}""") }
        runCurrent()
        zc.request("initialize")
        assertTrue(zc.takeDropped(), "overflowing events are dropped and flagged for a resync")
    }

    @Test fun s2InclusionGrantsClassesAndEntersThePinWithATimeout() = runTest {
        val socket = ScriptedJsonSocket(GREETING, ::answer)
        val z = ZwaveIntegration(config(), DebugLogger(), ScriptedSocketFactory(socket))
        attach(z)
        z.runAction("start_inclusion", buildJsonObject { put("dsk_pin", "12345") })
        socket.push("""{"type":"event","event":{"source":"controller","event":"grant security classes","requested":{"securityClasses":[0,1,2],"clientSideAuth":false}}}""")
        runCurrent()
        val grant = socket.sent.last { it.str("command") == "controller.grant_security_classes" }.obj("inclusionGrant")!!
        assertEquals("[0,1,2]", grant["securityClasses"].toString().replace(" ", ""))
        socket.push("""{"type":"event","event":{"source":"controller","event":"validate dsk and enter pin","dsk":"12345-67890-11111-22222-33333-44444-55555-66666"}}""")
        runCurrent()
        assertEquals("12345", socket.sent.last { it.str("command") == "controller.validate_dsk_and_enter_pin" }.str("pin"))

        // Without a PIN the controller waits; the admin can supply it, otherwise the inclusion is aborted after the timeout.
        z.runAction("start_inclusion", JsonObject(emptyMap()))
        socket.push("""{"type":"event","event":{"source":"controller","event":"validate dsk and enter pin","dsk":"54321-0"}}""")
        runCurrent()
        assertEquals(1, socket.sent.count { it.str("command") == "controller.validate_dsk_and_enter_pin" })
        advanceTimeBy(ZwaveIntegration.DSK_TIMEOUT_MS + 1)
        runCurrent()
        assertEquals("controller.stop_inclusion", socket.sent.last().str("command"))
        assertFailsWith<CommandFailedException> { z.runAction("enter_dsk_pin", buildJsonObject { put("dsk_pin", "12345") }) }
        assertFailsWith<CommandFailedException> { z.runAction("start_inclusion", buildJsonObject { put("dsk_pin", "abc") }) }
    }

    @Test fun inclusionAndExclusionAreAdminActions() = runTest {
        val socket = ScriptedJsonSocket(GREETING, ::answer)
        val z = ZwaveIntegration(config(), DebugLogger(), ScriptedSocketFactory(socket))
        attach(z)
        val out = z.runAction("start_inclusion", JsonObject(emptyMap()))
        assertEquals("true", out.str("ok"))
        assertEquals("0", socket.sent.last { it.str("command") == "controller.begin_inclusion" }.obj("options").str("strategy"))
        z.runAction("stop_exclusion", JsonObject(emptyMap()))
        assertEquals("controller.stop_exclusion", socket.sent.last().str("command"))
        assertNull(socket.sent.firstOrNull { it.str("command") == "node.set_value" })
    }

    @Test fun buildsTheWebSocketUrlFromOptions() {
        val factory = ScriptedSocketFactory(ScriptedJsonSocket(GREETING, ::answer))
        assertEquals("wss://zwave.local:3000/zwave", ZwaveIntegration(config(mapOf("scheme" to "wss", "path" to "/zwave")), DebugLogger(), factory).url)
        assertEquals("ws://zwave.local:3000/", ZwaveIntegration(config(), DebugLogger(), factory).url)
    }
}

