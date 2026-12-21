package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.StateMachine
import com.homecore.smarthome.template.TemplateException
import com.homecore.smarthome.template.TemplateState
import com.homecore.smarthome.template.jsonToValue
import com.homecore.smarthome.template.pyStr
import com.homecore.smarthome.template.toDoubleOrNull
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalTime
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** Evaluates conditions (HA semantics) and records each one in the run's trace. */
class ConditionChecker(private val env: AutomationEnv) {

    /** All of [conditions] (AND); records `"$prefix/<i>"` steps. A disabled condition counts as true. */
    fun all(conditions: List<ConditionConfig>, vars: Map<String, Any?>, trace: RunTrace?, prefix: String): Boolean =
        conditions.withIndex().all { (i, c) -> check(c, vars, trace, "$prefix/$i") }

    fun check(c: ConditionConfig, vars: Map<String, Any?>, trace: RunTrace? = null, path: String = "condition"): Boolean {
        if (!c.enabled) return true
        val step = trace?.step(path, env.now()) ?: -1
        return try {
            val r = eval(c, vars, trace, path)
            trace?.complete(step, resultOf("result" to r))
            r
        } catch (e: TemplateException) {
            trace?.complete(step, resultOf("result" to false), error = e.message)
            env.warn("Condition $path: ${e.message}")
            false
        } catch (e: ConfigException) {
            trace?.complete(step, resultOf("result" to false), error = e.message)
            false
        }
    }

    private fun eval(c: ConditionConfig, vars: Map<String, Any?>, trace: RunTrace?, path: String): Boolean = when (c) {
        is ConditionConfig.And -> c.conditions.withIndex().all { (i, x) -> check(x, vars, trace, "$path/conditions/$i") }
        is ConditionConfig.Or -> c.conditions.withIndex().any { (i, x) -> check(x, vars, trace, "$path/conditions/$i") }
        is ConditionConfig.Not -> c.conditions.withIndex().none { (i, x) -> check(x, vars, trace, "$path/conditions/$i") }
        is ConditionConfig.Template -> env.renderBool(c.valueTemplate, vars)
        is ConditionConfig.Trigger -> {
            val id = ((vars["trigger"] as? Map<*, *>)?.get("id"))?.let(::pyStr)
            id != null && id in c.ids
        }
        is ConditionConfig.Zone -> {
            val zone = env.state(env.renderString(c.zone, vars))
            zone != null && c.entityIds.map { env.renderString(it, vars) }.all { id ->
                val tracker = env.state(id)
                tracker != null && com.homecore.smarthome.presence.Geo.contains(zone, tracker) == true
            }
        }
        is ConditionConfig.State -> {
            val forDur = env.renderDuration(c.forDuration, vars)
            val ids = c.entityIds.map { env.renderString(it, vars) }
            val one = { id: String ->
                val s = env.state(id)
                s != null && run {
                    val value = if (c.attribute != null) s.attributes[c.attribute]?.let { attrString(it) } ?: "None" else s.state
                    value in c.states && (forDur == null || env.now() - s.lastChanged >= forDur)
                }
            }
            if (c.matchAny) ids.any(one) else ids.all(one)
        }
        is ConditionConfig.NumericState -> c.entityIds.map { env.renderString(it, vars) }.all { id ->
            val s = env.state(id) ?: return@all false
            val v = numericValue(env, s, c.attribute, c.valueTemplate, vars) ?: return@all false
            inRange(v, threshold(env, c.above, vars), threshold(env, c.below, vars), c.above != null, c.below != null)
        }
        is ConditionConfig.Time -> timeCondition(c, vars)
        is ConditionConfig.Sun -> sunCondition(c, vars)
    }

    private fun timeCondition(c: ConditionConfig.Time, vars: Map<String, Any?>): Boolean {
        val now = env.now().toLocalDateTime(env.timeZone)
        if (c.weekdays != null && TimeSpec.WEEKDAYS[now.dayOfWeek.ordinal] !in c.weekdays) return false
        val t = now.time
        val after = c.after?.let { timeOf(it, vars) }
        val before = c.before?.let { timeOf(it, vars) }
        return when {
            after == null && before == null -> true
            after == null -> t < before!!
            before == null -> t >= after
            after <= before -> t >= after && t < before
            else -> t >= after || t < before // wraps midnight
        }
    }

    /** A time string, or an `input_datetime` / timestamp sensor entity's time of day. */
    private fun timeOf(e: JsonElement, vars: Map<String, Any?>): LocalTime? {
        val s = (env.render(e, vars) as? JsonPrimitive)?.content ?: return null
        TimeSpec.parseTime(s)?.let { return it }
        val st = env.state(s) ?: return null
        val a = st.attributes
        val h = (a["hour"] as? JsonPrimitive)?.content?.toIntOrNull()
        if (h != null) return LocalTime(h, (a["minute"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0, (a["second"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0)
        return com.homecore.smarthome.template.Builtins.parseDateTime(st.state, env.timeZone)?.toLocalDateTime(env.timeZone)?.time
            ?: TimeSpec.parseTime(st.state)
    }

    private fun sunCondition(c: ConditionConfig.Sun, vars: Map<String, Any?>): Boolean {
        val loc = env.location.value
        if (!loc.hasCoordinates) throw ConfigException("Sun condition needs the home's latitude and longitude")
        val now = env.now()
        val today = now.toLocalDateTime(env.timeZone).date
        fun event(name: String, offset: JsonElement?): Instant? =
            SunCalc.event(today, loc.latitude!!, loc.longitude!!, env.timeZone, name == "sunrise")?.plus(env.renderDuration(offset, vars) ?: kotlin.time.Duration.ZERO)
        val after = c.after?.let { event(it, c.afterOffset) }
        val before = c.before?.let { event(it, c.beforeOffset) }
        // HA special case: after sunset + before sunrise means "at night" (across midnight).
        if (c.after == "sunset" && c.before == "sunrise") return (after != null && now >= after) || (before != null && now < before)
        if (c.before != null && (before == null || now >= before)) return false
        if (c.after != null && (after == null || now < after)) return false
        return true
    }

    companion object {
        fun attrString(e: JsonElement): String = when (e) {
            is JsonPrimitive -> e.content
            JsonNull -> "None"
            else -> pyStr(jsonToValue(e))
        }

        fun inRange(v: Double, above: Double?, below: Double?, hasAbove: Boolean, hasBelow: Boolean): Boolean =
            (!hasAbove || (above != null && v > above)) && (!hasBelow || (below != null && v < below))

        /** The numeric value an `above`/`below` check uses: the state, an attribute, or a value_template (with `state`). */
        fun numericValue(env: AutomationEnv, s: EntityState, attribute: String?, valueTemplate: String?, vars: Map<String, Any?>): Double? {
            if (valueTemplate != null) {
                val v = env.template(valueTemplate).renderNative(env, vars + ("state" to TemplateState(s, env.timeZone)))
                return toDoubleOrNull(v)
            }
            if (attribute != null) return (s.attributes[attribute] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() }
            return s.state.toDoubleOrNull()?.takeIf { it.isFinite() }
        }

        /** A number, or an entity id whose state is a number (`input_number.max_temp`). */
        fun threshold(env: AutomationEnv, e: JsonElement?, vars: Map<String, Any?>): Double? {
            e ?: return null
            val r = env.render(e, vars) as? JsonPrimitive ?: return null
            r.doubleOrNull?.let { if (!r.isString || r.content.toDoubleOrNull() != null) return it }
            if (r.isString && StateMachine.isValidEntityId(r.content)) return env.state(r.content)?.state?.toDoubleOrNull()
            return r.content.toDoubleOrNull()
        }
    }
}
