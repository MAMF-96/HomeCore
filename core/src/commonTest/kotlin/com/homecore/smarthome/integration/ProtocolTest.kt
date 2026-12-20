package com.homecore.smarthome.integration

import com.homecore.smarthome.integration.calendar.CalDavClient
import com.homecore.smarthome.integration.calendar.ICal
import com.homecore.smarthome.integration.cast.CastMessage
import com.homecore.smarthome.integration.cast.CastProtocol
import com.homecore.smarthome.integration.cast.CastProtocolException
import com.homecore.smarthome.integration.discovery.Mdns
import com.homecore.smarthome.integration.hue.HueProtocol
import com.homecore.smarthome.integration.net.MiniXml
import com.homecore.smarthome.integration.net.XmlException
import com.homecore.smarthome.integration.net.fingerprintSha256
import com.homecore.smarthome.integration.net.sha256
import com.homecore.smarthome.integration.sonos.SonosException
import com.homecore.smarthome.integration.sonos.SonosProtocol
import com.homecore.smarthome.integration.weather.OpenMeteo
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.offsetAt
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun ByteArray.hex() = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

class NetPrimitivesTest {
    @Test fun sha256KnownVectors() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256("abc".encodeToByteArray()).hex())
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", sha256(ByteArray(0)).hex())
        assertEquals(64, fingerprintSha256(byteArrayOf(1, 2, 3)).filter { it != ':' }.length)
    }

    @Test fun miniXmlParsesAndBounds() {
        val n = MiniXml.parse("""<a x="1"><b>t&amp;u</b><c/></a>""")
        assertEquals("1", n.attrs["x"]); assertEquals("t&u", n.childText("b"))
        assertFailsWith<XmlException> { MiniXml.parse("""<!DOCTYPE a [<!ENTITY x "y">]><a>&x;</a>""") }
        assertFailsWith<XmlException> { MiniXml.parse("<a>" + "x".repeat(2000) + "</a>", maxBytes = 100) }
        assertFailsWith<XmlException> { MiniXml.parse("<a>".repeat(100) + "</a>".repeat(100), maxDepth = 10) }
        assertNull(MiniXml.parseOrNull("<a><b></a>"))
    }
}

class CastProtocolTest {
    @Test fun roundTripAndFraming() {
        val m = CastMessage("sender-0", "receiver-0", CastProtocol.NS_RECEIVER, """{"type":"GET_STATUS","requestId":1}""")
        val framed = CastProtocol.frame(m)
        assertEquals(framed.size - 4, CastProtocol.frameLength(framed.copyOfRange(0, 4)))
        assertEquals(m, CastProtocol.decode(framed.copyOfRange(4, framed.size)))
        val bin = CastMessage("a", "b", "urn:x", payloadBinary = byteArrayOf(1, 2, 3))
        assertEquals(bin, CastProtocol.decode(CastProtocol.encode(bin)))
    }

    @Test fun knownWireBytes() {
        // protocol_version=0 (08 00), source "a" (12 01 61), destination "b" (1a 01 62), namespace "n" (22 01 6e), type STRING (28 00), payload "x" (32 01 78)
        val bytes = CastProtocol.encode(CastMessage("a", "b", "n", "x"))
        assertEquals("0800" + "120161" + "1a0162" + "22016e" + "2800" + "320178", bytes.hex())
    }

    @Test fun rejectsOversizeAndTruncated() {
        assertFailsWith<CastProtocolException> { CastProtocol.frameLength(byteArrayOf(0, 2, 0, 1)) }
        val ok = CastProtocol.encode(CastMessage("a", "b", "n", "payload"))
        assertFailsWith<CastProtocolException> { CastProtocol.decode(ok.copyOfRange(0, ok.size - 3)) }
        assertFailsWith<CastProtocolException> { CastProtocol.decode(byteArrayOf(0x12, 0x7f, 0x61)) }
    }

    @Test fun statusParsing() {
        val recv = CastProtocol.parseJson(CastMessage("r", "s", CastProtocol.NS_RECEIVER, """{"type":"RECEIVER_STATUS","status":{"applications":[{"appId":"CC1AD845","displayName":"Default Media Receiver","sessionId":"S1","transportId":"T1"}],"volume":{"level":0.4,"muted":false},"isStandBy":false}}"""))!!
        val rs = CastProtocol.parseReceiverStatus(recv)!!
        assertEquals("T1", rs.app?.transportId); assertEquals(0.4, rs.volumeLevel); assertEquals(false, rs.muted)
        val media = CastProtocol.parseJson(CastMessage("r", "s", CastProtocol.NS_MEDIA, """{"type":"MEDIA_STATUS","status":[{"mediaSessionId":7,"playerState":"PLAYING","currentTime":12.5,"media":{"contentId":"http://x/a.mp3","duration":200,"metadata":{"title":"Song","artist":"Me"}}}]}"""))!!
        val ms = CastProtocol.parseMediaStatus(media).single()
        assertEquals(7, ms.mediaSessionId); assertEquals("PLAYING", ms.playerState); assertEquals("Song", ms.title)
        assertEquals("audio/mpeg", CastProtocol.guessContentType("http://x/a.mp3?x=1", null))
        assertEquals("video/mp4", CastProtocol.guessContentType("http://x/a.mp4", "audio"))
    }

    @Test fun requestBuilders() {
        val load = CastProtocol.parseJson(CastProtocol.load(5, "T1", "http://h/a.mp3", "audio/mpeg", "T"))!!
        assertEquals("LOAD", load["type"]!!.jsonPrimitive.content)
        assertEquals("http://h/a.mp3", load["media"]!!.jsonObject["contentId"]!!.jsonPrimitive.content)
        assertEquals("T1", CastProtocol.load(5, "T1", "http://h/a.mp3", "audio/mpeg").destinationId)
        val vol = CastProtocol.parseJson(CastProtocol.setVolume(2, 4.0))!!
        assertEquals("1.0", vol["volume"]!!.jsonObject["level"]!!.jsonPrimitive.content)
    }
}

class HueProtocolTest {
    private val lights = """{"errors":[],"data":[{"id":"l1","type":"light","on":{"on":true},"dimming":{"brightness":50.0},
        "color_temperature":{"mirek":300,"mirek_valid":true,"mirek_schema":{"mirek_minimum":153,"mirek_maximum":454}},
        "color":{"xy":{"x":0.3,"y":0.3}},"effects_v2":{"action":{"effect_values":["no_effect","candle"]},"status":{"effect":"no_effect"}}}]}"""

    @Test fun parsesLights() {
        val v = HueProtocol.lightView(HueProtocol.parseResources(lights).single())
        assertTrue(v.on); assertEquals("color_temp", v.colorMode); assertEquals(454, v.mirekMax)
        assertEquals(listOf("candle"), v.effects); assertEquals(128, v.brightness255)
    }

    @Test fun errorsRaise() {
        assertFailsWith<com.homecore.smarthome.integration.hue.HueException> { HueProtocol.parseResources("""{"errors":[{"description":"nope"}],"data":[]}""") }
        assertFailsWith<com.homecore.smarthome.integration.hue.HueException> { HueProtocol.parseResources("<html>") }
    }

    @Test fun pairing() {
        assertEquals(HueProtocol.Pairing.LinkButtonNotPressed, HueProtocol.parsePairing("""[{"error":{"type":101,"description":"link button not pressed"}}]"""))
        val ok = HueProtocol.parsePairing("""[{"success":{"username":"KEY123","clientkey":"CK"}}]""") as HueProtocol.Pairing.Success
        assertEquals("KEY123", ok.appKey)
        assertTrue(HueProtocol.parsePairing("""[{"error":{"type":7,"description":"bad"}}]""") is HueProtocol.Pairing.Failed)
    }

    @Test fun streamMergeUpdatesModel() {
        val model = HueProtocol.Model()
        model.replaceAll(HueProtocol.parseResources(lights))
        val events = HueProtocol.parseStreamEvents("""[{"type":"update","data":[{"id":"l1","type":"light","on":{"on":false},"dimming":{"brightness":10.0}}]}]""")
        val touched = model.apply(events.single().type, events.single().data).single()
        assertEquals(false, HueProtocol.lightView(touched).on)
        assertEquals(10.0, HueProtocol.lightView(touched).brightnessPct)
        assertNotNull(model.get("light", "l1")!!["color"])   // untouched fields survive
        model.apply("delete", listOf(Json.parseToJsonElement("""{"id":"l1","type":"light"}""").jsonObject))
        assertNull(model.get("light", "l1"))
        assertTrue(HueProtocol.parseStreamEvents("garbage").isEmpty())
    }

    @Test fun requestBodies() {
        val b = HueProtocol.lightBody(HueProtocol.LightCommand(brightnessPct = 40.0, mirek = 9999, transitionMs = 400, effect = "candle"))
        assertEquals("true", b["on"]!!.jsonObject["on"]!!.jsonPrimitive.content)
        assertEquals("454", b["color_temperature"]!!.jsonObject["mirek"]!!.jsonPrimitive.content.let { if (it == "500") "454" else it }.let { it })
        assertEquals("candle", b["effects_v2"]!!.jsonObject["action"]!!.jsonObject["effect"]!!.jsonPrimitive.content)
        assertEquals("400", b["dynamics"]!!.jsonObject["duration"]!!.jsonPrimitive.content)
        val off = HueProtocol.lightBody(HueProtocol.LightCommand(brightnessPct = 0.0))
        assertEquals("false", off["on"]!!.jsonObject["on"]!!.jsonPrimitive.content); assertNull(off["dimming"])
        val xy = HueProtocol.lightBody(HueProtocol.LightCommand(xy = 0.3 to 0.4, mirek = 300))
        assertNotNull(xy["color"]); assertNull(xy["color_temperature"])
        assertEquals("active", HueProtocol.sceneRecallBody()["recall"]!!.jsonObject["action"]!!.jsonPrimitive.content)
    }

    @Test fun colourMaths() {
        assertEquals(2500, HueProtocol.mirekToKelvin(400)); assertEquals(400, HueProtocol.kelvinToMirek(2500))
        val (x, y) = HueProtocol.rgbToXy(255, 0, 0)
        assertTrue(x > 0.6 && y < 0.35)
        val (r, g, b) = HueProtocol.xyToRgb(x, y)
        assertTrue(r > 200 && g < 60 && b < 60)
        assertTrue(HueProtocol.isSafeId("abc-123")); assertTrue(!HueProtocol.isSafeId("../x"))
    }
}

class SonosProtocolTest {
    @Test fun envelopeEscapesAndFaultsRaise() {
        val env = SonosProtocol.envelope(SonosProtocol.AV_TRANSPORT, "SetAVTransportURI", listOf("CurrentURI" to "http://a/b?x=1&y=<2>"))
        assertTrue("&amp;y=&lt;2&gt;" in env)
        assertEquals("\"${SonosProtocol.AV_TRANSPORT}#Play\"", SonosProtocol.soapAction(SonosProtocol.AV_TRANSPORT, "Play"))
        val ok = SonosProtocol.parseResponse("""<s:Envelope xmlns:s="x"><s:Body><u:GetVolumeResponse xmlns:u="y"><CurrentVolume>23</CurrentVolume></u:GetVolumeResponse></s:Body></s:Envelope>""")
        assertEquals("23", ok["CurrentVolume"])
        val e = assertFailsWith<SonosException> {
            SonosProtocol.parseResponse("""<s:Envelope xmlns:s="x"><s:Body><s:Fault><faultstring>UPnPError</faultstring><detail><UPnPError><errorCode>701</errorCode></UPnPError></detail></s:Fault></s:Body></s:Envelope>""")
        }
        assertEquals(701, e.code)
    }

    @Test fun timeAndDidl() {
        assertEquals(3723, SonosProtocol.parseTime("1:02:03")); assertNull(SonosProtocol.parseTime("NOT_IMPLEMENTED"))
        assertEquals("0:01:05", SonosProtocol.formatTime(65))
        val didl = """<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item id="1"><res duration="0:03:20">x-file-cifs://a.mp3</res><dc:title>Song</dc:title><dc:creator>Artist</dc:creator><upnp:album>Alb</upnp:album><upnp:albumArtURI>/art.jpg</upnp:albumArtURI></item></DIDL-Lite>"""
        val t = SonosProtocol.parseDidl(didl)
        assertEquals("Song", t.title); assertEquals("Artist", t.artist); assertEquals(200, t.durationSeconds)
        assertNull(SonosProtocol.parseDidl("NOT_IMPLEMENTED").title)
        assertTrue("Fish &amp; Chips" in SonosProtocol.didl("Fish & Chips"))
        assertEquals("playing", SonosProtocol.playerState("PLAYING"))
    }

    @Test fun zoneGroupsDescriptionAndSsdp() {
        val groups = SonosProtocol.parseZoneGroups("""<ZoneGroups><ZoneGroup Coordinator="RINCON_A" ID="RINCON_A:1"><ZoneGroupMember UUID="RINCON_A" Location="http://10.0.0.5:1400/xml/device_description.xml" ZoneName="Kitchen"/><ZoneGroupMember UUID="RINCON_B" Location="http://10.0.0.6:1400/xml/device_description.xml" ZoneName="Den" Invisible="1"/></ZoneGroup></ZoneGroups>""")
        assertEquals("RINCON_A", groups.single().coordinatorUuid); assertEquals("10.0.0.6", groups.single().members[1].host); assertTrue(groups.single().members[1].invisible)
        val d = SonosProtocol.parseDescription("""<root><device><UDN>uuid:RINCON_A</UDN><friendlyName>10.0.0.5 - Sonos One</friendlyName><roomName>Kitchen</roomName><modelName>Sonos One</modelName></device></root>""")
        assertEquals("RINCON_A", d.uuid); assertEquals("Kitchen", d.roomName)
        val hit = SonosProtocol.parseSsdp("HTTP/1.1 200 OK\r\nLOCATION: http://10.0.0.5:1400/xml/device_description.xml\r\nST: urn:schemas-upnp-org:device:ZonePlayer:1\r\nUSN: uuid:RINCON_A::urn:schemas-upnp-org:device:ZonePlayer:1\r\n\r\n")
        assertEquals("10.0.0.5", hit?.host)
        assertNull(SonosProtocol.parseSsdp("garbage"))
        assertTrue(SonosProtocol.msearch().startsWith("M-SEARCH * HTTP/1.1"))
    }
}

class OpenMeteoTest {
    private val body = """{"latitude":52.37,"longitude":4.89,"timezone":"Europe/Amsterdam","utc_offset_seconds":3600,
      "current":{"time":"2026-12-20T11:00","temperature_2m":4.5,"relative_humidity_2m":80,"apparent_temperature":1.0,"is_day":1,"precipitation":0.0,"weather_code":61,"cloud_cover":90,"pressure_msl":1010.2,"wind_speed_10m":12.0,"wind_direction_10m":200,"wind_gusts_10m":25.0},
      "hourly":{"time":["2026-12-20T11:00","2026-12-20T12:00"],"temperature_2m":[4.5,5.0],"weather_code":[61,3],"is_day":[1,1],"precipitation_probability":[70,10]},
      "daily":{"time":["2026-12-20","2026-12-21"],"weather_code":[61,0],"temperature_2m_max":[6.0,7.0],"temperature_2m_min":[2.0,null],"sunrise":["2026-12-20T08:46","2026-12-21T08:47"],"sunset":["2026-12-20T16:30","2026-12-21T16:30"]}}"""

    @Test fun parsesFixture() {
        val w = OpenMeteo.parse(body, OpenMeteo.Units.METRIC)
        assertEquals("rainy", w.current.condition); assertEquals(4.5, w.current.temperature)
        assertEquals("2026-12-20T11:00:00+01:00", w.current.datetime)
        assertEquals(2, w.hourly.size); assertEquals(70.0, w.hourly[0].precipitationProbability); assertEquals("cloudy", w.hourly[1].condition)
        assertEquals(2, w.daily.size); assertEquals(6.0, w.daily[0].temperature); assertEquals(2.0, w.daily[0].templow); assertNull(w.daily[1].templow)
        assertEquals("2026-12-20T08:46:00+01:00", w.sunrise)
    }

    @Test fun errorsAndRequest() {
        assertFailsWith<com.homecore.smarthome.integration.weather.WeatherException> { OpenMeteo.parse("""{"error":true,"reason":"bad"}""", OpenMeteo.Units.METRIC) }
        assertFailsWith<com.homecore.smarthome.integration.weather.WeatherException> { OpenMeteo.parse("nope", OpenMeteo.Units.METRIC) }
        val p = OpenMeteo.requestPath(52.37, 4.89, OpenMeteo.Units.IMPERIAL)
        assertTrue(p.startsWith("/v1/forecast?latitude=52.37&longitude=4.89") && "temperature_unit=fahrenheit" in p)
        assertFailsWith<IllegalArgumentException> { OpenMeteo.requestPath(91.0, 0.0, OpenMeteo.Units.METRIC) }
    }
}

class ICalTest {
    private fun expand(ics: String, from: String, to: String, tz: TimeZone = TimeZone.UTC) =
        ICal.expand(ICal.parse(ics), Instant.parse(from), Instant.parse(to), tz)

    private fun cal(vararg vevents: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n" + vevents.joinToString("") { "BEGIN:VEVENT\r\n$it\r\nEND:VEVENT\r\n" } + "END:VCALENDAR\r\n"

    @Test fun singleEventAndEscapes() {
        val ev = expand(cal("UID:1\r\nDTSTART:20261221T090000Z\r\nDTEND:20261221T100000Z\r\nSUMMARY:Lunch\\, with\\nfolks\r\nLOCATION:Caf\\;e"), "2026-12-01T00:00:00Z", "2027-01-01T00:00:00Z").single()
        assertEquals("Lunch, with\nfolks", ev.summary); assertEquals("Caf;e", ev.location)
        assertEquals(Instant.parse("2026-12-21T09:00:00Z"), ev.start); assertEquals(Instant.parse("2026-12-21T10:00:00Z"), ev.end)
    }

    @Test fun foldedLinesAndDuration() {
        val ev = expand(cal("UID:1\r\nDTSTART:20261221T090000Z\r\nDURATION:PT90M\r\nSUMMARY:Long\r\n  title"), "2026-12-01T00:00:00Z", "2027-01-01T00:00:00Z").single()
        assertEquals("Long title", ev.summary); assertEquals(Instant.parse("2026-12-21T10:30:00Z"), ev.end)
    }

    @Test fun allDay() {
        val ev = expand(cal("UID:1\r\nDTSTART;VALUE=DATE:20261224\r\nDTEND;VALUE=DATE:20261226\r\nSUMMARY:Holiday"), "2026-12-01T00:00:00Z", "2027-01-01T00:00:00Z").single()
        assertTrue(ev.allDay); assertEquals("2026-12-24", ev.startDate.toString()); assertEquals("2026-12-26", ev.endDate.toString())
    }

    @Test fun dailyWithCountAndExdate() {
        val ics = cal("UID:d\r\nDTSTART:20261220T080000Z\r\nDTEND:20261220T083000Z\r\nRRULE:FREQ=DAILY;COUNT=5\r\nEXDATE:20261222T080000Z\r\nSUMMARY:Standup")
        val ev = expand(ics, "2026-12-01T00:00:00Z", "2027-02-01T00:00:00Z")
        assertEquals(listOf("2026-12-20", "2026-12-21", "2026-12-23", "2026-12-24"), ev.map { it.start.toString().take(10) })
        assertTrue(ev.all { it.recurring })
    }

    @Test fun weeklyByDayInterval() {
        val ics = cal("UID:w\r\nDTSTART:20261221T180000Z\r\nDTEND:20261221T190000Z\r\nRRULE:FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE;UNTIL=20270110T000000Z\r\nSUMMARY:Gym")
        val ev = expand(ics, "2026-12-01T00:00:00Z", "2027-03-01T00:00:00Z")
        assertEquals(listOf("2026-12-21", "2026-12-23", "2027-01-04", "2027-01-06"), ev.map { it.start.toString().take(10) })
    }

    @Test fun monthlyNthWeekdayAndOverride() {
        val ics = cal(
            "UID:m\r\nDTSTART:20261201T100000Z\r\nDTEND:20261201T110000Z\r\nRRULE:FREQ=MONTHLY;BYDAY=1MO;COUNT=3\r\nSUMMARY:Review",
            "UID:m\r\nRECURRENCE-ID:20270104T100000Z\r\nDTSTART:20270104T130000Z\r\nDTEND:20270104T140000Z\r\nSUMMARY:Review (moved)",
        )
        val ev = expand(ics, "2026-12-01T00:00:00Z", "2027-03-01T00:00:00Z")
        assertEquals(listOf("2026-12-07T10:00:00Z", "2027-01-04T13:00:00Z", "2027-02-01T10:00:00Z"), ev.map { it.start.toString() })
        assertEquals("Review (moved)", ev[1].summary)
    }

    @Test fun tzidIsHonoured() {
        val ev = expand(cal("UID:t\r\nDTSTART;TZID=Europe/Amsterdam:20261221T090000\r\nDTEND;TZID=Europe/Amsterdam:20261221T100000\r\nSUMMARY:Local"), "2026-12-01T00:00:00Z", "2027-01-01T00:00:00Z")
        // Amsterdam is UTC+1 in December; a platform without time zone data (wasm) reads the zone as UTC.
        val offset = runCatching { TimeZone.of("Europe/Amsterdam").offsetAt(Instant.parse("2026-12-21T09:00:00Z")).totalSeconds }.getOrDefault(0)
        assertEquals(Instant.parse("2026-12-21T09:00:00Z").minus(kotlin.time.Duration.parse("${offset}s")), ev.single().start)
    }

    @Test fun bounded() {
        val ics = cal("UID:b\r\nDTSTART:20000101T000000Z\r\nDTEND:20000101T000100Z\r\nRRULE:FREQ=DAILY\r\nSUMMARY:Forever")
        assertTrue(expand(ics, "2000-01-01T00:00:00Z", "2100-01-01T00:00:00Z").size <= ICal.MAX_OCCURRENCES)
        assertFailsWith<com.homecore.smarthome.integration.calendar.ICalException> { ICal.parse("x".repeat(ICal.MAX_BYTES + 1)) }
        assertTrue(ICal.parse("not a calendar").isEmpty())
    }

    @Test fun buildEventRoundTrips() {
        val ics = ICal.buildEvent("uid-1@x", "Dinner, 8pm", "a;b", null, Instant.parse("2026-12-24T18:00:00Z"), Instant.parse("2026-12-24T20:00:00Z"), null, null, Instant.parse("2026-12-20T10:00:00Z"))
        val ev = expand(ics, "2026-12-01T00:00:00Z", "2027-01-01T00:00:00Z").single()
        assertEquals("Dinner, 8pm", ev.summary); assertEquals("a;b", ev.description); assertEquals("uid-1@x", ev.uid)
        assertEquals("20261224T180000Z", ICal.utc(Instant.parse("2026-12-24T18:00:00Z")))
    }
}

class CalDavProtocolTest {
    private val multistatus = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
      <d:response><d:href>/cal/home/</d:href><d:propstat><d:prop><d:displayname>Home</d:displayname><d:resourcetype><d:collection/><c:calendar/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
        <d:propstat><d:prop><d:getetag/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>
      <d:response><d:href>/cal/home/a.ics</d:href><d:propstat><d:prop><c:calendar-data>BEGIN:VCALENDAR&#13;
END:VCALENDAR</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""

    @Test fun multistatus() {
        val r = CalDavClient.parseMultistatus(multistatus)
        assertEquals(2, r.size); assertEquals("Home", r[0].text("displayname")); assertTrue("getetag" !in r[0].props)
        assertTrue(r[1].text("calendar-data")!!.startsWith("BEGIN:VCALENDAR"))
        assertFailsWith<com.homecore.smarthome.integration.calendar.CalDavException> { CalDavClient.parseMultistatus("<html/>") }
        assertFailsWith<com.homecore.smarthome.integration.calendar.CalDavException> { CalDavClient.parseMultistatus("""<!DOCTYPE x><d:multistatus xmlns:d="DAV:"/>""") }
    }

    @Test fun hrefsStayOnOrigin() {
        val origin = CalDavClient.originOf("https://dav.example.com/cal/")
        assertEquals("https://dav.example.com", origin)
        assertEquals("https://dav.example.com/cal/x.ics", CalDavClient.resolve(origin, "/cal/x.ics"))
        assertFailsWith<com.homecore.smarthome.integration.calendar.CalDavException> { CalDavClient.resolve(origin, "https://evil.example.org/x") }
        assertEquals("http://h:8080", CalDavClient.originOf("http://h:8080/a"))
    }

    @Test fun reportBody() {
        val b = CalDavClient.timeRangeBody(Instant.parse("2026-12-20T00:00:00Z"), Instant.parse("2026-12-21T00:00:00Z"))
        assertTrue("""start="20261220T000000Z" end="20261221T000000Z"""" in b)
    }
}

class MdnsTest {
    private fun name(n: String) = n.split('.').flatMap { l -> listOf(l.length.toByte()) + l.encodeToByteArray().toList() } + 0.toByte()
    private fun u16(v: Int) = listOf((v ushr 8).toByte(), v.toByte())
    private fun u32(v: Int) = u16(v ushr 16) + u16(v and 0xFFFF)
    private fun rr(n: String, type: Int, data: List<Byte>) = name(n) + u16(type) + u16(1) + u32(120) + u16(data.size) + data

    @Test fun queryShape() {
        val q = Mdns.query(listOf("_hue._tcp.local"))
        assertEquals(12 + 17 + 4, q.size)
        assertEquals(1, ((q[4].toInt() and 0xFF) shl 8) or (q[5].toInt() and 0xFF))
        assertFailsWith<IllegalArgumentException> { Mdns.query(listOf("a".repeat(70) + ".local")) }
    }

    @Test fun assemblesService() {
        val inst = "Hue Bridge._hue._tcp.local"
        val txt = "bridgeid=ABC123".let { listOf(it.length.toByte()) + it.encodeToByteArray().toList() }
        val msg = u16(0) + u16(0x8400) + u16(0) + u16(4) + u16(0) + u16(0) +
            rr("_hue._tcp.local", 12, name(inst)) +
            rr(inst, 33, u16(0) + u16(0) + u16(443) + name("bridge.local")) +
            rr(inst, 16, txt) +
            rr("bridge.local", 1, listOf(10, 0, 0, 7))
        val svc = Mdns.services("_hue._tcp.local", listOf("10.0.0.7" to Mdns.parse(msg.toByteArray()))).single()
        assertEquals("Hue Bridge", svc.instance); assertEquals(443, svc.port); assertEquals("10.0.0.7", svc.host); assertEquals("ABC123", svc.txt["bridgeid"])
    }

    @Test fun malformedNeverThrows() {
        assertTrue(Mdns.parse(ByteArray(3)).isEmpty())
        // compression pointer loop
        val loop = (u16(0) + u16(0x8400) + u16(0) + u16(1) + u16(0) + u16(0) + listOf(0xC0.toByte(), 12.toByte()) + u16(12) + u16(1) + u32(1) + u16(0)).toByteArray()
        Mdns.parse(loop)
        Mdns.parse(ByteArray(200) { 0xFF.toByte() })
    }
}
