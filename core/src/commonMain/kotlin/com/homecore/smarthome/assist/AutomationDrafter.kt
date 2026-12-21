package com.homecore.smarthome.assist

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A drafted automation: [config] in HA automation syntax, plus what could not be understood. Never saved by the drafter. */
data class AutomationDraft(val config: JsonObject, val problems: List<String>) {
    val complete: Boolean get() = problems.isEmpty()
}

/**
 * Natural-language automation drafting without any external model: "when the front door opens after sunset turn on
 * the porch light" / "عندما يفتح الباب بعد الغروب شغل ضوء المدخل" becomes a state trigger, a sun condition and a
 * service action on the matched entities. The result goes to the automation editor for review; nothing is saved.
 *
 * Understood: triggers (entity + event word, `at sunset|sunrise`, `at 7 am|19:30`), conditions (`after sunset`,
 * `before sunrise`, `at night`, `during the day`, `when nobody is home`), actions (on, off, toggle, open, close, lock,
 * unlock, notify) on one or more entities joined with "and".
 */
class AutomationDrafter(private val matcher: EntityMatcher) {

    private data class EventWord(val words: List<String>, val meaning: String)

    private val triggerStarts = setOf("when", "whenever", "if", "once", "عندما", "لما", "اذا", "عند", "حين", "كلما", "لو", "متى")
    private val actionVerbs: List<Pair<List<String>, DomainActions.Verb?>> = listOf(
        "turn on" to DomainActions.Verb.ON, "switch on" to DomainActions.Verb.ON, "turn off" to DomainActions.Verb.OFF, "switch off" to DomainActions.Verb.OFF,
        "toggle" to DomainActions.Verb.TOGGLE, "open" to DomainActions.Verb.OPEN, "close" to DomainActions.Verb.CLOSE, "lock" to DomainActions.Verb.CLOSE,
        "unlock" to DomainActions.Verb.OPEN, "start" to DomainActions.Verb.ON, "activate" to DomainActions.Verb.ON, "run" to DomainActions.Verb.ON, "stop" to DomainActions.Verb.OFF,
        "notify me" to null, "send me a notification" to null, "send a notification" to null, "send notification" to null, "tell me" to null, "alert me" to null,
        "شغل" to DomainActions.Verb.ON, "ولع" to DomainActions.Verb.ON, "اشعل" to DomainActions.Verb.ON, "نور" to DomainActions.Verb.ON, "فعل" to DomainActions.Verb.ON,
        "اطفي" to DomainActions.Verb.OFF, "طفي" to DomainActions.Verb.OFF, "اطفئ" to DomainActions.Verb.OFF, "وقف" to DomainActions.Verb.OFF,
        "افتح" to DomainActions.Verb.OPEN, "اغلق" to DomainActions.Verb.CLOSE, "سكر" to DomainActions.Verb.CLOSE, "اقفل" to DomainActions.Verb.CLOSE, "نزل" to DomainActions.Verb.CLOSE,
        "نبهني" to null, "ارسل اشعار" to null, "ابعتلي اشعار" to null, "ابلغني" to null, "ارسل تنبيه" to null,
    ).map { (w, v) -> TextNormalizer.tokens(w) to v }.sortedByDescending { it.first.size }

    private val events: List<EventWord> = listOf(
        EventWord(listOf("opens", "opened", "is opened", "gets opened", "open", "is open", "يفتح", "انفتح", "اتفتح", "فتح", "تفتح", "ينفتح"), "open"),
        EventWord(listOf("closes", "closed", "is closed", "gets closed", "close", "shuts", "يغلق", "انغلق", "اتقفل", "تسكر", "يتسكر", "يتقفل", "اتسكر", "يسكر"), "close"),
        EventWord(listOf("turns on", "is turned on", "goes on", "switches on", "يشتغل", "اشتغل", "يولع", "ولع"), "on"),
        EventWord(listOf("turns off", "is turned off", "goes off", "switches off", "ينطفي", "انطفى", "انطفا", "يطفي"), "off"),
        EventWord(listOf("detects motion", "senses motion", "sees motion", "detects someone", "يكتشف حركه", "يحس بحركه", "فيه حركه", "حركه"), "on"),
        EventWord(listOf("is locked", "locks", "gets locked", "يتقفل بالقفل", "ينقفل"), "locked"),
        EventWord(listOf("is unlocked", "unlocks", "gets unlocked", "ينفك"), "unlocked"),
        EventWord(listOf("leaves", "leaves home", "goes out", "is away", "يطلع", "يغادر", "خرج", "يخرج", "طلع"), "not_home"),
        EventWord(listOf("arrives", "arrives home", "comes home", "gets home", "is home", "يوصل", "يرجع", "وصل", "رجع", "يجي"), "home"),
        EventWord(listOf("rings", "is pressed", "changes", "يرن", "ينضغط", "يتغير"), "*"),
    ).map { e -> e.copy(words = e.words.map(TextNormalizer::normalize)) }

    fun draft(text: String): AutomationDraft {
        val problems = ArrayList<String>()
        var tokens = TextNormalizer.tokens(text).filter { it !in FILLERS }
        if (tokens.isEmpty()) return AutomationDraft(JsonObject(emptyMap()), listOf("empty"))
        if (tokens.first() in triggerStarts) tokens = tokens.drop(1)

        // Split "<trigger and conditions> [then|,] <action>" at the first action verb that follows a trigger part.
        val split = findAction(tokens, from = 1) ?: findAction(tokens, from = 0)
        if (split == null) return AutomationDraft(JsonObject(emptyMap()), listOf("no_action"))
        val (actionAt, verbLen, verb) = split
        var head = tokens.subList(0, actionAt).toMutableList()
        val tail = tokens.subList(actionAt + verbLen, tokens.size)

        // Conditions in the head (and a trailing "after sunset" in the tail).
        val conditions = ArrayList<JsonObject>()
        fun takeCondition(list: MutableList<String>): Boolean {
            for ((phrase, cond) in CONDITION_PHRASES) {
                val at = indexOf(list, phrase)
                if (at >= 0) { conditions += cond; repeat(phrase.size) { list.removeAt(at) }; return true }
            }
            return false
        }
        while (takeCondition(head)) { /* all of them */ }
        val tailList = tail.toMutableList()
        while (takeCondition(tailList)) { }

        val triggers = ArrayList<JsonObject>()
        head = head.filter { it !in setOf("then", "ثم", "فـ", "ف") }.toMutableList()
        parseTimeTrigger(head)?.let { triggers += it } ?: run {
            val t = parseStateTrigger(head)
            if (t == null) problems += "trigger_not_understood" else triggers += t
        }

        val actions = ArrayList<JsonObject>()
        if (verb == null) {
            actions += buildJsonObject {
                put("action", "notify.notify")
                putJsonObject("data") { put("message", tailList.joinToString(" ").ifBlank { text.take(120) }) }
            }
        } else {
            val targets = splitTargets(tailList).mapNotNull { span -> findEntity(span, 0.82)?.also { } ?: run { problems += "unknown_target:${span.joinToString(" ")}"; null } }
            if (targets.isEmpty() && problems.none { it.startsWith("unknown_target") }) problems += "no_target"
            for ((domain, ids) in targets.groupBy { it.domain }) {
                val svc = DomainActions.service(domain, verb)
                if (svc == null) { problems += "unsupported:$domain"; continue }
                actions += buildJsonObject {
                    put("action", "$domain.$svc")
                    putJsonObject("target") { putJsonArray("entity_id") { ids.forEach { add(JsonPrimitive(it.entityId)) } } }
                }
            }
        }
        val config = buildJsonObject {
            put("alias", text.trim().take(80).replaceFirstChar { it.uppercase() })
            put("description", "Drafted by Assist from: ${text.trim().take(200)}")
            put("mode", "single")
            put("triggers", JsonArray(triggers))
            put("conditions", JsonArray(conditions))
            put("actions", JsonArray(actions))
        }
        return AutomationDraft(config, problems)
    }

    private data class ActionSplit(val index: Int, val length: Int, val verb: DomainActions.Verb?)

    private fun findAction(tokens: List<String>, from: Int): ActionSplit? {
        // Prefer an explicit "then" / "," boundary: the first verb after it.
        val thenAt = tokens.indexOfFirst { it == "then" || it == "ثم" }
        val start = if (thenAt >= 0) thenAt + 1 else from
        for (i in start until tokens.size) {
            for ((words, verb) in actionVerbs) {
                if (i + words.size <= tokens.size && words.indices.all { SentenceTemplate.wordMatches(words[it], tokens[i + it]) || tokens[i + it] == words[it] }) {
                    // An event word ("opens") is not an action when nothing that names an entity comes before it.
                    if (i == 0 && from > 0) continue
                    val restHasTarget = i + words.size < tokens.size
                    if (restHasTarget || verb == null) return ActionSplit(i, words.size, verb)
                }
            }
        }
        return null
    }

    private fun parseTimeTrigger(head: List<String>): JsonObject? {
        val text = head.joinToString(" ")
        for ((phrase, event) in listOf("at sunset" to "sunset", "sunset" to "sunset", "عند الغروب" to "sunset", "الغروب" to "sunset", "المغرب" to "sunset",
            "at sunrise" to "sunrise", "sunrise" to "sunrise", "عند الشروق" to "sunrise", "الشروق" to "sunrise", "الفجر" to "sunrise")) {
            if (text == TextNormalizer.normalize(phrase)) return buildJsonObject { put("trigger", "sun"); put("event", event) }
        }
        // "at 7 am", "at 19:30", "الساعه 7", "every day at 6 pm"
        val m = TIME.find(text) ?: return null
        val rest = text.replace(m.value, " ").split(' ').filter { it.isNotBlank() && it !in TIME_FILLERS }
        if (rest.isNotEmpty()) return null
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2].ifEmpty { "0" }.toInt()
        val ampm = m.groupValues[3]
        if ((ampm == "pm" || ampm == "مساء" || ampm == "م") && h < 12) h += 12
        if ((ampm == "am" || ampm == "صباحا" || ampm == "ص") && h == 12) h = 0
        if (h !in 0..23 || min !in 0..59) return null
        return buildJsonObject { put("trigger", "time"); put("at", "${h.toString().padStart(2, '0')}:${min.toString().padStart(2, '0')}:00") }
    }

    private fun parseStateTrigger(head: List<String>): JsonObject? {
        // Find the event phrase (longest), the entity is what remains.
        var best: Pair<IntRange, String>? = null
        for (ev in events) for (w in ev.words) {
            val words = w.split(' ')
            val at = indexOf(head, words)
            if (at >= 0 && (best == null || words.size > best.first.count())) best = (at until at + words.size) to ev.meaning
        }
        val (range, meaning) = best ?: return null
        val subject = head.filterIndexed { i, _ -> i !in range }.filter { it !in setOf("is", "are", "gets", "يتم", "تم") }
        if (meaning == "on" && subject.isEmpty()) return null
        val entity = findEntity(subject, 0.7) ?: return null
        val to = when (meaning) {
            "*" -> null
            "open" -> when (entity.domain) { "cover" -> "open"; "lock" -> "unlocked"; "valve" -> "open"; else -> "on" }
            "close" -> when (entity.domain) { "cover" -> "closed"; "lock" -> "locked"; "valve" -> "closed"; else -> "off" }
            "home", "not_home" -> meaning
            else -> meaning
        }
        return buildJsonObject {
            put("trigger", "state")
            put("entity_id", entity.entityId)
            if (to != null) put("to", to)
        }
    }

    /** The entity named by the longest sub-span of [words] that matches well enough. */
    private fun findEntity(words: List<String>, threshold: Double): AssistEntity? {
        val cleaned = words.filter { it !in FILLERS }
        if (cleaned.isEmpty()) return null
        for (len in cleaned.size downTo 1) for (start in 0..cleaned.size - len) {
            val hits = matcher.matchName(cleaned.subList(start, start + len))
            if (hits.isNotEmpty() && hits[0].score >= threshold) return hits[0].entity
        }
        return null
    }

    private fun splitTargets(words: List<String>): List<List<String>> {
        val out = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        for (w in words) {
            if (w == "and" || w == "و" || w == ",") { if (cur.isNotEmpty()) out += cur; cur = ArrayList(); continue }
            // Arabic "و" glued to the next word: "وضوء" → split before it when the rest is a name start.
            if (TextNormalizer.isArabic(w) && w.startsWith("و") && w.length > 3 && cur.isNotEmpty() && matcher.matchName(listOf(w.drop(1))).isEmpty().not()) {
                out += cur; cur = arrayListOf(w.drop(1)); continue
            }
            cur += w
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    private fun indexOf(list: List<String>, phrase: List<String>): Int {
        if (phrase.isEmpty() || phrase.size > list.size) return -1
        for (i in 0..list.size - phrase.size) if (phrase.indices.all { list[i + it] == phrase[it] || SentenceTemplate.wordMatches(phrase[it], list[i + it]) }) return i
        return -1
    }

    companion object {
        private val FILLERS = setOf("the", "a", "an", "my", "our", "please", "من فضلك", "لو سمحت", "it")
        private val TIME_FILLERS = setOf("at", "every", "day", "daily", "each", "الساعه", "كل", "يوم", "يوميا", "في")
        private val TIME = Regex("""(\d{1,2})(?:[:. ](\d{2}))?\s*(am|pm|صباحا|مساء|ص|م)?""")

        private val SUN_AFTER_SUNSET = buildJsonObject { put("condition", "sun"); put("after", "sunset") }
        private val SUN_BEFORE_SUNRISE = buildJsonObject { put("condition", "sun"); put("before", "sunrise") }
        private val NIGHT = buildJsonObject { put("condition", "state"); put("entity_id", "sun.sun"); put("state", "below_horizon") }
        private val DAY = buildJsonObject { put("condition", "state"); put("entity_id", "sun.sun"); put("state", "above_horizon") }
        private val NOBODY_HOME = buildJsonObject { put("condition", "template"); put("value_template", "{{ states.person | selectattr('state','eq','home') | list | count == 0 }}") }
        private val SOMEONE_HOME = buildJsonObject { put("condition", "template"); put("value_template", "{{ states.person | selectattr('state','eq','home') | list | count > 0 }}") }

        private val CONDITION_PHRASES: List<Pair<List<String>, JsonObject>> = listOf(
            "after sunset" to SUN_AFTER_SUNSET, "after dark" to NIGHT, "at night" to NIGHT, "during the night" to NIGHT, "before sunrise" to SUN_BEFORE_SUNRISE,
            "during the day" to DAY, "in the daytime" to DAY, "nobody is home" to NOBODY_HOME, "no one is home" to NOBODY_HOME, "everyone is away" to NOBODY_HOME,
            "someone is home" to SOMEONE_HOME, "anyone is home" to SOMEONE_HOME,
            "بعد الغروب" to SUN_AFTER_SUNSET, "بعد المغرب" to SUN_AFTER_SUNSET, "في الليل" to NIGHT, "بالليل" to NIGHT, "ليلا" to NIGHT, "قبل الشروق" to SUN_BEFORE_SUNRISE,
            "في النهار" to DAY, "بالنهار" to DAY, "نهارا" to DAY, "ما في احد بالبيت" to NOBODY_HOME, "لا يوجد احد في البيت" to NOBODY_HOME, "البيت فاضي" to NOBODY_HOME,
        ).map { (p, c) -> TextNormalizer.tokens(p) to c }.sortedByDescending { it.first.size }
    }
}

@Suppress("unused")
private fun jsonArrayOf(vararg s: String) = buildJsonArray { s.forEach { add(JsonPrimitive(it)) } }
