package com.homecore.server

import com.homecore.server.api.UpsertOutcome
import com.homecore.server.api.mergeIntegrationUpsert
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IntegrationUpsertMergeTest {
    private val hue = IntegrationConfig("hue1", IntegrationKind.HUE, "Hue", "10.0.0.2", password = "APPKEY", options = mapOf("fingerprint" to "AA:BB", "bridge_id" to "X1"))
    private val cal = IntegrationConfig("cal1", IntegrationKind.CALENDAR, "Cal", "calendar.example.com", options = mapOf("url" to "https://calendar.example.com/f.ics?token=s3", "mode" to "ical", "token" to "T0K3N"))

    private fun body(id: String, kind: String, host: String, name: String = "N", password: String? = null, options: Map<String, String>? = null) = buildJsonObject {
        put("id", id); put("kind", kind); put("name", name); put("host", host)
        if (password != null) put("password", password)
        if (options != null) put("options", JsonObject(options.mapValues { JsonPrimitive(it.value) }))
    }

    private fun ok(o: UpsertOutcome) = (o as? UpsertOutcome.Ok)?.config ?: error("rejected: $o")
    private fun rejected(o: UpsertOutcome) = o is UpsertOutcome.Rejected

    @Test fun missingOptionsKeepEverythingStored() {
        val c = ok(mergeIntegrationUpsert(body("hue1", "HUE", "10.0.0.2", name = "Renamed"), hue))
        assertEquals(hue.options, c.options); assertEquals("APPKEY", c.password); assertEquals("Renamed", c.name)
    }

    @Test fun missingSecretAndFingerprintKeysKeepStoredValuesButOtherOptionsReplace() {
        val c = ok(mergeIntegrationUpsert(body("hue1", "HUE", "10.0.0.2", options = mapOf("scheme" to "https")), hue))
        assertEquals("AA:BB", c.options["fingerprint"]); assertEquals("https", c.options["scheme"]); assertNull(c.options["bridge_id"])
        val c2 = ok(mergeIntegrationUpsert(body("hue1", "HUE", "10.0.0.2", options = mapOf("fingerprint" to "REDACTED")), hue))
        assertEquals("AA:BB", c2.options["fingerprint"])
    }

    @Test fun onlyAnExplicitEmptyValueClearsAFingerprintOrSecret() {
        assertNull(ok(mergeIntegrationUpsert(body("hue1", "HUE", "10.0.0.2", options = mapOf("fingerprint" to "")), hue)).options["fingerprint"])
        assertEquals("CC:DD", ok(mergeIntegrationUpsert(body("hue1", "HUE", "10.0.0.2", options = mapOf("fingerprint" to "CC:DD")), hue)).options["fingerprint"])
    }

    @Test fun aMovedBridgeDoesNotKeepTheOldFingerprintOrPassword() {
        assertTrue(rejected(mergeIntegrationUpsert(body("hue1", "HUE", "10.0.0.9"), hue)))
        val c = ok(mergeIntegrationUpsert(body("hue1", "HUE", "10.0.0.9", password = "NEWKEY", options = mapOf("bridge_id" to "X2")), hue))
        assertNull(c.options["fingerprint"]); assertEquals("NEWKEY", c.password)
    }

    @Test fun storedUrlMarkerFollowsOnlyAnUnchangedDestination() {
        val keep = ok(mergeIntegrationUpsert(body("cal1", "CALENDAR", "calendar.example.com", name = "R", options = mapOf("url" to "REDACTED", "mode" to "ical", "token" to "REDACTED")), cal))
        assertEquals(cal.options["url"], keep.options["url"]); assertEquals("T0K3N", keep.options["token"])
        // Same with the keys left out.
        assertEquals(cal.options["url"], ok(mergeIntegrationUpsert(body("cal1", "CALENDAR", "calendar.example.com", options = mapOf("mode" to "ical")), cal)).options["url"])
        // Another host, scheme or calendar path with the marker (or nothing) for the URL: refused, the secret does not travel.
        assertTrue(rejected(mergeIntegrationUpsert(body("cal1", "CALENDAR", "evil.example.net", options = mapOf("url" to "REDACTED")), cal)))
        assertTrue(rejected(mergeIntegrationUpsert(body("cal1", "CALENDAR", "calendar.example.com", options = mapOf("url" to "REDACTED", "scheme" to "http")), cal)))
        assertTrue(rejected(mergeIntegrationUpsert(body("cal1", "CALENDAR", "calendar.example.com", options = mapOf("url" to "REDACTED", "calendar_path" to "/other")), cal)))
        // A new URL with the stored token left in place is a new destination too.
        assertTrue(rejected(mergeIntegrationUpsert(body("cal1", "CALENDAR", "calendar.example.com", options = mapOf("url" to "https://evil.example.net/f.ics")), cal)))
        // A new URL together with a new token is fine.
        val moved = ok(mergeIntegrationUpsert(body("cal1", "CALENDAR", "calendar.example.com", options = mapOf("url" to "https://calendar.example.com/other.ics?token=n", "token" to "N3W")), cal))
        assertEquals("N3W", moved.options["token"])
    }

    @Test fun newIntegrationsDropMarkersAndValidateInput() {
        val c = ok(mergeIntegrationUpsert(body("", "CALENDAR", "calendar.example.com", options = mapOf("url" to "REDACTED", "mode" to "ical")), null))
        assertNull(c.options["url"])
        assertTrue(rejected(mergeIntegrationUpsert(body("", "CALENDAR", " "), null)))
        assertTrue(rejected(mergeIntegrationUpsert(body("", "CALENDAR", "h", options = (1..40).associate { "k$it" to "v" }), null)))
    }
}
