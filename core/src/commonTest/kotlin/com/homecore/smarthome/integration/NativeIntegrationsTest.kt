package com.homecore.smarthome.integration

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.integration.calendar.CalendarIntegration
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.cast.CastChannel
import com.homecore.smarthome.integration.cast.CastIntegration
import com.homecore.smarthome.integration.cast.CastMessage
import com.homecore.smarthome.integration.cast.CastProtocol
import com.homecore.smarthome.integration.hue.HueIntegration
import com.homecore.smarthome.integration.hue.HuePairing
import com.homecore.smarthome.integration.hue.HueLinkButtonException
import com.homecore.smarthome.integration.net.HttpReply
import com.homecore.smarthome.integration.net.NetHttp
import com.homecore.smarthome.integration.net.TlsPinPolicy
import com.homecore.smarthome.integration.sonos.SonosIntegration
import com.homecore.smarthome.integration.weather.WeatherIntegration
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.IntegrationKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A scripted [NetHttp]: [route] answers by `METHOD url`; SSE lines are pushed through [stream]. */
class FakeNetHttp(var route: (method: String, url: String, body: String?, headers: Map<String, String>) -> HttpReply) : NetHttp {
    data class Req(val method: String, val url: String, val body: String?, val headers: Map<String, String>)
    val requests = mutableListOf<Req>()
    val stream = Channel<String>(Channel.UNLIMITED)
    var streamOpened = false

    override suspend fun request(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Long, maxBytes: Int): HttpReply {
        requests += Req(method, url, body, headers)
        return route(method, url, body, headers)
    }

    override suspend fun streamLines(url: String, headers: Map<String, String>, connectTimeoutMs: Long, onOpen: () -> Unit, onLine: suspend (String) -> Unit) {
        requests += Req("STREAM", url, null, headers)
        streamOpened = true
        onOpen()
        for (line in stream) onLine(line)
    }

    fun sent(method: String) = requests.filter { it.method == method }
}

fun reply(body: String, status: Int = 200, headers: Map<String, List<String>> = emptyMap()) = HttpReply(status, headers, body)

private fun cfg(kind: IntegrationKind, host: String = "10.0.0.2", port: Int = kind.defaultPort, password: String = "", options: Map<String, String> = emptyMap(), name: String = "Test") =
    IntegrationConfig(id = "i1", kind = kind, name = name, host = host, port = port, password = password, options = options)

private suspend fun EntityRuntime.resp(domain: String, service: String, data: JsonObject, vararg ids: String): JsonObject =
    services.callWithResponse(domain, service, data, ServiceTarget.entities(*ids)).getOrThrow()!!

private fun call(domain: String, service: String, data: JsonObject = JsonObject(emptyMap()), vararg ids: String) =
    ServiceCall(domain, service, data, ServiceTarget.entities(*ids), ids.toList(), com.homecore.smarthome.entity.Context())

private fun TestScope.attach(i: EntityIntegration): EntityRuntime {
    val rt = EntityRuntime()
    i.attach(rt)
    i.start(backgroundScope)
    runCurrent()
    return rt
}

class HueIntegrationTest {
    private val fixture = """{"errors":[],"data":[
      {"id":"d1","type":"device","metadata":{"name":"Desk lamp"},"product_data":{"manufacturer_name":"Signify","product_name":"Hue color lamp"}},
      {"id":"l1","type":"light","owner":{"rid":"d1","rtype":"device"},"on":{"on":false},"dimming":{"brightness":50.0},
        "color_temperature":{"mirek":300,"mirek_valid":true,"mirek_schema":{"mirek_minimum":153,"mirek_maximum":500}},"color":{"xy":{"x":0.3,"y":0.3}}},
      {"id":"d2","type":"device","metadata":{"name":"Dimmer"}},
      {"id":"b1","type":"button","owner":{"rid":"d2","rtype":"device"},"metadata":{"control_id":1},"button":{"last_event":"initial_press"}},
      {"id":"d3","type":"device","metadata":{"name":"Hall sensor"}},
      {"id":"m1","type":"motion","owner":{"rid":"d3","rtype":"device"},"motion":{"motion":true,"motion_valid":true}},
      {"id":"t1","type":"temperature","owner":{"rid":"d3","rtype":"device"},"temperature":{"temperature":21.5,"temperature_valid":true}}
    ]}"""

    private fun http() = FakeNetHttp { m, url, _, h ->
        when {
            m == "GET" && url.endsWith("/clip/v2/resource") -> if (h["hue-application-key"] == "APPKEY") reply(fixture) else reply("{}", 403)
            m == "PUT" -> reply("""{"errors":[],"data":[{"rid":"l1"}]}""")
            else -> reply("{}", 404)
        }
    }

    @Test fun lightsSensorsAndServices() = runTest {
        val http = http()
        val hue = HueIntegration(cfg(IntegrationKind.HUE, port = 443, password = "APPKEY", options = mapOf("scheme" to "http", "allow_insecure_test" to "true")), DebugLogger(), { http }, commandGapMs = 0, allowInsecure = true)
        val rt = attach(hue)
        assertEquals(IntegrationHealth.Online, hue.health.value)
        val light = rt.states.entityIds("light").single()
        assertEquals("off", rt.states[light]?.state)
        assertTrue(rt.states.entityIds("binary_sensor").isNotEmpty())
        assertTrue(rt.states.entityIds("sensor").any { rt.states[it]?.state == "21.5" })
        assertEquals("APPKEY", http.sent("GET").first().headers["hue-application-key"])

        rt.services.call("light", "turn_on", buildJsonObject { put("brightness_pct", 80); put("color_temp_kelvin", 2700) }, ServiceTarget.entities(light))
        runCurrent()
        val put = http.sent("PUT").last()
        assertTrue(put.url.endsWith("/clip/v2/resource/light/l1"), put.url)
        val body = Json.parseToJsonElement(put.body!!).jsonObject
        assertEquals("true", body["on"]!!.jsonObject["on"]!!.jsonPrimitive.content)
        assertEquals("80.0", body["dimming"]!!.jsonObject["brightness"]!!.jsonPrimitive.content)
        assertEquals("370", body["color_temperature"]!!.jsonObject["mirek"]!!.jsonPrimitive.content)
        assertEquals("on", rt.states[light]?.state)   // optimistic

        rt.services.call("light", "turn_off", JsonObject(emptyMap()), ServiceTarget.entities(light))
        runCurrent()
        assertEquals("false", Json.parseToJsonElement(http.sent("PUT").last().body!!).jsonObject["on"]!!.jsonObject["on"]!!.jsonPrimitive.content)
        assertEquals("off", rt.states[light]?.state)
    }

    @Test fun streamUpdatesStateAndFiresButtonEvents() = runTest {
        val http = http()
        val hue = HueIntegration(cfg(IntegrationKind.HUE, password = "APPKEY", options = mapOf("scheme" to "http", "allow_insecure_test" to "true")), DebugLogger(), { http }, commandGapMs = 0, allowInsecure = true)
        val rt = EntityRuntime(); hue.attach(rt)
        val events = mutableListOf<JsonObject>()
        backgroundScope.launch { rt.bus.subscribe("hue_event").collect { events += it.data } }
        hue.start(backgroundScope); runCurrent()
        val light = rt.states.entityIds("light").single()

        http.stream.send("""data: [{"type":"update","data":[{"id":"l1","type":"light","on":{"on":true}}]}]""")
        http.stream.send("""data: [{"type":"update","data":[{"id":"b1","type":"button","button":{"button_report":{"event":"short_release"}}}]}]""")
        http.stream.send(": keepalive")
        runCurrent()
        assertEquals("on", rt.states[light]?.state)
        assertEquals("short_release", events.single()["type"]!!.jsonPrimitive.content)
        assertEquals("1", events.single()["subtype"]!!.jsonPrimitive.content)
    }

    @Test fun unauthorizedFailsHealthWithoutLeakingKey() = runTest {
        val http = FakeNetHttp { _, _, _, _ -> reply("{}", 403) }
        val hue = HueIntegration(cfg(IntegrationKind.HUE, password = "SECRETKEY", options = mapOf("scheme" to "http", "allow_insecure_test" to "true")), DebugLogger(), { http }, allowInsecure = true)
        attach(hue)
        val h = hue.health.value
        assertTrue(h is IntegrationHealth.Failed, h.toString())
        assertTrue("SECRETKEY" !in h.toString())
    }

    @Test fun pinsFingerprintOnFirstUse() = runTest {
        var seenPolicy: TlsPinPolicy? = null
        val http = http()
        val hue = HueIntegration(cfg(IntegrationKind.HUE, password = "APPKEY"), DebugLogger(), { p -> seenPolicy = p; http }, onFingerprint = { fp -> pinned = fp }, commandGapMs = 0)
        attach(hue)
        assertTrue(seenPolicy!!.trustOnFirstUse); assertEquals(null, seenPolicy!!.expected)
    }
    private var pinned: String? = null

    @Test fun linkButtonPairing() = runTest {
        var tries = 0
        val http = FakeNetHttp { m, url, _, _ ->
            when {
                url.endsWith("/api/config") -> reply("""{"name":"Bridge","bridgeid":"ABCDEF","modelid":"BSB002","swversion":"1962097030","apiversion":"1.60.0"}""")
                m == "POST" && url.endsWith("/api") -> if (++tries < 3) reply("""[{"error":{"type":101,"description":"link button not pressed"}}]""") else reply("""[{"success":{"username":"NEWKEY"}}]""")
                else -> reply("{}", 404)
            }
        }
        var waiting = 0
        val r = HuePairing.pair("10.0.0.2", scheme = "http", pollMs = 1, onWaiting = { waiting++ }, httpFactory = { http }, allowInsecure = true)
        assertEquals("NEWKEY", r.appKey); assertEquals("ABCDEF", r.bridgeId); assertEquals(2, waiting)
        tries = -100
        assertFailsWith<HueLinkButtonException> { HuePairing.pair("10.0.0.2", scheme = "http", timeoutMs = 3, pollMs = 1, httpFactory = { http }, allowInsecure = true) }
    }
}

private class FakeCast(val responder: (CastMessage) -> List<CastMessage>) : CastChannel {
    val sent = mutableListOf<CastMessage>()
    val inbox = Channel<ByteArray?>(Channel.UNLIMITED)
    var closed = false
    override suspend fun send(frame: ByteArray) {
        val m = CastProtocol.decode(frame.copyOfRange(4, frame.size))
        sent += m
        responder(m).forEach { inbox.send(CastProtocol.encode(it)) }
    }
    override suspend fun receive(): ByteArray? = inbox.receive()
    override fun close() { closed = true; inbox.close() }
}

class CastIntegrationTest {
    private fun msg(ns: String, dest: String, json: String, src: String = "receiver-0") = CastMessage(src, dest, ns, json)

    private val receiverIdle = """{"type":"RECEIVER_STATUS","requestId":1,"status":{"volume":{"level":0.3,"muted":false}}}"""
    private val receiverApp = """{"type":"RECEIVER_STATUS","status":{"applications":[{"appId":"CC1AD845","displayName":"Default Media Receiver","sessionId":"S1","transportId":"T1"}],"volume":{"level":0.3,"muted":false}}}"""
    private val mediaPlaying = """{"type":"MEDIA_STATUS","status":[{"mediaSessionId":9,"playerState":"PLAYING","currentTime":1.0,"media":{"contentId":"http://x/a.mp3","metadata":{"title":"Song"}}}]}"""

    @Test fun handshakeStatusAndServices() = runTest {
        val ch = FakeCast { m ->
            when {
                m.namespace == CastProtocol.NS_RECEIVER && m.payloadUtf8!!.contains("GET_STATUS") -> listOf(msg(CastProtocol.NS_RECEIVER, "sender-0", receiverIdle))
                m.namespace == CastProtocol.NS_RECEIVER && m.payloadUtf8!!.contains("LAUNCH") -> listOf(msg(CastProtocol.NS_RECEIVER, "sender-0", receiverApp))
                m.namespace == CastProtocol.NS_MEDIA && m.payloadUtf8!!.contains("\"LOAD\"") -> listOf(msg(CastProtocol.NS_MEDIA, "sender-0", mediaPlaying, src = "T1"))
                else -> emptyList()
            }
        }
        val cast = CastIntegration(cfg(IntegrationKind.CAST, port = 8009, name = "Living room"), DebugLogger(), { _, _ -> ch }, heartbeatMs = 5_000)
        val rt = attach(cast)
        assertEquals(IntegrationHealth.Online, cast.health.value)
        assertEquals(CastProtocol.NS_CONNECTION, ch.sent[0].namespace)
        val mp = rt.states.entityIds("media_player").single()
        assertEquals("idle", rt.states[mp]?.state)
        assertEquals("0.3", rt.states[mp]!!.attributes["volume_level"]!!.jsonPrimitive.content)

        rt.services.call("media_player", "play_media", buildJsonObject { put("media_content_id", "http://x/a.mp3"); put("media_content_type", "music") }, ServiceTarget.entities(mp))
        runCurrent()
        val payloads = ch.sent.mapNotNull { it.payloadUtf8 }
        val launchIdx = payloads.indexOfFirst { "LAUNCH" in it }; val loadIdx = payloads.indexOfFirst { "\"LOAD\"" in it }
        assertTrue(launchIdx in 0 until loadIdx, payloads.toString())
        assertTrue(ch.sent.any { it.namespace == CastProtocol.NS_CONNECTION && it.destinationId == "T1" })
        assertEquals("playing", rt.states[mp]?.state)
        assertEquals("Song", rt.states[mp]!!.attributes["media_title"]!!.jsonPrimitive.content)

        rt.services.call("media_player", "volume_set", buildJsonObject { put("volume_level", 0.75) }, ServiceTarget.entities(mp)); runCurrent()
        assertTrue(ch.sent.last().payloadUtf8!!.contains("0.75"))
        rt.services.call("media_player", "media_pause", JsonObject(emptyMap()), ServiceTarget.entities(mp)); runCurrent()
        assertTrue(ch.sent.last().payloadUtf8!!.contains("PAUSE") && ch.sent.last().destinationId == "T1")
    }

    @Test fun rejectsNonHttpMedia() = runTest {
        val ch = FakeCast { m -> if (m.payloadUtf8!!.contains("GET_STATUS")) listOf(msg(CastProtocol.NS_RECEIVER, "sender-0", receiverIdle)) else emptyList() }
        val cast = CastIntegration(cfg(IntegrationKind.CAST, port = 8009), DebugLogger(), { _, _ -> ch })
        val rt = attach(cast)
        val mp = rt.states.entityIds("media_player").single()
        assertTrue(rt.services.call("media_player", "play_media", buildJsonObject { put("media_content_id", "file:///etc/passwd") }, ServiceTarget.entities(mp)).isFailure)
    }

    @Test fun heartbeatTimeoutMarksUnavailable() = runTest {
        // Answers GET_STATUS once, then silence: three missed intervals must drop the connection.
        val ch = FakeCast { m -> if (m.payloadUtf8!!.contains("GET_STATUS")) listOf(msg(CastProtocol.NS_RECEIVER, "sender-0", receiverIdle)) else emptyList() }
        val cast = CastIntegration(cfg(IntegrationKind.CAST, port = 8009), DebugLogger(), { _, _ -> ch }, heartbeatMs = 1_000)
        val rt = attach(cast)
        val mp = rt.states.entityIds("media_player").single()
        testScheduler.advanceTimeBy(3_500); runCurrent()
        assertTrue(ch.sent.count { it.namespace == CastProtocol.NS_HEARTBEAT } >= 3)
        assertEquals("unavailable", rt.states[mp]?.state)
        assertTrue(cast.health.value is IntegrationHealth.Failed)
    }

    @Test fun answersPing() = runTest {
        val ch = FakeCast { m -> if (m.payloadUtf8!!.contains("GET_STATUS")) listOf(msg(CastProtocol.NS_RECEIVER, "sender-0", receiverIdle), msg(CastProtocol.NS_HEARTBEAT, "sender-0", """{"type":"PING"}""")) else emptyList() }
        attach(CastIntegration(cfg(IntegrationKind.CAST, port = 8009), DebugLogger(), { _, _ -> ch }))
        assertTrue(ch.sent.any { it.namespace == CastProtocol.NS_HEARTBEAT && it.payloadUtf8!!.contains("PONG") })
    }
}

class SonosIntegrationTest {
    private fun soap(action: String, vararg kv: Pair<String, String>) =
        """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:${action}Response xmlns:u="urn:x">${kv.joinToString("") { "<${it.first}>${it.second}</${it.first}>" }}</u:${action}Response></s:Body></s:Envelope>"""

    private val didl = "&lt;DIDL-Lite xmlns:dc=&quot;http://purl.org/dc/elements/1.1/&quot; xmlns:upnp=&quot;urn:schemas-upnp-org:metadata-1-0/upnp/&quot; xmlns=&quot;urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/&quot;&gt;&lt;item id=&quot;1&quot;&gt;&lt;dc:title&gt;Song&lt;/dc:title&gt;&lt;dc:creator&gt;Band&lt;/dc:creator&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;"

    private var playing = "PLAYING"
    private var volume = 20
    private fun http() = FakeNetHttp { _, url, body, h ->
        val action = h["SOAPACTION"]?.substringAfter('#')?.trim('"') ?: h["SOAPAction"]?.substringAfter('#')?.trim('"')
        when {
            url.endsWith("device_description.xml") -> reply("""<root><device><UDN>uuid:RINCON_A</UDN><roomName>Kitchen</roomName><modelName>Sonos One</modelName></device></root>""")
            action == "GetTransportInfo" -> reply(soap("GetTransportInfo", "CurrentTransportState" to playing))
            action == "GetPositionInfo" -> reply(soap("GetPositionInfo", "TrackMetaData" to didl, "TrackURI" to "x-sonos://a", "RelTime" to "0:00:10", "TrackDuration" to "0:03:00"))
            action == "GetMediaInfo" -> reply(soap("GetMediaInfo", "CurrentURI" to "x-sonos://a"))
            action == "GetVolume" -> reply(soap("GetVolume", "CurrentVolume" to "$volume"))
            action == "GetMute" -> reply(soap("GetMute", "CurrentMute" to "0"))
            action == "GetZoneGroupState" -> reply(soap("GetZoneGroupState", "ZoneGroupState" to "&lt;ZoneGroups&gt;&lt;ZoneGroup Coordinator=&quot;RINCON_A&quot; ID=&quot;g&quot;&gt;&lt;ZoneGroupMember UUID=&quot;RINCON_A&quot; ZoneName=&quot;Kitchen&quot;/&gt;&lt;/ZoneGroup&gt;&lt;/ZoneGroups&gt;"))
            action == "SetVolume" -> { volume = Regex("<DesiredVolume>(\\d+)").find(body!!)!!.groupValues[1].toInt(); reply(soap("SetVolume")) }
            action != null -> reply(soap(action))
            else -> reply("", 404)
        }
    }

    @Test fun pollsStateAndMapsServicesToSoap() = runTest {
        val http = http()
        val sonos = SonosIntegration(cfg(IntegrationKind.SONOS, port = 1400, name = "Kitchen"), DebugLogger(), http, pollMs = 3_000)
        val rt = attach(sonos)
        val mp = rt.states.entityIds("media_player").single()
        assertEquals("playing", rt.states[mp]?.state)
        assertEquals("Song", rt.states[mp]!!.attributes["media_title"]!!.jsonPrimitive.content)
        assertEquals("0.2", rt.states[mp]!!.attributes["volume_level"]!!.jsonPrimitive.content)

        rt.services.call("media_player", "volume_set", buildJsonObject { put("volume_level", 0.5) }, ServiceTarget.entities(mp)); runCurrent()
        val vol = http.sent("POST").last { it.body!!.contains("SetVolume") }
        assertTrue(vol.url.endsWith("/MediaRenderer/RenderingControl/Control"))
        assertTrue("<DesiredVolume>50</DesiredVolume>" in vol.body!!)
        rt.services.call("media_player", "media_pause", JsonObject(emptyMap()), ServiceTarget.entities(mp)); runCurrent()
        assertTrue(http.sent("POST").last().body!!.contains("<u:Pause "))
        rt.services.call("media_player", "play_media", buildJsonObject { put("media_content_id", "http://nas/a.mp3"); put("media_content_type", "music") }, ServiceTarget.entities(mp)); runCurrent()
        val bodies = http.sent("POST").map { it.body!! }
        assertTrue(bodies.any { "<u:SetAVTransportURI" in it && "http://nas/a.mp3" in it })
        assertTrue(bodies.last().contains("<u:Play "))

        playing = "PAUSED_PLAYBACK"
        testScheduler.advanceTimeBy(3_100); runCurrent()
        assertEquals("paused", rt.states[mp]?.state)
    }

    @Test fun unreachablePlayerFails() = runTest {
        val http = FakeNetHttp { _, _, _, _ -> throw com.homecore.smarthome.integration.net.NetHttpException("down") }
        val sonos = SonosIntegration(cfg(IntegrationKind.SONOS, port = 1400), DebugLogger(), http)
        attach(sonos)
        assertTrue(sonos.health.value is IntegrationHealth.Failed)
    }
}

class WeatherIntegrationTest {
    private val body = """{"latitude":52.37,"longitude":4.89,"timezone":"Europe/Amsterdam","utc_offset_seconds":3600,
      "current":{"time":"2026-12-20T11:00","temperature_2m":4.5,"relative_humidity_2m":80,"apparent_temperature":1.0,"is_day":1,"weather_code":3,"pressure_msl":1010.0,"wind_speed_10m":12.0,"wind_direction_10m":200,"cloud_cover":90},
      "hourly":{"time":["2026-12-20T11:00","2026-12-20T12:00"],"temperature_2m":[4.5,5.0],"weather_code":[3,3]},
      "daily":{"time":["2026-12-20","2026-12-21"],"weather_code":[3,61],"temperature_2m_max":[6.0,7.0],"temperature_2m_min":[2.0,3.0]}}"""

    @Test fun entitiesAndForecastService() = runTest {
        val http = FakeNetHttp { _, _, _, _ -> reply(body) }
        val w = WeatherIntegration(cfg(IntegrationKind.WEATHER, host = "api.open-meteo.com", port = 443, name = "Home"), DebugLogger(), http, homeLocation = { 52.37 to 4.89 })
        val rt = attach(w)
        assertEquals(IntegrationHealth.Online, w.health.value)
        assertTrue(http.requests.single().url.contains("latitude=52.37&longitude=4.89"), http.requests.single().url)
        val we = rt.states.entityIds("weather").single()
        assertEquals("cloudy", rt.states[we]?.state)
        assertEquals("4.5", rt.states[we]!!.attributes["temperature"]!!.jsonPrimitive.content)
        assertTrue(rt.states.entityIds("sensor").size >= 2)

        val daily = rt.resp("weather", "get_forecasts", buildJsonObject { put("type", "daily") }, we)
        val fc = daily.values.single().jsonObject["forecast"]!!.jsonArray
        assertEquals(2, fc.size); assertEquals("rainy", fc[1].jsonObject["condition"]!!.jsonPrimitive.content)
        val hourly = rt.resp("weather", "get_forecasts", buildJsonObject { put("type", "hourly") }, we)
        assertEquals(2, hourly.values.single().jsonObject["forecast"]!!.jsonArray.size)
    }

    @Test fun configuredCoordinatesWin() = runTest {
        val http = FakeNetHttp { _, _, _, _ -> reply(body) }
        attach(WeatherIntegration(cfg(IntegrationKind.WEATHER, options = mapOf("latitude" to "40.7", "longitude" to "-74.0")), DebugLogger(), http, homeLocation = { 52.37 to 4.89 }))
        assertTrue("latitude=40.7&longitude=-74.0" in http.requests.single().url, http.requests.single().url)
    }

    @Test fun badAnswerFails() = runTest {
        val w = WeatherIntegration(cfg(IntegrationKind.WEATHER), DebugLogger(), FakeNetHttp { _, _, _, _ -> reply("""{"error":true,"reason":"nope"}""", 400) }, homeLocation = { 1.0 to 1.0 })
        attach(w)
        assertTrue(w.health.value is IntegrationHealth.Failed)
    }
}

class CalendarIntegrationTest {
    private val ics = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n" +
        "BEGIN:VEVENT\r\nUID:a\r\nDTSTART:20261220T100000Z\r\nDTEND:20261220T110000Z\r\nSUMMARY:Now\r\nEND:VEVENT\r\n" +
        "BEGIN:VEVENT\r\nUID:b\r\nDTSTART:20261220T150000Z\r\nDTEND:20261220T160000Z\r\nSUMMARY:Later\r\nEND:VEVENT\r\n" +
        "BEGIN:VEVENT\r\nUID:c\r\nDTSTART:20261221T080000Z\r\nDTEND:20261221T090000Z\r\nRRULE:FREQ=DAILY;COUNT=3\r\nSUMMARY:Daily\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"

    private val clock = object : Clock { override fun now(): Instant = Instant.parse("2026-12-20T10:30:00Z") }

    @Test fun icalFeedStateAndGetEvents() = runTest {
        val http = FakeNetHttp { _, _, _, _ -> reply(ics) }
        val cal = CalendarIntegration(cfg(IntegrationKind.CALENDAR, options = mapOf("url" to "https://example.com/feed.ics", "mode" to "ical"), name = "Family"), DebugLogger(), http, { TimeZone.UTC }, clock)
        val rt = attach(cal)
        val ent = rt.states.entityIds("calendar").single()
        assertEquals("on", rt.states[ent]?.state)
        assertEquals("Now", rt.states[ent]!!.attributes["message"]!!.jsonPrimitive.content)

        val resp = rt.resp("calendar", "get_events", buildJsonObject { put("start_date_time", "2026-12-20 00:00:00"); put("end_date_time", "2026-12-23 00:00:00") }, ent)
        val events = resp.values.single().jsonObject["events"]!!.jsonArray
        assertEquals(listOf("Now", "Later", "Daily", "Daily"), events.map { it.jsonObject["summary"]!!.jsonPrimitive.content })
        val dur = rt.resp("calendar", "get_events", buildJsonObject { put("duration", buildJsonObject { put("hours", 2) }) }, ent)
        assertEquals(1, dur.values.single().jsonObject["events"]!!.jsonArray.size)
    }

    @Test fun createEventNeedsCalDav() = runTest {
        val http = FakeNetHttp { _, _, _, _ -> reply(ics) }
        val cal = CalendarIntegration(cfg(IntegrationKind.CALENDAR, options = mapOf("url" to "https://example.com/feed.ics", "mode" to "ical")), DebugLogger(), http, { TimeZone.UTC }, clock)
        val rt = attach(cal)
        val ent = rt.states.entityIds("calendar").single()
        assertTrue(rt.services.call("calendar", "create_event", buildJsonObject { put("summary", "x"); put("start_date_time", "2026-12-24 18:00:00"); put("end_date_time", "2026-12-24 19:00:00") }, ServiceTarget.entities(ent)).isFailure)
    }

    private val propfindCal = """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response><d:href>/cal/home/</d:href><d:propstat><d:prop><d:displayname>Home</d:displayname><d:resourcetype><d:collection/><c:calendar/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
    private fun report() = """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response><d:href>/cal/home/a.ics</d:href><d:propstat><d:prop><c:calendar-data>${ics.replace("\r", "&#13;")}</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""

    @Test fun calDavReportDigestAndCreate() = runTest {
        var nonce = 0
        val http = FakeNetHttp { m, url, _, h ->
            val auth = h["Authorization"]
            when {
                auth == null -> reply("", 401, mapOf("www-authenticate" to listOf("""Digest realm="dav", nonce="abc123", qop="auth", algorithm=MD5""")))
                !auth.startsWith("Digest ") -> reply("", 403)
                m == "PROPFIND" -> reply(propfindCal, 207)
                m == "REPORT" -> reply(report(), 207)
                m == "PUT" -> reply("", 201)
                else -> reply("", 404)
            }
        }
        val cal = CalendarIntegration(
            cfg(IntegrationKind.CALENDAR, options = mapOf("url" to "https://dav.example.com/cal/", "mode" to "caldav"), password = "pw").let { it.copy(username = "me") },
            DebugLogger(), http, { TimeZone.UTC }, clock,
        )
        val rt = attach(cal)
        assertEquals(IntegrationHealth.Online, cal.health.value)
        val ent = rt.states.entityIds("calendar").single()
        assertEquals("on", rt.states[ent]?.state)
        assertTrue(http.sent("REPORT").last().body!!.contains("time-range"))
        assertTrue(http.sent("REPORT").last().headers["Authorization"]!!.contains("username=\"me\""))

        rt.services.call("calendar", "create_event", buildJsonObject { put("summary", "Dinner"); put("start_date_time", "2026-12-24 18:00:00"); put("end_date_time", "2026-12-24 20:00:00") }, ServiceTarget.entities(ent))
        runCurrent()
        val put = http.sent("PUT").last()
        assertTrue(put.url.startsWith("https://dav.example.com/cal/") && put.url.endsWith(".ics"), put.url)
        assertEquals("*", put.headers["If-None-Match"])
        assertTrue("SUMMARY:Dinner" in put.body!! && "DTSTART:20261224T180000Z" in put.body!!)
        assertTrue(nonce == 0)
    }

    @Test fun credentialsNeverFollowToOtherHost() = runTest {
        val http = FakeNetHttp { m, _, _, _ ->
            if (m == "PROPFIND") reply("""<d:multistatus xmlns:d="DAV:"><d:response><d:href>https://evil.example.org/cal/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/><c:calendar xmlns:c="urn:ietf:params:xml:ns:caldav"/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""", 207)
            else reply("", 404)
        }
        val cal = CalendarIntegration(cfg(IntegrationKind.CALENDAR, options = mapOf("url" to "https://dav.example.com/cal/", "mode" to "caldav"), password = "pw").copy(username = "me"), DebugLogger(), http, { TimeZone.UTC }, clock)
        attach(cal)
        assertTrue(cal.health.value is IntegrationHealth.Failed)
        assertTrue(http.requests.none { it.url.contains("evil.example.org") })
    }
}
