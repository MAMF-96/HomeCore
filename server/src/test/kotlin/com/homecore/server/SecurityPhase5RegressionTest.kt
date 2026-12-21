package com.homecore.server

import com.homecore.server.api.Redaction
import com.homecore.server.api.SlidingWindowLimiter
import com.homecore.server.plugins.PluginService
import com.homecore.server.plugins.runBoundedCommand
import com.homecore.smarthome.plugins.PluginException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Regression tests for the Phase 5 security review (findings 8, 17, 22 and 26). */
class SecurityPhase5RegressionTest {

    @Test
    fun heavyCommandsAreLimitedPerWindow() {
        var now = 0L
        val limiter = SlidingWindowLimiter(limit = 5, windowMs = 1_000, clock = { now })
        repeat(5) { assertTrue(limiter.tryAcquire()) }
        assertFalse(limiter.tryAcquire(), "the sixth call inside one second is refused")
        now = 999
        assertFalse(limiter.tryAcquire())
        now = 1_000
        assertTrue(limiter.tryAcquire(), "the window has slid past the first calls")
    }

    @Test
    fun codeSecretsAreDroppedButFormatsStay() {
        val input = buildJsonObject {
            put("code", JsonPrimitive("1234"))
            put("pin", JsonPrimitive("0000"))
            put("passcode", JsonPrimitive("9999"))
            put("alarm_code", JsonPrimitive("4321"))
            put("code_format", JsonPrimitive("number"))
            put("code_arm_required", JsonPrimitive(true))
        }
        val out = Redaction.element(input).toString()
        listOf("1234", "0000", "9999", "4321").forEach { assertFalse(it in out, out) }
        assertTrue("code_format" in out && "code_arm_required" in out, out)
    }

    @Test
    fun pluginFetchRefusesPrivateAndPlainAddresses() {
        assertEquals("invalid_format", assertFailsWith<PluginException> { PluginService.checkPublicHttps("http://example.org/x") }.code)
        for (url in listOf(
            "https://127.0.0.1/x",
            "https://10.0.0.5/x",
            "https://[::1]/x",
            "https://169.254.169.254/latest/meta-data",
            "https://192.168.1.1/x",
        )) {
            assertEquals("blocked", assertFailsWith<PluginException>(url) { PluginService.checkPublicHttps(url) }.code, url)
        }
    }

    @Test
    fun pluginCommandsTimeOutAndRunWithACleanEnvironment() = runBlocking {
        val slow = assertFailsWith<PluginException> { runBoundedCommand(listOf("sleep", "5"), timeoutMs = 200) }
        assertEquals("timeout", slow.code)
        // HOME is not passed through, so the shell sees it unset.
        val out = runBoundedCommand(listOf("sh", "-c", "echo \${HOME:-none}"), timeoutMs = 5_000)
        assertEquals("none", out.trim())
    }
}
