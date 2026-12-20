package com.homecore.smarthome.integration

import com.homecore.smarthome.automation.AutomationHarness
import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.integration.calendar.CalendarIntegration
import com.homecore.smarthome.integration.discovery.Mdns
import com.homecore.smarthome.integration.discovery.NativeDiscovery
import com.homecore.smarthome.integration.net.UdpReply
import com.homecore.smarthome.model.IntegrationKind
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.hours

class CalendarTriggerTest {
    // The harness starts 2026-12-20T10:00:00Z.
    private val ics = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n" +
        "BEGIN:VEVENT\r\nUID:a\r\nDTSTART:20261220T120000Z\r\nDTEND:20261220T130000Z\r\nSUMMARY:Dentist\r\nEND:VEVENT\r\n" +
        "BEGIN:VEVENT\r\nUID:b\r\nDTSTART:20261220T090000Z\r\nDTEND:20261220T100500Z\r\nSUMMARY:Earlier\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"

    private suspend fun harness(t: kotlinx.coroutines.test.TestScope): AutomationHarness {
        val h = AutomationHarness(t)
        val clock = object : Clock { override fun now(): Instant = h.clock.now() }
        val cal = CalendarIntegration(
            com.homecore.smarthome.model.IntegrationConfig("c1", IntegrationKind.CALENDAR, "Family", "x", 443, options = mapOf("url" to "https://e.com/f.ics", "mode" to "ical")),
            DebugLogger(), FakeNetHttp { _, _, _, _ -> reply(ics) }, { TimeZone.UTC }, clock,
        )
        cal.attach(h.runtime)
        cal.start(t.backgroundScope)
        h.start()
        return h
    }

    @Test fun startTriggerWithNegativeOffset() = runTest {
        val h = harness(this)
        val entity = h.runtime.states.entityIds("calendar").single()
        h.automation("""
            triggers:
              - trigger: calendar
                event: start
                entity_id: $entity
                offset: "-0:15:00"
            actions:
              - action: test.record
                data:
                  tag: "{{ trigger.calendar_event.summary }}|{{ trigger.event }}"
        """.trimIndent())
        h.advance(1.hours + 30.minutes)
        assertEquals(emptyList(), h.recorded())          // 11:30, trigger is at 11:45
        h.advance(20.minutes)
        assertEquals(listOf("Dentist|start"), h.recorded())
        h.advance(5.hours)
        assertEquals(1, h.recorded().size)               // once per event
    }

    @Test fun endTriggerFiresInOrder() = runTest {
        val h = harness(this)
        val entity = h.runtime.states.entityIds("calendar").single()
        h.automation("""
            triggers:
              - trigger: calendar
                event: end
                entity_id: $entity
            actions:
              - action: test.record
                data:
                  tag: "{{ trigger.calendar_event.summary }}"
        """.trimIndent())
        h.advance(4.hours)
        assertEquals(listOf("Earlier", "Dentist"), h.recorded())    // 10:05 and 13:00, both after attach at 10:00
    }
}

class DiscoveryAndRegistryTest {
    private fun name(n: String) = n.split('.').flatMap { l -> listOf(l.length.toByte()) + l.encodeToByteArray().toList() } + 0.toByte()
    private fun u16(v: Int) = listOf((v ushr 8).toByte(), v.toByte())
    private fun u32(v: Int) = u16(v ushr 16) + u16(v and 0xFFFF)
    private fun rr(n: String, type: Int, data: List<Byte>) = name(n) + u16(type) + u16(1) + u32(120) + u16(data.size) + data
    private fun txt(vararg kv: String) = kv.flatMap { listOf(it.length.toByte()) + it.encodeToByteArray().toList() }

    private fun mdnsPacket(type: String, instance: String, host: String, ip: List<Int>, port: Int, txt: List<Byte>) =
        (u16(0) + u16(0x8400) + u16(0) + u16(4) + u16(0) + u16(0) + rr(type, 12, name("$instance.$type")) +
            rr("$instance.$type", 33, u16(0) + u16(0) + u16(port) + name(host)) + rr("$instance.$type", 16, txt) + rr(host, 1, ip.map { it.toByte() })).toByteArray()

    @Test fun discoversHueCastAndSonos() = runTest {
        val hue = mdnsPacket("_hue._tcp.local", "Philips Hue - 1A2B3C", "hue.local", listOf(10, 0, 0, 7), 443, txt("bridgeid=001788FFFE1A2B3C"))
        val cast = mdnsPacket("_googlecast._tcp.local", "Chromecast-abc", "cc.local", listOf(10, 0, 0, 8), 8009, txt("id=abc123", "fn=Living room TV", "md=Chromecast"))
        val sonosReply = "HTTP/1.1 200 OK\r\nST: urn:schemas-upnp-org:device:ZonePlayer:1\r\nLOCATION: http://10.0.0.9:1400/xml/device_description.xml\r\nUSN: uuid:RINCON_X::urn:schemas-upnp-org:device:ZonePlayer:1\r\n\r\n"
        val sent = mutableListOf<Pair<String, Int>>()
        val exchange: suspend (ByteArray, String, Int, Long) -> List<UdpReply> = { _, host, port, _ ->
            sent += host to port
            when (port) { 5353 -> listOf(UdpReply("10.0.0.7", hue), UdpReply("10.0.0.8", cast)); else -> if (host == "239.255.255.250") listOf(UdpReply("10.0.0.9", sonosReply.encodeToByteArray())) else emptyList() }
        }
        val http = FakeNetHttp { _, url, _, _ ->
            if (url.endsWith("device_description.xml")) reply("<root><device><UDN>uuid:RINCON_X</UDN><roomName>Den</roomName><modelName>Sonos Five</modelName></device></root>") else reply("[]", 404)
        }
        val found = NativeDiscovery.discover(http, 10, cloudFallback = false, exchange = exchange).associateBy { it.kind }
        assertEquals("10.0.0.7", found[IntegrationKind.HUE]!!.host); assertEquals("001788FFFE1A2B3C", found[IntegrationKind.HUE]!!.uniqueId)
        assertEquals("Living room TV", found[IntegrationKind.CAST]!!.label); assertEquals(8009, found[IntegrationKind.CAST]!!.port)
        assertEquals("Den", found[IntegrationKind.SONOS]!!.label); assertEquals("sonos://RINCON_X", found[IntegrationKind.SONOS]!!.id)
        assertTrue(sent.any { it.second == 5353 } && sent.any { it.second == 1900 })
        assertTrue(http.requests.none { it.url.contains("meethue") })
    }

    @Test fun meetHueFallbackOnlyPrivateAddresses() = runTest {
        val http = FakeNetHttp { _, url, _, _ -> if ("meethue" in url) reply("""[{"id":"ABC","internalipaddress":"192.168.1.5","port":443},{"id":"EVIL","internalipaddress":"8.8.8.8"}]""") else reply("", 404) }
        val found = NativeDiscovery.discover(http, 10, cloudFallback = true, exchange = { _, _, _, _ -> emptyList() })
        assertEquals(listOf("192.168.1.5"), found.map { it.host })
        assertTrue(NativeDiscovery.discover(http, 10, cloudFallback = false, exchange = { _, _, _, _ -> emptyList() }).isEmpty())
    }

    @Test fun scopedServicesPartitionEntitiesAndReturnResponses() = runTest {
        val rt = EntityRuntime()
        val seenA = mutableListOf<List<String>>()
        val unregister = rt.services.registerScoped("test", "echo", { it.startsWith("test.a") }) { c -> seenA += c.entityIds; c.entityIds.associateWith { JsonPrimitive("A:$it") } }
        val seenDefault = mutableListOf<List<String>>()
        rt.services.register("test", "echo") { c -> seenDefault += c.entityIds }
        rt.states.set("test.a1", "x"); rt.states.set("test.b1", "x")
        val r = rt.services.callWithResponse("test", "echo", JsonObject(emptyMap()), ServiceTarget.entities("test.a1", "test.b1")).getOrThrow()!!
        assertEquals(listOf(listOf("test.a1")), seenA); assertEquals(listOf(listOf("test.b1")), seenDefault)
        assertEquals("A:test.a1", (r["test.a1"] as JsonPrimitive).content)
        unregister()
        rt.services.call("test", "echo", JsonObject(emptyMap()), ServiceTarget.entities("test.a1"))
        assertEquals(1, seenA.size)
        assertTrue(rt.services.call("nope", "x").isFailure)
    }
}
