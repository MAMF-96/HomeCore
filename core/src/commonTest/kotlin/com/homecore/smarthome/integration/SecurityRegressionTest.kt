package com.homecore.smarthome.integration

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.integration.calendar.CalEvent
import com.homecore.smarthome.integration.calendar.ICal
import com.homecore.smarthome.integration.discovery.NativeDiscovery
import com.homecore.smarthome.integration.entity.redactSecrets
import com.homecore.smarthome.integration.entity.stripUrlQuery
import com.homecore.smarthome.integration.hue.HueException
import com.homecore.smarthome.integration.hue.HueIntegration
import com.homecore.smarthome.integration.hue.HuePairing
import com.homecore.smarthome.integration.net.MiniXml
import com.homecore.smarthome.integration.net.NetHttp
import com.homecore.smarthome.integration.net.NetHttpException
import com.homecore.smarthome.integration.net.RedirectPolicy
import com.homecore.smarthome.integration.net.TlsPinPolicy
import com.homecore.smarthome.integration.net.fingerprintSha256
import com.homecore.smarthome.integration.sonos.SonosProtocol
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationKind
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun ical(vararg events: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n" + events.joinToString("") { "BEGIN:VEVENT\r\n$it\r\nEND:VEVENT\r\n" } + "END:VCALENDAR\r\n"

private fun starts(evs: List<CalEvent>) = evs.map { it.start.toString() }

class PinningRegressionTest {
    private val certA = byteArrayOf(1, 2, 3)
    private val certB = byteArrayOf(9, 9, 9)

    @Test fun firstHandshakeLocksAndLaterOnesMustMatch() {
        val p = TlsPinPolicy(expected = null, trustOnFirstUse = true)
        assertTrue(p.accepts(certA))
        assertEquals(fingerprintSha256(certA), p.observed)
        assertFalse(p.accepts(certB), "a different certificate after the first one is refused")
        assertEquals(fingerprintSha256(certA), p.observed, "a refused certificate does not replace the pin")
        assertTrue(p.accepts(certA))
    }

    @Test fun expectedPinAndNoTofu() {
        assertTrue(TlsPinPolicy(fingerprintSha256(certA)).accepts(certA))
        assertFalse(TlsPinPolicy(fingerprintSha256(certA)).accepts(certB))
        assertFalse(TlsPinPolicy(null, trustOnFirstUse = false).accepts(certA))
        // The stored form may differ in case and separators.
        assertTrue(TlsPinPolicy(fingerprintSha256(certA).lowercase().replace(":", "")).accepts(certA))
    }

    @Test fun pairingRejectsADifferentCertificateWhileWaitingForTheButton() = runTest {
        var tries = 0
        lateinit var policy: TlsPinPolicy
        val http = FakeNetHttp { m, url, _, _ ->
            when {
                url.endsWith("/api/config") -> { check(policy.accepts(certA)); reply("""{"name":"B","bridgeid":"ABC","modelid":"BSB002","swversion":"1","apiversion":"1.60.0"}""") }
                m == "POST" -> {
                    // The bridge's certificate changes between polls.
                    if (!policy.accepts(if (++tries < 2) certA else certB)) throw NetHttpException("The certificate does not match the pinned fingerprint")
                    reply("""[{"error":{"type":101,"description":"link button not pressed"}}]""")
                }
                else -> reply("{}", 404)
            }
        }
        assertFailsWith<NetHttpException> { HuePairing.pair("10.0.0.2", pollMs = 1, httpFactory = { p -> policy = p; http }) }
    }

    @Test fun pairingReturnsTheFirstHandshakeFingerprint() = runTest {
        lateinit var policy: TlsPinPolicy
        val http = FakeNetHttp { m, url, _, _ ->
            policy.accepts(certA)
            when {
                url.endsWith("/api/config") -> reply("""{"name":"B","bridgeid":"ABC","modelid":"BSB002","swversion":"1","apiversion":"1.60.0"}""")
                m == "POST" -> reply("""[{"success":{"username":"KEY"}}]""")
                else -> reply("{}", 404)
            }
        }
        val r = HuePairing.pair("10.0.0.2", pollMs = 1, httpFactory = { p -> policy = p; http })
        assertEquals(fingerprintSha256(certA), r.fingerprint)
    }

    @Test fun plainHttpNeedsTheTestFlag() = runTest {
        val http = FakeNetHttp { _, _, _, _ -> reply("{}", 404) }
        assertFailsWith<HueException> { HuePairing.pair("10.0.0.2", scheme = "http", httpFactory = { http }, allowInsecure = false) }
        // The integration falls back to https unless BOTH the option and the flag allow http.
        fun kotlinx.coroutines.test.TestScope.urls(options: Map<String, String>, flag: Boolean): String {
            val seen = FakeNetHttp { _, u, _, _ -> reply("{}", 403) }
            val hue = HueIntegration(IntegrationConfig("i1", IntegrationKind.HUE, "Hue", "10.0.0.2", password = "K", options = options), DebugLogger(), { seen }, allowInsecure = flag)
            val rt = com.homecore.smarthome.entity.EntityRuntime(); hue.attach(rt)
            hue.start(backgroundScope); runCurrent()
            return seen.requests.firstOrNull()?.url ?: "none"
        }
        assertTrue(urls(mapOf("scheme" to "http", "allow_insecure_test" to "true"), flag = false).startsWith("https://"))
        assertTrue(urls(mapOf("scheme" to "http"), flag = true).startsWith("https://"))
        assertTrue(urls(mapOf("scheme" to "http", "allow_insecure_test" to "true"), flag = true).startsWith("http://"))
    }
}

class CalendarRegressionTest {
    private val z = TimeZone.UTC
    private fun day(s: String) = Instant.parse("${s}T00:00:00Z")

    @Test fun fastForwardGivesTheSameOccurrencesAsWalkingFromTheStart() {
        val rules = listOf(
            "FREQ=DAILY;INTERVAL=3", "FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE", "FREQ=MONTHLY;INTERVAL=3;BYMONTHDAY=15,-1",
            "FREQ=MONTHLY;BYDAY=2TU", "FREQ=YEARLY;BYMONTH=2,3;BYDAY=1SU", "FREQ=YEARLY;INTERVAL=2",
        )
        for (r in rules) {
            val open = ICal.parse(ical("UID:a\r\nDTSTART:20200101T090000Z\r\nDTEND:20200101T100000Z\r\nRRULE:$r"))
            val counted = ICal.parse(ical("UID:a\r\nDTSTART:20200101T090000Z\r\nDTEND:20200101T100000Z\r\nRRULE:$r;COUNT=100000"))
            val from = day("2025-12-20"); val to = day("2027-04-15")
            val a = ICal.expand(open, from, to, z); val b = ICal.expand(counted, from, to, z)
            assertTrue(a.isNotEmpty(), r)
            assertEquals(starts(b), starts(a), r)
        }
    }

    @Test fun iterationBudgetIsSharedAcrossEvents() {
        // 200 events that cannot be fast-forwarded (COUNT) and would each walk ~9000 days: the shared budget stops the total work.
        val evs = (1..200).map { "UID:e$it\r\nDTSTART:20000101T090000Z\r\nDTEND:20000101T100000Z\r\nRRULE:FREQ=DAILY;COUNT=100000" }
        val raw = ICal.parse(ical(*evs.toTypedArray()))
        val out = ICal.expand(raw, day("2026-01-10"), day("2026-01-11"), z)
        assertTrue(out.size in 1..60, "budget must cut the work, got ${out.size}")
    }

    @Test fun onlyStartsNearTheWindowAreKeptAndLongEventsStillOverlap() {
        // A 10-day event repeating weekly: the occurrence that began 5 days before the window overlaps it.
        val raw = ICal.parse(ical("UID:l\r\nDTSTART:20240101T000000Z\r\nDURATION:P10D\r\nRRULE:FREQ=WEEKLY"))
        val out = ICal.expand(raw, day("2026-03-10"), day("2026-03-11"), z)
        assertTrue(out.isNotEmpty() && out.all { it.end > day("2026-03-10") && it.start < day("2026-03-11") })
    }

    @Test fun exdatesExcludeAndAreCapped() {
        val raw = ICal.parse(ical("UID:x\r\nDTSTART:20260101T090000Z\r\nDTEND:20260101T100000Z\r\nRRULE:FREQ=DAILY;COUNT=5\r\nEXDATE:20260103T090000Z"))
        assertEquals(4, ICal.expand(raw, day("2026-01-01"), day("2026-02-01"), z).size)
        val many = (1..5000).joinToString(",") { "2020${((it - 1) % 12 + 1).toString().padStart(2, '0')}${((it - 1) / 12 % 28 + 1).toString().padStart(2, '0')}T000000Z" }
        val e = ICal.parse(ical("UID:y\r\nDTSTART:20260101T090000Z\r\nRRULE:FREQ=DAILY\r\nEXDATE:$many\r\nRDATE:$many")).single()
        assertEquals(ICal.MAX_EXDATES, e.exdates.size); assertEquals(ICal.MAX_RDATES, e.rdates.size)
    }

    @Test fun outOfRangeRuleValuesSkipTheEvent() {
        fun n(rule: String) = ICal.parse(ical("UID:r\r\nDTSTART:20260101T090000Z\r\nRRULE:$rule")).size
        assertEquals(0, n("FREQ=YEARLY;BYMONTH=13")); assertEquals(0, n("FREQ=YEARLY;BYMONTH=0"))
        assertEquals(0, n("FREQ=MONTHLY;BYMONTHDAY=0")); assertEquals(0, n("FREQ=MONTHLY;BYMONTHDAY=32")); assertEquals(0, n("FREQ=MONTHLY;BYMONTHDAY=-32"))
        assertEquals(0, n("FREQ=MONTHLY;BYDAY=54MO")); assertEquals(0, n("FREQ=MONTHLY;BYDAY=-54MO")); assertEquals(0, n("FREQ=MONTHLY;BYDAY=XX"))
        assertEquals(0, n("FREQ=MONTHLY;BYMONTHDAY=1,abc"))
        assertEquals(1, n("FREQ=MONTHLY;BYMONTHDAY=-31,31;BYDAY=-53MO,53SU;BYMONTH=1,12"))
    }

    @Test fun unfoldJoinsFoldedLinesAndCapsLineLength() {
        assertEquals(listOf("SUMMARY:Hello world", "UID:1"), ICal.unfold("SUMMARY:Hello\r\n  world\r\nUID:1\r\n"))
        val huge = "DESCRIPTION:" + "a".repeat(10) + (1..30_000).joinToString("") { "\r\n " + "b".repeat(10) }
        val lines = ICal.unfold(huge)
        assertEquals(1, lines.size); assertEquals(ICal.MAX_LINE, lines[0].length)
        assertEquals(ICal.MAX_LINE, ICal.unfold("X:" + "c".repeat(ICal.MAX_LINE * 2)).single().length)
    }
}

class XmlAndSonosRegressionTest {
    @Test fun unescapeBoundsItsSemicolonSearch() {
        assertEquals("a&b<c>", MiniXml.unescape("a&amp;b&lt;c&gt;"))
        assertEquals("A", MiniXml.unescape("&#x41;"))
        val noise = "&".repeat(200_000) + "x"
        assertEquals(noise, MiniXml.unescape(noise))
        val far = "&" + "a".repeat(30) + ";"
        assertEquals(far, MiniXml.unescape(far))
    }

    @Test fun sonosHostValidationAndLocations() {
        assertTrue(SonosProtocol.isValidHost("192.168.1.20")); assertTrue(SonosProtocol.isValidHost("sonos-kitchen.local"))
        for (bad in listOf("", "a/b", "a:80", "user@host", "host?x", "host#f", "a b", "[::1]", "1.2.3.4/x", "-bad.local", "a..b")) assertFalse(SonosProtocol.isValidHost(bad), bad)
        assertEquals("10.0.0.5", SonosProtocol.hostOfLocation("http://10.0.0.5:1400/xml/device_description.xml"))
        assertEquals("10.0.0.5", SonosProtocol.hostOfLocation("http://10.0.0.5?x=1"))
        assertNull(SonosProtocol.hostOfLocation("http://evil@10.0.0.5/x")); assertNull(SonosProtocol.hostOfLocation("http://10.0.0.5@evil/x"))
        assertNull(SonosProtocol.hostOfLocation("http://bad host/x"))
        val groups = SonosProtocol.parseZoneGroups("""<ZoneGroups><ZoneGroup Coordinator="A" ID="g"><ZoneGroupMember UUID="A" ZoneName="K" Location="http://10.0.0.5:1400/x?a=1#f"/><ZoneGroupMember UUID="B" ZoneName="E" Location="http://u:p@evil/x"/></ZoneGroup></ZoneGroups>""")
        assertEquals(listOf("10.0.0.5", null), groups.single().members.map { it.host })
    }

    @Test fun ssdpLocationMustMatchTheReplySender() = runTest {
        val reply = "HTTP/1.1 200 OK\r\nST: urn:schemas-upnp-org:device:ZonePlayer:1\r\nLOCATION: http://10.0.0.99:1400/xml/device_description.xml\r\nUSN: uuid:RINCON_X::urn\r\n\r\n"
        val http = FakeNetHttp { _, _, _, _ -> reply("<root><device><UDN>uuid:RINCON_X</UDN></device></root>") }
        val found = NativeDiscovery.discover(http, 10, exchange = { _, h, _, _ -> if (h == "239.255.255.250") listOf(com.homecore.smarthome.integration.net.UdpReply("10.0.0.7", reply.encodeToByteArray())) else emptyList() })
        assertTrue(found.none { it.kind == IntegrationKind.SONOS }, "a speaker cannot announce another host")
    }

    @Test fun sanitizedNames() {
        assertEquals("Living room TV", NativeDiscovery.sanitizeName("Living\u0007 room\r\nTV"))
        assertEquals(48, NativeDiscovery.sanitizeName("x".repeat(500)).length)
    }
}

class RedirectAndRedactionRegressionTest {
    @Test fun redirectsStayOnTheSameOriginAndNeverDowngrade() {
        assertEquals("https://h.local:443/b", RedirectPolicy.next("https://h.local/a", "/b"))
        assertEquals("https://h.local:443/c", RedirectPolicy.next("https://h.local/a", "https://h.local:443/c"))
        assertFailsWith<NetHttpException> { RedirectPolicy.next("https://h.local/a", "http://h.local/b") }
        assertFailsWith<NetHttpException> { RedirectPolicy.next("https://h.local/a", "https://h.local:8443/b") }
        assertFailsWith<NetHttpException> { RedirectPolicy.next("https://h.local/a", "https://other.local/b") }
        assertFailsWith<NetHttpException> { RedirectPolicy.next("http://h.local/a", "http://h.local:81/b") }
        assertEquals("http://h.local:80/b", RedirectPolicy.next("http://h.local/a", "/b"))
    }

    @Test fun redirectsDropEveryCredentialHeader() {
        val kept = RedirectPolicy.stripCredentials(mapOf("Authorization" to "Basic x", "hue-application-key" to "k", "X-Api-Key" to "k", "Cookie" to "c", "Accept" to "text/calendar", "SOAPACTION" to "a"))
        assertEquals(setOf("Accept", "SOAPACTION"), kept.keys)
    }

    @Test fun redactionCoversEffectiveUrlsQueryAndPrivatePaths() {
        val cfg = IntegrationConfig("i", IntegrationKind.CALENDAR, "Cal", "x", options = mapOf("url" to "webcal://calendar.example.com/feed.ics?sig=ABCDEF123"))
        val msg = "Connect timeout has expired [url=https://calendar.example.com/feed.ics?sig=ABCDEF123]"
        val out = redactSecrets(msg, cfg)
        assertTrue("ABCDEF123" !in out, out)
        for (q in listOf("x-amz-signature", "X-Amz-Credential", "authsig", "sig", "signature", "token", "key", "auth")) {
            val o = redactSecrets("GET https://h/p?a=1&$q=SECRETVALUE&b=2")
            assertTrue("SECRETVALUE" !in o && "a=1" in o && "b=2" in o, o)
        }
        assertTrue("0123abcd" !in redactSecrets("https://calendar.google.com/calendar/ical/me%40x/private-0123abcd/basic.ics failed"))
        assertTrue("pw" !in redactSecrets("https://user:pw@host/x"))
        assertEquals("http://10.0.0.5:1400/art.jpg", stripUrlQuery("http://10.0.0.5:1400/art.jpg?token=abc#x"))
    }
}
