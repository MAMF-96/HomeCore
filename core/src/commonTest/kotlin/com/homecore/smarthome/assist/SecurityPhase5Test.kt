package com.homecore.smarthome.assist

import com.homecore.smarthome.automation.AutomationHarness
import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.automation.json
import com.homecore.smarthome.domains.AlarmCodeException
import com.homecore.smarthome.domains.CodeAttempts
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.ServiceRegistry
import com.homecore.smarthome.integration.entity.redactSecrets
import com.homecore.smarthome.system.Caller
import com.homecore.smarthome.system.SystemApiException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Phase 5 security: alarm codes and lockouts, Assist confirmations, intent scripts, redaction. */
class SecurityPhase5Test {
    private val house = "alarm_control_panel.house"

    private fun user(id: String) = Context(userId = id, isAdmin = false, source = "ws")
    private val admin = Context(userId = "admin", isAdmin = true, source = "ws")

    /** A panel with code 1234, a 60 s arming time away, a 30 s delay away and a 3-attempt lockout of 60 s. */
    private suspend fun TestScope.panel(withCode: Boolean = true): AutomationHarness {
        val h = AutomationHarness(this)
        h.start()
        val base = arrayOf<Pair<String, Any?>>(
            "domain" to "alarm_control_panel", "name" to "House",
            "arming_time" to json("armed_away" to 60, "armed_home" to 0), "delay_time" to json("armed_away" to 30, "armed_home" to 0),
            "trigger_time" to 120, "max_attempts" to 3, "lockout_seconds" to 60,
        )
        h.system.domains.create(json(*(if (withCode) base + ("code" to "1234") else base)))
        testScheduler.runCurrent()
        return h
    }

    private suspend fun AutomationHarness.alarm(service: String, code: String? = null, context: Context = user("owner")) =
        runtime.services.call(
            "alarm_control_panel", service,
            if (code == null) json("entity_id" to house) else json("entity_id" to house, "code" to code),
            context = context,
        )

    // ------------------------------------------------------------------ alarm: codes for every change

    @Test
    fun changingAnArmedPanelNeedsACode() = runTest {
        val h = panel()
        h.alarm("alarm_arm_home", "1234").getOrThrow()
        assertTrue(h.alarm("alarm_arm_away").isFailure, "armed_home to armed_away needs a code")
        assertEquals("armed_home", h.state(house))
        h.alarm("alarm_arm_away", "1234").getOrThrow()
        assertEquals("armed_away", h.state(house))
    }

    @Test
    fun armingWhilePendingOrTriggeredNeedsAValidCode() = runTest {
        val h = panel()
        h.alarm("alarm_arm_home", "1234").getOrThrow()
        h.alarm("alarm_trigger", "1234").getOrThrow()
        assertEquals("triggered", h.state(house))
        assertTrue(h.alarm("alarm_arm_away").isFailure, "no code while triggered")
        assertTrue(h.alarm("alarm_arm_away", "0000").exceptionOrNull() is AlarmCodeException, "wrong code while triggered")
        assertEquals("triggered", h.state(house))
        h.alarm("alarm_arm_away", "1234").getOrThrow()
        assertEquals("armed_away", h.state(house))
    }

    @Test
    fun aPanelWithoutCodesIsAdminOnly() = runTest {
        val h = panel(withCode = false)
        assertTrue(h.alarm("alarm_arm_home", context = user("owner")).exceptionOrNull() is AlarmCodeException)
        h.alarm("alarm_arm_home", context = admin).getOrThrow()
        assertEquals("armed_home", h.state(house))
        assertTrue(h.alarm("alarm_disarm", context = user("owner")).isFailure)
        h.alarm("alarm_disarm", context = admin).getOrThrow()
        assertEquals("disarmed", h.state(house))
    }

    @Test
    fun theLastCodeCannotGoWhileAnswerIsNeeded() = runTest {
        val h = panel()
        val refused = runCatching { h.system.domains.removeAlarmCode(house, "default") }.exceptionOrNull()
        assertTrue(refused is ConfigException, "the last code may not go while code_arm_required is on")
        h.system.domains.setAlarmCode(house, "bob", "5555", "u2")
        h.system.domains.removeAlarmCode(house, "default")
        assertTrue(h.system.domains.list().toString().contains("bob"))
    }

    @Test
    fun aTriggerNeedsAdminOrAValidCode() = runTest {
        val h = panel()
        h.alarm("alarm_arm_home", "1234").getOrThrow()
        assertTrue(h.alarm("alarm_trigger").isFailure, "a user without a code cannot trigger")
        assertEquals("armed_home", h.state(house))
        h.alarm("alarm_trigger", "1234").getOrThrow()
        assertEquals("triggered", h.state(house))
        h.alarm("alarm_disarm", "1234").getOrThrow()
        h.alarm("alarm_arm_home", "1234").getOrThrow()
        h.alarm("alarm_trigger", context = admin).getOrThrow()
        assertEquals("triggered", h.state(house))
    }

    @Test
    fun aUserBoundCodeWorksOnlyForThatUser() = runTest {
        val h = panel()
        h.system.domains.setAlarmCode(house, "Omar", "5678", "u2")
        h.alarm("alarm_arm_home", "5678", user("u2")).getOrThrow()
        assertTrue(h.alarm("alarm_disarm", "5678", user("u1")).exceptionOrNull() is AlarmCodeException)
        assertEquals("armed_home", h.state(house))
        h.alarm("alarm_disarm", "5678", admin).getOrThrow()
        assertEquals("disarmed", h.state(house))
    }

    // ------------------------------------------------------------------ alarm: lockouts

    @Test
    fun lockoutIsPerUserAndSourceAndAdminCanClearIt() = runTest {
        val h = panel()
        h.alarm("alarm_arm_home", "1234", user("good")).getOrThrow()
        repeat(3) { assertTrue(h.alarm("alarm_disarm", "0000", user("bad")).isFailure) }
        assertTrue(h.alarm("alarm_disarm", "1234", user("bad")).exceptionOrNull()?.message?.contains("locked") == true)
        // The other user is not locked out by one user's wrong codes.
        h.alarm("alarm_disarm", "1234", user("good")).getOrThrow()
        assertEquals("disarmed", h.state(house))
        h.alarm("alarm_arm_home", "1234", user("good")).getOrThrow()
        // An admin clears the lockout; the right code works again at once.
        h.system.domains.clearLockout(house)
        h.alarm("alarm_disarm", "1234", user("bad")).getOrThrow()
        assertEquals("disarmed", h.state(house))
    }

    @Test
    fun lockoutSurvivesARestart() = runTest {
        val h = panel()
        repeat(3) { h.alarm("alarm_disarm", "0000", user("bad")) }
        h.system.stop()
        val h2 = AutomationHarness(this, h.store).also { it.start() }
        testScheduler.runCurrent()
        assertTrue(h2.alarm("alarm_disarm", "1234", user("bad")).isFailure, "still locked after a restart")
        h2.advance(61.seconds)
        h2.alarm("alarm_disarm", "1234", user("bad")).getOrThrow()
        assertEquals("disarmed", h2.state(house))
    }

    @Test
    fun parallelGuessesCannotOvershootTheLimit() {
        val attempts = CodeAttempts(CodeAttempts.Policy(maxAttempts = 3, baseLockoutSeconds = 60))
        val keys = CodeAttempts.keysFor("u1", "ws")
        val reserved = (1..3).map { attempts.begin(keys, 0) as CodeAttempts.Attempt.Allowed }
        assertTrue(attempts.begin(keys, 0) is CodeAttempts.Attempt.LockedOut, "a fourth guess is refused before it is checked")
        assertTrue(attempts.begin(CodeAttempts.keysFor("u2", "ws"), 0) is CodeAttempts.Attempt.Allowed, "another user is counted separately")
        reserved.forEach { attempts.end(it, correct = false, nowMs = 0) }
        assertNotNull(attempts.lockedUntil(1))
    }

    @Test
    fun lockoutsEscalateAndDecay() {
        val attempts = CodeAttempts(CodeAttempts.Policy(maxAttempts = 1, baseLockoutSeconds = 60))
        val keys = CodeAttempts.keysFor("u1", "ws")
        fun failOnce(now: Long): Long {
            val a = attempts.begin(keys, now) as CodeAttempts.Attempt.Allowed
            attempts.end(a, correct = false, nowMs = now)
            return attempts.lockedUntil(now)!!
        }
        assertEquals(60_000L, failOnce(0) - 0)
        assertEquals(120_000L, failOnce(60_001) - 60_001, "the second lockout doubles")
        // After a long quiet time the level is forgotten.
        assertEquals(60_000L, failOnce(60_001 + 120_001 + 60 * 60_000L + 1) - (60_001 + 120_001 + 60 * 60_000L + 1))
    }

    // ------------------------------------------------------------------ alarm: state survives a restart

    @Test
    fun armedStateSurvivesARestart() = runTest {
        val h = panel()
        h.alarm("alarm_arm_home", "1234").getOrThrow()
        h.system.stop()
        val h2 = AutomationHarness(this, h.store).also { it.start() }
        testScheduler.runCurrent()
        assertEquals("armed_home", h2.state(house))
    }

    @Test
    fun anArmingPanelIsArmedAtOnceAfterARestart() = runTest {
        val h = panel()
        h.alarm("alarm_arm_away", "1234").getOrThrow()
        assertEquals("arming", h.state(house))
        h.system.stop()
        val h2 = AutomationHarness(this, h.store).also { it.start() }
        testScheduler.runCurrent()
        assertEquals("armed_away", h2.state(house), "the house is guarded, not left unguarded")
    }

    @Test
    fun aPendingAlarmKeepsItsTimerAcrossARestart() = runTest {
        val h = panel()
        h.alarm("alarm_arm_away", "1234").getOrThrow()
        h.advance(61.seconds)
        h.alarm("alarm_trigger", "1234").getOrThrow()
        assertEquals("pending", h.state(house))
        h.advance(10.seconds)
        h.system.stop()
        val h2 = AutomationHarness(this, h.store).also { it.start() }
        testScheduler.runCurrent()
        assertEquals("pending", h2.state(house))
        h2.advance(21.seconds)
        assertEquals("triggered", h2.state(house), "the remaining 20 s of the delay, not a fresh 30 s")
    }

    // ------------------------------------------------------------------ lock codes

    @Test
    fun lockCodesLockOutLikeAlarms() = runTest {
        val h = AutomationHarness(this)
        h.start()
        val lock = h.system.domains.create(json("domain" to "lock", "name" to "Shed", "code" to "4321"))
        testScheduler.runCurrent()
        repeat(5) { assertTrue(h.runtime.services.call("lock", "unlock", json("entity_id" to lock, "code" to "0000")).isFailure) }
        val sixth = h.runtime.services.call("lock", "unlock", json("entity_id" to lock, "code" to "4321")).exceptionOrNull()
        assertTrue(sixth?.message?.contains("Too many") == true, sixth?.message)
        h.advance(61.seconds)
        h.runtime.services.call("lock", "unlock", json("entity_id" to lock, "code" to "4321")).getOrThrow()
        assertEquals("unlocked", h.state(lock))
    }

    // ------------------------------------------------------------------ redaction and traces

    @Test
    fun codeKeysAreKeptOutOfTheBus() {
        val data = ServiceRegistry.withoutSecrets(json("code" to "1234", "pin" to "9", "passcode" to "x", "alarm_code" to "y", "code_format" to "number"))
        assertEquals(setOf("code_format"), data.keys)
    }

    @Test
    fun codesInTextAreRedacted() {
        assertFalse("1234" in redactSecrets("""{"code": "1234", "name": "x"}"""))
        assertFalse("9999" in redactSecrets("set pin=9999&mode=away"))
        // Ordinary words stay readable.
        assertEquals("error code 404", redactSecrets("error code 404"))
    }

    // ------------------------------------------------------------------ Assist: confirmations and scripts

    private suspend fun TestScope.assist(): AutomationHarness {
        val h = assistHome()
        h.runtime.states.set("scene.movie_night", "off", json("friendly_name" to "Movie night"))
        return h
    }

    @Test
    fun scenesAndScriptsAskFirstUnlessAdminOptsOut() = runTest {
        val h = assist()
        val calls = mutableListOf<ServiceCall>()
        h.runtime.services.register("scene", "turn_on") { calls += it }
        val asked = h.system.assist.agent.process("turn on movie night", "en", "c1", AssistCaller("u1", isAdmin = false))
        assertTrue(asked.extra?.get("requires_confirmation") != null, asked.toJson().toString())
        assertTrue(calls.isEmpty())
        h.system.assist.saveSettings(h.system.assist.settings.value.copy(noConfirm = setOf("scene.movie_night")))
        val done = h.system.assist.agent.process("turn on movie night", "en", "c2", AssistCaller("u1", isAdmin = false))
        assertEquals("action_done", done.responseType, done.toJson().toString())
        assertEquals(1, calls.size)
    }

    @Test
    fun aConfirmationBelongsToTheUserWhoAskedForIt() = runTest {
        val h = assist()
        val calls = mutableListOf<ServiceCall>()
        h.runtime.services.register("scene", "turn_on") { calls += it }
        val agent = h.system.assist.agent
        agent.process("turn on movie night", "en", "shared", AssistCaller("u1", isAdmin = false))
        // Another user saying yes in the same conversation confirms nothing.
        agent.process("yes", "en", "shared", AssistCaller("u2", isAdmin = false))
        assertTrue(calls.isEmpty(), "u2 must not confirm u1's request")
        // The asker's yes does.
        agent.process("turn on movie night", "en", "shared", AssistCaller("u1", isAdmin = false))
        agent.process("yes", "en", "shared", AssistCaller("u1", isAdmin = false))
        assertEquals(1, calls.size)
    }

    @Test
    fun intentScriptsNeedAdminOrAllowUsers() = runTest {
        val h = assistHome()
        val agent = h.system.assist.agent
        val script = { allow: Boolean -> com.homecore.smarthome.assist.IntentScript(
            speech = "Done.",
            action = JsonArray(listOf(buildJsonObject {
                put("action", "light.turn_on")
                put("target", buildJsonObject { put("entity_id", "light.kitchen_ceiling") })
            })),
            allowUsers = allow,
        ) }
        h.system.assist.saveSettings(h.system.assist.settings.value.copy(
            customSentences = listOf(CustomSentences(intent = "HomeCoreRunTest", language = "en", sentences = listOf("run the kitchen check"))),
            intentScripts = mapOf("HomeCoreRunTest" to script(false)),
        ))
        val refused = agent.process("run the kitchen check", "en", "c1", AssistCaller("u1", isAdmin = false))
        assertEquals("not_allowed", refused.errorCode, refused.toJson().toString())
        assertEquals("off", h.state("light.kitchen_ceiling"))
        h.system.assist.saveSettings(h.system.assist.settings.value.copy(intentScripts = mapOf("HomeCoreRunTest" to script(true))))
        agent.process("run the kitchen check", "en", "c2", AssistCaller("u1", isAdmin = false))
        assertEquals("on", h.state("light.kitchen_ceiling"), "allow_users lets the user run it")
    }

    @Test
    fun pluginSentencesAreNamespacedAndNotBoosted() = runTest {
        val h = assistHome()
        h.system.assist.saveSettings(h.system.assist.settings.value.copy(
            customSentences = listOf(CustomSentences(intent = "plugin:demo_plugin:weather", language = "en", sentences = listOf("what is the weather report"))),
        ))
        val rec = h.system.assist.agent.recognize("what is the weather report", "en")
        assertNotNull(rec)
        assertEquals("plugin:demo_plugin:weather", rec.intent)
        assertTrue(rec.score < 100.0, "a plugin sentence gets no custom boost: ${rec.score}")
    }

    @Test
    fun aWildcardSlotCannotNameAnEntity() = runTest {
        val h = assistHome()
        val bad = JsonArray(listOf(buildJsonObject {
            put("action", "light.turn_on")
            put("target", buildJsonObject { put("entity_id", "{{ slots.item }}") })
        }))
        val error = runCatching {
            h.system.assist.saveSettings(h.system.assist.settings.value.copy(
                intentScripts = mapOf("HomeCoreWild" to com.homecore.smarthome.assist.IntentScript(action = bad)),
            ))
        }.exceptionOrNull()
        assertTrue(error is ConfigException, "a free-text slot may not become an entity id")
    }

    @Test
    fun assistExposeListIsAdminOnly() = runTest {
        val h = assistHome()
        val denied = runCatching { h.system.features.handle("assist/expose/list", JsonObject(emptyMap()), Caller(isAdmin = false, userId = "u1")) }.exceptionOrNull()
        assertTrue(denied is SystemApiException && denied.code == "unauthorized", denied.toString())
        assertNotNull(h.system.features.handle("assist/expose/list", JsonObject(emptyMap()), Caller(isAdmin = true, userId = "admin")))
    }

    @Test
    fun pipelineFailuresAreDescribedGenerically() = runTest {
        val h = assistHome()
        h.system.assist.stt = object : SpeechToText {
            override suspend fun transcribe(audio: PcmAudio, language: String?): String = throw IllegalStateException("socket to 10.0.0.5:10300 refused")
        }
        val events = mutableListOf<Pair<String, JsonObject>>()
        h.system.assist.runPipeline("stt", "intent", null, PcmAudio(16000, 2, 1, ByteArray(10)), "en", null, AssistCaller("u1"), emit = { t, d -> events += t to d })
        val error = events.first { it.first == "error" }.second
        assertEquals("pipeline-failed", error["code"]!!.jsonPrimitive.content)
        assertFalse("10.0.0.5" in error.toString(), error.toString())
    }
}
