package com.homecore.server

import com.homecore.server.auth.SetupCode
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Item 1: onboarding needs the one-time setup code (or the legacy owner token), and the code's file goes away after it. */
class OnboardingSetupCodeTest {

    @Test
    fun issuedCodeIsWrittenOwnerOnlyAndOnlyItsDigestIsKept() {
        val dir = Files.createTempDirectory("setup-code-test")
        try {
            val file = dir.resolve(SetupCode.FILE_NAME)
            val issued = SetupCode.issue(file)
            assertTrue(Regex("^[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}$").matches(issued.code), issued.code)
            assertEquals(issued.code, Files.readString(file).trim())
            if (file.fileSystem.supportedFileAttributeViews().contains("posix")) {
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file))
            }
            // Case, dashes and spaces do not matter when typing; a different code does not match.
            assertTrue(issued.setup.matches(issued.code.lowercase().replace('-', ' ')))
            assertFalse(issued.setup.matches("AAAA-AAAA-AAAA"))
            assertFalse(issued.setup.matches(null))

            issued.setup.discard()
            assertFalse(Files.exists(file), "the file is deleted with the code")
            assertFalse(issued.setup.matches(issued.code), "a discarded code never matches again")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun onboardingRequiresTheSetupCodeAndDeletesItsFileAfterwards() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            assertTrue(Files.exists(h.setupFile))

            // No code, or a wrong one: refused, and the owner is not created.
            assertEquals(HttpStatusCode.Forbidden, client.postJson("/api/onboarding/users", buildJsonObject {
                put("username", "alice"); put("password", "correct horse")
            }).status)
            assertEquals(HttpStatusCode.Forbidden, client.postJson("/api/onboarding/users", buildJsonObject {
                put("username", "alice"); put("password", "correct horse"); put("setup_code", "AAAA-AAAA-AAAA")
            }).status)
            assertFalse(h.auth.hasUsers())
            assertTrue(Files.exists(h.setupFile))

            // The right code (typed loosely) onboards, and the file is gone afterwards.
            val ok = client.postJson("/api/onboarding/users", buildJsonObject {
                put("username", "alice"); put("password", "correct horse"); put("setup_code", TEST_SETUP_CODE.lowercase())
            })
            assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
            assertTrue(h.auth.hasUsers())
            assertFalse(Files.exists(h.setupFile))
            assertEquals(HttpStatusCode.Forbidden, client.onboard(TEST_SETUP_CODE, username = "mallory").status)
        }
    }

    @Test
    fun legacyOwnerTokenIsAcceptedForOnboardingAsBearer() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            val response = client.postJson("/api/onboarding/users", buildJsonObject {
                put("username", "alice"); put("password", "correct horse")
            }, token = h.owner)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertTrue(h.auth.hasUsers())
        }
    }

}
