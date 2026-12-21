package com.homecore.smarthome.assist

import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.abs
import kotlin.math.roundToInt

/** One state change from the history (the logbook / recorder). */
data class StateRecord(val entityId: String, val state: String, val time: Instant)

/** A suggested automation (or an insight with one attached). [automation] is a draft for the editor, never saved here. */
data class Suggestion(
    val id: String,
    /** `routine_time`, `routine_sun`, `presence_leave`, `presence_arrive`, `energy_left_on`, `energy_away`. */
    val kind: String,
    val entityId: String,
    val titleEn: String,
    val titleAr: String,
    val detailEn: String,
    val detailAr: String,
    /** 0..1 */
    val confidence: Double,
    val automation: JsonObject,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id); put("kind", kind); put("entity_id", entityId)
        put("title", titleEn); put("title_ar", titleAr); put("detail", detailEn); put("detail_ar", detailAr)
        put("confidence", (confidence * 100).roundToInt() / 100.0)
        put("automation", automation)
    }
}

/**
 * Finds habits in the history and proposes automations, with no external service:
 * - the same entity switched the same way at about the same time on most days → a time trigger, or a sun trigger
 *   when the times follow sunset / sunrise more closely than the clock;
 * - an entity switched off soon after everybody left (or on soon after somebody came home after dark) → a presence
 *   automation (a presence-based scene);
 * - energy insights: lights or switches left on overnight, or on for hours while nobody was home.
 * Entities already used by an automation and dismissed suggestions are skipped.
 */
class AutomationSuggestions(
    private val timeZone: TimeZone,
    /** Sunset / sunrise per local day, when the home location is known. */
    private val sunTimes: (LocalDate) -> Pair<Instant?, Instant?> = { null to null },
    private val names: (String) -> String = { it },
    private val minDays: Int = 4,
) {
    private val routineDomains = setOf("light", "switch", "cover", "fan", "media_player", "climate", "lock", "input_boolean")
    private val energyDomains = setOf("light", "switch", "fan", "climate", "media_player")

    fun suggest(history: List<StateRecord>, now: Instant, usedEntities: Set<String> = emptySet(), dismissed: Set<String> = emptySet()): List<Suggestion> {
        val sorted = history.sortedBy { it.time }
        val out = ArrayList<Suggestion>()
        out += routines(sorted)
        out += presence(sorted)
        out += energy(sorted, now)
        return out
            .filter { it.id !in dismissed && (it.kind.startsWith("energy") || it.entityId !in usedEntities) }
            .groupBy { it.id }.map { it.value.maxBy { s -> s.confidence } }
            .sortedByDescending { it.confidence }
            .take(MAX_SUGGESTIONS)
    }

    // ------------------------------------------------------------------------------------------------ routines

    private fun routines(history: List<StateRecord>): List<Suggestion> {
        val out = ArrayList<Suggestion>()
        val changes = transitions(history).filter { it.entityId.substringBefore('.') in routineDomains }
        for ((key, list) in changes.groupBy { it.entityId to it.state }) {
            val (entityId, state) = key
            if (state !in ON_STATES && state !in OFF_STATES) continue
            // One event per local day: the first of the day.
            val perDay = list.groupBy { it.time.toLocalDateTime(timeZone).date }.mapValues { it.value.first() }
            if (perDay.size < minDays) continue
            val minutes = perDay.values.map { minuteOfDay(it.time) }
            val center = circularMedian(minutes)
            val near = perDay.values.filter { circularDistance(minuteOfDay(it.time), center) <= 25 }
            if (near.size < minDays) continue
            val clockSpread = near.map { circularDistance(minuteOfDay(it.time), center) }.average()
            val days = perDay.size
            val confidence = (near.size.toDouble() / days.coerceAtLeast(7)).coerceAtMost(1.0) * (1.0 - clockSpread / 60.0).coerceIn(0.3, 1.0)
            val verb = if (state in ON_STATES) DomainActions.Verb.ON else DomainActions.Verb.OFF
            val domain = entityId.substringBefore('.')
            val service = DomainActions.service(domain, verb) ?: continue
            val name = names(entityId)
            val onWord = if (state in ON_STATES) ("turn on" to "تشغيل") else ("turn off" to "إطفاء")

            // Sun: offsets against sunset / sunrise that are tighter than the clock times.
            val sun = listOf("sunset", "sunrise").mapNotNull { event ->
                val offs = near.mapNotNull { r ->
                    val (set, rise) = sunTimes(r.time.toLocalDateTime(timeZone).date)
                    val ref = (if (event == "sunset") set else rise) ?: return@mapNotNull null
                    (r.time - ref).inWholeMinutes.toInt()
                }
                if (offs.size < near.size || offs.isEmpty()) return@mapNotNull null
                val med = offs.sorted()[offs.size / 2]
                val spread = offs.map { abs(it - med).toDouble() }.average()
                if (spread + 5 < clockSpread && abs(med) <= 90) Triple(event, med, spread) else null
            }.minByOrNull { it.third }

            val action = actionJson(domain, service, entityId)
            if (sun != null) {
                val (event, offset, _) = sun
                val offText = if (offset == 0) "" else (if (offset > 0) "+" else "-") + "00:${abs(offset).toString().padStart(2, '0')}:00"
                out += Suggestion(
                    "routine_sun:$entityId:$state", "routine_sun", entityId,
                    "${onWord.first.replaceFirstChar { it.uppercase() }} $name at $event", "${onWord.second} $name عند ${if (event == "sunset") "الغروب" else "الشروق"}",
                    "You ${onWord.first} $name around $event on ${near.size} of the last $days days.",
                    "قمت بـ${onWord.second} $name قرب ${if (event == "sunset") "الغروب" else "الشروق"} في ${near.size} من آخر $days أيام.",
                    (confidence + 0.05).coerceAtMost(1.0),
                    automation("${onWord.first.replaceFirstChar { it.uppercase() }} $name at $event", buildJsonObject {
                        put("trigger", "sun"); put("event", event); if (offText.isNotEmpty()) put("offset", offText)
                    }, null, action),
                )
            } else {
                val mean = center + near.map { r -> val d = minuteOfDay(r.time) - center; if (d > 720) d - 1440 else if (d < -720) d + 1440 else d }.average()
                val at = ((((mean / 5.0).roundToInt() * 5) % 1440) + 1440) % 1440
                val hhmm = "${(at / 60).toString().padStart(2, '0')}:${(at % 60).toString().padStart(2, '0')}"
                out += Suggestion(
                    "routine_time:$entityId:$state", "routine_time", entityId,
                    "${onWord.first.replaceFirstChar { it.uppercase() }} $name at $hhmm", "${onWord.second} $name الساعة $hhmm",
                    "You ${onWord.first} $name around $hhmm on ${near.size} of the last $days days.",
                    "قمت بـ${onWord.second} $name قرابة الساعة $hhmm في ${near.size} من آخر $days أيام.",
                    confidence,
                    automation("${onWord.first.replaceFirstChar { it.uppercase() }} $name at $hhmm", buildJsonObject { put("trigger", "time"); put("at", "$hhmm:00") }, null, action),
                )
            }
        }
        return out
    }

    // ------------------------------------------------------------------------------------------------ presence

    private fun presence(history: List<StateRecord>): List<Suggestion> {
        val persons = history.filter { it.entityId.startsWith("person.") }.map { it.entityId }.toSet()
        if (persons.isEmpty()) return emptyList()
        // Replay the person states to find the moments everybody left / somebody arrived.
        val where = HashMap<String, String>()
        val leaves = ArrayList<Instant>()
        val arrivals = ArrayList<Instant>()
        for (r in history) {
            if (r.entityId !in persons) continue
            val before = persons.any { where[it] == "home" }
            where[r.entityId] = r.state
            val after = persons.any { where[it] == "home" }
            if (before && !after && persons.all { it in where }) leaves += r.time
            if (!before && after) arrivals += r.time
        }
        val changes = transitions(history).filter { it.entityId.substringBefore('.') in routineDomains }
        val out = ArrayList<Suggestion>()
        fun follow(moments: List<Instant>, wantOn: Boolean, kind: String) {
            if (moments.size < 3) return
            val hits = HashMap<String, Int>()
            for (m in moments) {
                changes.filter { it.time > m && it.time - m <= kotlin.time.Duration.parse("15m") && (if (wantOn) it.state in ON_STATES else it.state in OFF_STATES) }
                    .map { it.entityId }.distinct().forEach { hits[it] = (hits[it] ?: 0) + 1 }
            }
            val picked = hits.filter { it.value >= 3 && it.value * 2 >= moments.size }.keys.sorted()
            if (picked.isEmpty()) return
            val sceneNames = picked.joinToString(", ") { names(it) }
            val actions = picked.mapNotNull { id ->
                val d = id.substringBefore('.')
                DomainActions.service(d, if (wantOn) DomainActions.Verb.ON else DomainActions.Verb.OFF)?.let { actionJson(d, it, id) }
            }
            val trigger = buildJsonObject {
                put("trigger", "state"); putJsonArray("entity_id") { persons.sorted().forEach { add(JsonPrimitive(it)) } }
                put("to", if (wantOn) "home" else "not_home")
            }
            val condition = if (wantOn) buildJsonObject { put("condition", "state"); put("entity_id", "sun.sun"); put("state", "below_horizon") }
                else buildJsonObject { put("condition", "template"); put("value_template", "{{ states.person | selectattr('state','eq','home') | list | count == 0 }}") }
            out += Suggestion(
                "$kind:${picked.joinToString(",")}", kind, picked.first(),
                if (wantOn) "Welcome-home scene: $sceneNames" else "Away scene: turn off $sceneNames",
                if (wantOn) "مشهد العودة للمنزل: $sceneNames" else "مشهد المغادرة: إطفاء $sceneNames",
                if (wantOn) "Within 15 minutes of someone arriving after dark you turned on $sceneNames (${hits[picked.first()]} times)."
                else "Within 15 minutes of everyone leaving you turned off $sceneNames (${hits[picked.first()]} of ${moments.size} times).",
                if (wantOn) "خلال 15 دقيقة من عودة أحد بعد الغروب قمت بتشغيل $sceneNames." else "خلال 15 دقيقة من مغادرة الجميع قمت بإطفاء $sceneNames.",
                (hits[picked.first()]!!.toDouble() / moments.size).coerceAtMost(1.0),
                automation(if (wantOn) "Welcome home" else "Everyone left", trigger, condition, *actions.toTypedArray()),
            )
        }
        follow(leaves, wantOn = false, kind = "presence_leave")
        follow(arrivals.filter { t -> sunTimes(t.toLocalDateTime(timeZone).date).first?.let { t > it } ?: true }, wantOn = true, kind = "presence_arrive")
        return out
    }

    // ------------------------------------------------------------------------------------------------ energy

    private fun energy(history: List<StateRecord>, now: Instant): List<Suggestion> {
        val out = ArrayList<Suggestion>()
        val persons = history.filter { it.entityId.startsWith("person.") }
        for ((entityId, recs) in history.filter { it.entityId.substringBefore('.') in energyDomains }.groupBy { it.entityId }) {
            // On intervals.
            val intervals = ArrayList<Pair<Instant, Instant>>()
            var onSince: Instant? = null
            for (r in recs) {
                val on = r.state in ON_STATES || r.state in setOf("heat", "cool", "auto", "dry", "fan_only", "heat_cool", "playing")
                if (on && onSince == null) onSince = r.time
                if (!on && onSince != null) { intervals += onSince to r.time; onSince = null }
            }
            onSince?.let { intervals += it to now }
            val name = names(entityId)
            val domain = entityId.substringBefore('.')
            // Left on overnight: on at 03:00 local time on several nights.
            val nights = intervals.flatMap { (a, b) -> threeAms(a, b) }.distinct()
            if (nights.size >= 3) {
                val off = DomainActions.service(domain, DomainActions.Verb.OFF) ?: continue
                out += Suggestion(
                    "energy_left_on:$entityId", "energy_left_on", entityId,
                    "$name is often left on overnight", "$name يبقى مشغلاً طوال الليل غالباً",
                    "$name was still on at 3 am on ${nights.size} nights. Turn it off automatically at 1 am?",
                    "كان $name مشغلاً الساعة 3 فجراً في ${nights.size} ليالٍ. هل تريد إطفاءه تلقائياً الساعة 1 بعد منتصف الليل؟",
                    (nights.size / 7.0).coerceIn(0.4, 1.0),
                    automation("Turn off $name at night", buildJsonObject { put("trigger", "time"); put("at", "01:00:00") },
                        buildJsonObject { put("condition", "state"); put("entity_id", entityId); put("state", "on") }, actionJson(domain, off, entityId)),
                )
            }
            // On while nobody was home.
            if (persons.isNotEmpty()) {
                val awayHours = intervals.sumOf { (a, b) -> awayOverlapMinutes(a, b, persons) } / 60.0
                if (awayHours >= 4) {
                    val off = DomainActions.service(domain, DomainActions.Verb.OFF) ?: continue
                    out += Suggestion(
                        "energy_away:$entityId", "energy_away", entityId,
                        "$name runs while nobody is home", "$name يعمل والمنزل فارغ",
                        "$name was on for ${awayHours.roundToInt()} hours while everyone was away. Turn it off when the last person leaves?",
                        "كان $name مشغلاً ${awayHours.roundToInt()} ساعات والجميع خارج المنزل. هل تريد إطفاءه عند مغادرة آخر شخص؟",
                        (awayHours / 24.0).coerceIn(0.4, 1.0),
                        automation("Turn off $name when everyone leaves", buildJsonObject {
                            put("trigger", "state"); putJsonArray("entity_id") { persons.map { it.entityId }.distinct().sorted().forEach { add(JsonPrimitive(it)) } }; put("to", "not_home")
                        }, buildJsonObject { put("condition", "template"); put("value_template", "{{ states.person | selectattr('state','eq','home') | list | count == 0 }}") }, actionJson(domain, off, entityId)),
                    )
                }
            }
        }
        return out
    }

    private fun threeAms(a: Instant, b: Instant): List<LocalDate> {
        val out = ArrayList<LocalDate>()
        var d = a.toLocalDateTime(timeZone).date
        val end = b.toLocalDateTime(timeZone).date
        var guard = 0
        while (d <= end && guard++ < 400) {
            val t = kotlinx.datetime.LocalDateTime(d.year, d.month, d.dayOfMonth, 3, 0)
            val inst = t.toInstant(timeZone)
            if (inst in a..b) out += d
            d = kotlinx.datetime.LocalDate.fromEpochDays(d.toEpochDays() + 1)
        }
        return out
    }

    private fun awayOverlapMinutes(a: Instant, b: Instant, persons: List<StateRecord>): Long {
        // Walk the person changes inside [a, b] keeping "anyone home".
        val ids = persons.map { it.entityId }.toSet()
        val where = HashMap<String, String>()
        persons.filter { it.time <= a }.forEach { where[it.entityId] = it.state }
        var t = a
        var total = 0L
        fun away() = ids.all { it in where } && ids.none { where[it] == "home" }
        for (p in persons.filter { it.time > a && it.time < b }) {
            if (away()) total += (p.time - t).inWholeMinutes
            where[p.entityId] = p.state
            t = p.time
        }
        if (away()) total += (b - t).inWholeMinutes
        return total
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /** Only records whose state differs from the previous one of the same entity. */
    private fun transitions(history: List<StateRecord>): List<StateRecord> {
        val last = HashMap<String, String>()
        return history.filter { r -> (last[r.entityId] != r.state).also { last[r.entityId] = r.state } && r.state != "unavailable" && r.state != "unknown" }
    }

    private fun minuteOfDay(t: Instant): Int = t.toLocalDateTime(timeZone).let { it.hour * 60 + it.minute }

    private fun circularDistance(a: Int, b: Int): Int { val d = abs(a - b) % 1440; return minOf(d, 1440 - d) }

    private fun circularMedian(values: List<Int>): Int = values.minBy { c -> values.sumOf { circularDistance(it, c) } }

    private fun actionJson(domain: String, service: String, entityId: String) = buildJsonObject {
        put("action", "$domain.$service")
        put("target", buildJsonObject { put("entity_id", entityId) })
    }

    private fun automation(alias: String, trigger: JsonObject, condition: JsonObject?, vararg actions: JsonObject) = buildJsonObject {
        put("alias", alias)
        put("description", "Suggested by HomeCore from your history")
        put("mode", "single")
        put("triggers", JsonArray(listOf(trigger)))
        put("conditions", JsonArray(listOfNotNull(condition)))
        put("actions", JsonArray(actions.toList()))
    }

    companion object {
        const val MAX_SUGGESTIONS = 20
        val ON_STATES = setOf("on", "open", "locked", "playing", "heat", "cool")
        val OFF_STATES = setOf("off", "closed", "unlocked", "paused", "idle")
    }
}
