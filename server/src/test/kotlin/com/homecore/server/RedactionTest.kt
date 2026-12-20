package com.homecore.server

import com.homecore.server.api.Redaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RedactionTest {
    @Test
    fun stripsUserinfoUpToLastAt() {
        assertEquals("rtsp://cam/live", Redaction.string("rtsp://admin:p@ss@cam/live"))
        assertEquals("rtsp://cam/live", Redaction.string("rtsp://admin:pa?ss@cam/live"))
        assertEquals("rtsp://cam/live", Redaction.string("rtsp://admin:pa/ss@cam/live"))
        assertEquals("rtsp://cam:554/live", Redaction.string("rtsp://admin:hunter2@cam:554/live"))
    }

    @Test
    fun leavesUrlsWithoutUserinfoAlone() {
        assertEquals("http://cam/live now", Redaction.string("http://cam/live now"))
        assertEquals("see http://cam/a and me@x.io", Redaction.string("see http://cam/a and me@x.io"))
    }

    @Test
    fun redactsCredentialQueryParameters() {
        assertEquals("http://cam/snap.cgi?user=REDACTED&pwd=REDACTED", Redaction.string("http://cam/snap.cgi?user=admin&pwd=hunter2"))
        assertEquals("http://cam/x?a=1&Token=REDACTED&b=2", Redaction.string("http://cam/x?a=1&Token=abc&b=2"))
        assertEquals("http://cam/x?loginuse=REDACTED&loginpas=REDACTED", Redaction.string("http://cam/x?loginuse=u&loginpas=p"))
    }

    @Test
    fun secretKeysAreNormalised() {
        listOf("password", "Pass-Word", "api_key", "apiKey", "X-Api-Key", "access_token", "refreshToken", "client_secret",
            "private-key", "credentials", "Authorization", "pass", "PWD", "wifi_passwd").forEach {
            assertTrue(Redaction.isSecretKey(it), it)
        }
        listOf("friendly_name", "passenger", "stream_url", "keyboard").forEach { assertFalse(Redaction.isSecretKey(it), it) }
    }
}
