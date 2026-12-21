package com.homecore.smarthome.domains

import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EntityRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** One code that may arm / disarm a panel: [hash] only ([CodeHasher]); [userId] ties it to a HomeCore user. */
@Serializable
data class AlarmCode(val name: String, val hash: String, @SerialName("user_id") val userId: String? = null)

/** Configuration of a manual alarm panel (HA `manual` platform). Times are seconds, per armed state. */
@Serializable
data class AlarmConfig(
    val id: String,
    val name: String,
    @SerialName("name_ar") val nameAr: String? = null,
    val codes: List<AlarmCode> = emptyList(),
    /** `number` or `text`; shown to keypads. */
    @SerialName("code_format") val codeFormat: String = "number",
    @SerialName("code_arm_required") val codeArmRequired: Boolean = true,
    @SerialName("arming_time") val armingTime: Map<String, Int> = mapOf(ARMED_AWAY to 60, ARMED_VACATION to 60, ARMED_HOME to 0, ARMED_NIGHT to 0, ARMED_CUSTOM_BYPASS to 0),
    @SerialName("delay_time") val delayTime: Map<String, Int> = mapOf(ARMED_AWAY to 30, ARMED_VACATION to 30, ARMED_HOME to 30, ARMED_NIGHT to 15, ARMED_CUSTOM_BYPASS to 30),
    @SerialName("trigger_time") val triggerTime: Int = 120,
    @SerialName("disarm_after_trigger") val disarmAfterTrigger: Boolean = false,
    /** Which armed states the panel offers. */
    @SerialName("arming_states") val armingStates: List<String> = listOf(ARMED_AWAY, ARMED_HOME, ARMED_NIGHT, ARMED_VACATION, ARMED_CUSTOM_BYPASS),
    /** Failed code attempts allowed before a lockout. */
    @SerialName("max_attempts") val maxAttempts: Int = 5,
    @SerialName("lockout_seconds") val lockoutSeconds: Int = 60,
) {
    companion object {
        const val DISARMED = "disarmed"; const val ARMING = "arming"; const val PENDING = "pending"; const val TRIGGERED = "triggered"
        const val ARMED_HOME = "armed_home"; const val ARMED_AWAY = "armed_away"; const val ARMED_NIGHT = "armed_night"
        const val ARMED_VACATION = "armed_vacation"; const val ARMED_CUSTOM_BYPASS = "armed_custom_bypass"
        val ARMED = setOf(ARMED_HOME, ARMED_AWAY, ARMED_NIGHT, ARMED_VACATION, ARMED_CUSTOM_BYPASS)
        val FEATURES = mapOf(ARMED_HOME to 1, ARMED_AWAY to 2, ARMED_NIGHT to 4, ARMED_CUSTOM_BYPASS to 16, ARMED_VACATION to 32) // + trigger 8
    }
}

/** A code was wrong, missing, or the panel is locked out. The message never contains the code. */
class AlarmCodeException(message: String) : ConfigException(message)

/**
 * Who acts on a panel. [system] is an internal call (an automation, the local hub) and is trusted; any other caller is
 * a signed-in user ([userId], [isAdmin]) or an unauthenticated transport ([source] only).
 */
data class AlarmCaller(val isAdmin: Boolean = false, val userId: String? = null, val source: String? = null, val system: Boolean = false) {
    companion object {
        val SYSTEM = AlarmCaller(isAdmin = true, system = true)

        /** Internal calls carry no user, admin flag or transport; everything the API layer sends has one of them. */
        fun of(context: Context): AlarmCaller = AlarmCaller(
            isAdmin = context.isAdmin == true,
            userId = context.userId,
            source = context.source,
            system = context.userId == null && context.isAdmin == null && context.source == null,
        )
    }
}

/**
 * The manual alarm state machine: `disarmed` → `arming` (arming time) → `armed_*`; a trigger while armed →
 * `pending` (delay time) → `triggered` (trigger time) → back to the armed state (or `disarmed`).
 *
 * Codes: once the panel is not disarmed, every change of state (arm to another mode, disarm, arm while pending or
 * triggered) needs a valid code; disarming always does. A panel with no codes can only be armed, disarmed or triggered
 * by an admin. Failed codes are counted by [attempts] (per caller, and panel-wide): after too many, the panel refuses
 * codes for an escalating lockout. A code tied to a user only works for that user, or an admin.
 *
 * [snapshot] holds the state, the armed target and the remaining timer so a restart resumes the same situation.
 */
class ManualAlarm(
    private val runtime: EntityRuntime,
    var config: AlarmConfig,
    val attempts: CodeAttempts = CodeAttempts(),
    private val onPersist: () -> Unit = {},
) {
    val entityId = "alarm_control_panel.${config.id}"
    var state: String = AlarmConfig.DISARMED; private set
    private var armedState: String? = null   // the armed state being entered / held
    private var previousState: String? = null
    private var changedBy: String? = null
    private var job: Job? = null
    private var deadlineMs: Long? = null
    private var scope: CoroutineScope? = null

    /** Resumes from [snapshot] (see [snapshot]): an arming panel is armed at once, pending and triggered keep their timers. */
    fun start(scope: CoroutineScope, snapshot: JsonObject?) {
        this.scope = scope
        val now = nowMs()
        val saved = (snapshot?.get("state") as? JsonPrimitive)?.content
        val armed = snapshot?.str("armed")?.takeIf { it in AlarmConfig.ARMED }
        val previous = snapshot?.str("previous")?.takeIf { it in AlarmConfig.ARMED }
        val deadline = (snapshot?.get("deadline_ms") as? JsonPrimitive)?.long
        val remaining = deadline?.let { it - now } ?: 0L
        when {
            saved == AlarmConfig.ARMING && armed != null -> { armedState = armed; state = armed }
            saved == AlarmConfig.PENDING && previous != null -> {
                armedState = previous; previousState = previous; state = AlarmConfig.PENDING
                timer(remaining) { enterTriggered(previous) }
            }
            saved == AlarmConfig.TRIGGERED && previous != null -> {
                armedState = previous; previousState = previous; state = AlarmConfig.TRIGGERED
                timer(remaining) { endTrigger(previous) }
            }
            saved != null && saved in AlarmConfig.ARMED -> { armedState = saved; state = saved }
            else -> state = AlarmConfig.DISARMED
        }
        publish()
    }

    fun stop() { job?.cancel(); job = null; deadlineMs = null }

    /** Everything needed to resume after a restart (no codes, no lockout counters). */
    fun snapshot(): JsonObject = buildJsonObject {
        put("state", state)
        armedState?.let { put("armed", it) }
        previousState?.let { put("previous", it) }
        deadlineMs?.let { put("deadline_ms", it) }
    }

    /** Arms into [target] (`armed_away`…). A panel that is not disarmed needs a valid code to change its mode. */
    fun arm(target: String, code: String?, caller: AlarmCaller = AlarmCaller.SYSTEM) {
        if (target !in AlarmConfig.ARMED || target !in config.armingStates) throw ConfigException("$target is not supported by $entityId")
        val needed = state != AlarmConfig.DISARMED || config.codeArmRequired
        val matched = authorize(code, needed, caller)
        changedBy = matched?.name ?: caller.userId ?: changedBy
        stopTimer()
        armedState = target
        val wait = config.armingTime[target] ?: 0
        if (wait > 0 && state == AlarmConfig.DISARMED) {
            set(AlarmConfig.ARMING)
            timer(wait * 1000L) { set(target) }
        } else {
            previousState = null
            set(target)
        }
    }

    fun disarm(code: String?, caller: AlarmCaller = AlarmCaller.SYSTEM) {
        val matched = authorize(code, required = true, caller)
        changedBy = matched?.name ?: caller.userId ?: changedBy
        stopTimer()
        armedState = null
        previousState = null
        set(AlarmConfig.DISARMED)
    }

    /**
     * Sets the alarm off (an intrusion). Ignored while disarmed or already pending / triggered. A user or an
     * unauthenticated caller needs a valid code; an admin does not.
     */
    fun trigger(code: String? = null, caller: AlarmCaller = AlarmCaller.SYSTEM) {
        if (!caller.system && !caller.isAdmin) authorize(code, required = true, caller)
        val armed = state.takeIf { it in AlarmConfig.ARMED } ?: return
        stopTimer()
        previousState = armed
        val delayMs = (config.delayTime[armed] ?: 0) * 1000L
        if (delayMs > 0) {
            set(AlarmConfig.PENDING)
            timer(delayMs) { enterTriggered(armed) }
        } else enterTriggered(armed)
    }

    /** Admin recovery: forgets every failed code and lockout of this panel. */
    fun clearLockout() {
        attempts.clear()
        publish()
        onPersist()
    }

    private fun enterTriggered(armed: String) {
        set(AlarmConfig.TRIGGERED)
        val t = config.triggerTime * 1000L
        if (t > 0) timer(t) { endTrigger(armed) }
    }

    private fun endTrigger(armed: String) {
        if (config.disarmAfterTrigger) { armedState = null; previousState = null; set(AlarmConfig.DISARMED) } else set(armed)
    }

    /**
     * Decides whether [caller] may do something that needs [required] code. Returns the matching code (null when none
     * was needed). Throws [AlarmCodeException] otherwise.
     */
    private fun authorize(code: String?, required: Boolean, caller: AlarmCaller): AlarmCode? {
        if (caller.system) return null
        if (config.codes.isEmpty()) {
            if (!caller.isAdmin) throw AlarmCodeException("No code is set for $entityId: only an admin can do this")
            return null
        }
        if (code == null && !required) return null
        if (code == null) throw AlarmCodeException("A code is required")
        return verify(code, caller)
    }

    /** Checks [code] against the panel, counting the attempt (reserved before the check, settled after it). */
    private fun verify(code: String, caller: AlarmCaller): AlarmCode {
        val now = nowMs()
        val attempt = when (val r = attempts.begin(CodeAttempts.keysFor(caller.userId, caller.source), now)) {
            is CodeAttempts.Attempt.LockedOut -> { onPersist(); throw AlarmCodeException(lockedMessage(r.untilMs, now)) }
            is CodeAttempts.Attempt.Allowed -> r
        }
        val hit = try {
            matchCode(code, caller)
        } catch (e: Throwable) {
            attempts.end(attempt, correct = false, nowMs = now)
            throw e
        }
        attempts.end(attempt, correct = hit != null, nowMs = now)
        publish()   // a wrong code may start a lockout; expose locked_out_until right away
        onPersist()
        if (hit != null) return hit
        val lockedUntil = attempts.lockedUntil(now)
        throw AlarmCodeException(if (lockedUntil != null) lockedMessage(lockedUntil, now) else "Invalid code")
    }

    private fun matchCode(code: String, caller: AlarmCaller): AlarmCode? {
        if (code.isEmpty() || code.length > 32) return null
        return config.codes.firstOrNull { c ->
            (c.userId == null || caller.isAdmin || c.userId == caller.userId) && CodeHasher.verify(code, c.hash)
        }
    }

    private fun lockedMessage(untilMs: Long, nowMs: Long): String =
        "Too many wrong codes: locked for ${((untilMs - nowMs + 999) / 1000).coerceAtLeast(1)} seconds"

    private fun timer(ms: Long, then: () -> Unit) {
        stopTimer()
        val sc = scope
        if (sc == null || ms <= 0) { then(); return }
        deadlineMs = nowMs() + ms
        job = sc.launch {
            delay(ms)
            job = null
            deadlineMs = null
            then()
        }
        onPersist()   // the snapshot now carries the deadline, so a restart resumes this timer
    }

    private fun stopTimer() { job?.cancel(); job = null; deadlineMs = null }

    private fun set(s: String) {
        if (s != AlarmConfig.PENDING && s != AlarmConfig.TRIGGERED) previousState = if (s == AlarmConfig.DISARMED) null else previousState
        state = s
        publish()
        onPersist()
    }

    private fun nowMs(): Long = runtime.time.now().toEpochMilliseconds()

    fun publish() {
        val c = config
        val lockedUntil = attempts.lockedUntil(nowMs())
        runtime.states.set(entityId, state, buildJsonObject {
            put("friendly_name", c.name)
            c.nameAr?.let { put("friendly_name_ar", it) }
            put("code_format", if (c.codes.isEmpty()) null else c.codeFormat)
            put("code_arm_required", c.codeArmRequired && c.codes.isNotEmpty())
            put("changed_by", changedBy)
            put("supported_features", c.armingStates.sumOf { AlarmConfig.FEATURES[it] ?: 0 } + 8)
            if (state == AlarmConfig.ARMING || state == AlarmConfig.PENDING) {
                put("next_state", if (state == AlarmConfig.ARMING) armedState else AlarmConfig.TRIGGERED)
                put("previous_state", previousState)
            }
            putJsonArray("arming_states") { c.armingStates.forEach { add(JsonPrimitive(it)) } }
            lockedUntil?.let { put("locked_out_until", Instant.fromEpochMilliseconds(it).toString()) }
        }, context = Context())
    }
}

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
