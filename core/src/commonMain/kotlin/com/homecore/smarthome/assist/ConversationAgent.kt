package com.homecore.smarthome.assist

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.entity.newContextId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Who is talking to Assist: service restrictions of the API apply to Assist too. */
data class AssistCaller(
    val userId: String? = null,
    /** Admins may run every intent script and act without a confirmation (see [Exposure]). Anyone else is restricted. */
    val isAdmin: Boolean = false,
    val mayCall: (domain: String, service: String) -> Boolean = { _, _ -> true },
)

/** A recognised sentence: [slots] are the captured words, [fixed] the template's fixed slot values. */
data class Recognition(
    val intent: String,
    val language: String,
    val slots: Map<String, List<String>>,
    val fixed: Map<String, String>,
    val custom: Boolean,
    val score: Double,
) {
    fun text(slot: String): String? = slots[slot]?.joinToString(" ") ?: fixed[slot]
}

/** HA's conversation response (`conversation/process`). */
data class ConversationResult(
    val speech: String,
    /** `action_done`, `query_answer` or `error`. */
    val responseType: String,
    val language: String,
    val conversationId: String,
    val intent: String? = null,
    val success: List<Pair<String, String>> = emptyList(),
    val failed: List<Pair<String, String>> = emptyList(),
    val errorCode: String? = null,
    /** HomeCore extras: `automation_draft`, `requires_confirmation`. */
    val extra: JsonObject? = null,
    val continueConversation: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        putJsonObject("response") {
            putJsonObject("speech") { putJsonObject("plain") { put("speech", speech); put("extra_data", kotlinx.serialization.json.JsonNull) } }
            putJsonObject("card") {}
            put("language", language)
            put("response_type", responseType)
            putJsonObject("data") {
                if (errorCode != null) put("code", errorCode)
                putJsonArray("targets") {}
                putJsonArray("success") { success.forEach { (id, name) -> add(buildJsonObject { put("name", name); put("type", "entity"); put("id", id) }) } }
                putJsonArray("failed") { failed.forEach { (id, name) -> add(buildJsonObject { put("name", name); put("type", "entity"); put("id", id) }) } }
            }
            intent?.let { put("intent", it) }
            extra?.let { put("homecore", it) }
        }
        put("conversation_id", conversationId)
        put("continue_conversation", continueConversation)
    }
}

/**
 * HomeCore's built-in conversation agent: matches the sentence against custom then built-in templates (EN and AR),
 * resolves names, areas and domains against what is exposed to Assist, and acts through the service registry.
 * Sensitive targets (locks, garage doors, sirens; anything listed in `confirm`) are only acted on after a "yes" in the
 * same conversation within [CONFIRM_TTL]. Alarm panels are never disarmed by voice.
 */
class ConversationAgent(
    private val runtime: EntityRuntime,
    private val settings: () -> AssistSettings,
    private val todo: TodoManager?,
    private val timers: AssistTimers?,
    /** Runs `intent_script` actions with the slots as variables. */
    private val runActions: (suspend (JsonArray, Map<String, Any?>, Context) -> Unit)? = null,
    /** Renders an `intent_script` speech template. */
    private val renderSpeech: (String, Map<String, Any?>) -> String = { t, _ -> t },
    /** Receives the detail of a failure that is only described generically to the user (the server logs it). */
    private val onDetail: (String) -> Unit = {},
) {
    private data class PendingCall(val domain: String, val service: String, val entityId: String, val name: String, val data: JsonObject)
    private data class Pending(val calls: List<PendingCall>, val expires: kotlinx.datetime.Instant, val intent: String, val language: String)

    /** Confirmations waiting for a yes, keyed by (user, conversation): bounded, and each expires after [CONFIRM_TTL]. */
    private val pending = LinkedHashMap<String, Pending>()
    private val lock = com.homecore.smarthome.platform.PlatformLock()

    private var compiledFor: List<CustomSentences>? = null
    private var compiled: List<Triple<IntentSentences, SentenceTemplate, Boolean>> = emptyList()

    /** The current lexicon (exposed entities and areas). */
    fun matcher(language: String = "en"): EntityMatcher = EntityMatcher.build(runtime.states.states.value.values, runtime.registries, settings(), language = language)

    private fun templates(): List<Triple<IntentSentences, SentenceTemplate, Boolean>> {
        val custom = settings().customSentences
        if (compiledFor === custom && compiled.isNotEmpty()) return compiled
        val out = ArrayList<Triple<IntentSentences, SentenceTemplate, Boolean>>()
        for (c in custom) for (s in c.sentences) {
            // A plugin's sentences live in its own namespace and may not take over a built-in intent.
            if (c.intent.startsWith(PLUGIN_INTENT_PREFIX) && c.intent.substringAfterLast(':') in BUILT_IN_INTENTS) continue
            val group = IntentSentences(c.intent, c.language, c.sentences, c.slots)
            runCatching { SentenceTemplate.parse(s, BuiltInSentences.rules(c.language)) }.onSuccess { out += Triple(group, it, true) }
        }
        for (g in BuiltInSentences.SENTENCES) for (s in g.sentences) out += Triple(g, SentenceTemplate.parse(s, BuiltInSentences.rules(g.language)), false)
        compiledFor = custom
        compiled = out
        return out
    }

    /** Best recognition of [text], or null. [language] narrows the templates tried first (both are tried). */
    fun recognize(text: String, language: String? = null, matcher: EntityMatcher = matcher()): Recognition? {
        val tokens = TextNormalizer.tokens(text)
        if (tokens.isEmpty() || tokens.size > 40) return null
        val lang = language ?: if (TextNormalizer.isArabic(text)) "ar" else "en"
        var best: Recognition? = null
        val todoLists = runtime.states.states.value.values.filter { it.domain == "todo" }
        // Step budget: every slot check counts, so a crafted sentence cannot make matching take unbounded time.
        var budget = MATCH_BUDGET
        for ((group, template, custom) in templates()) {
            if (budget <= 0) break
            val domains = INTENT_DOMAINS[group.intent]
            val nameScores = HashMap<List<String>, Double>()
            val ok: (String, List<String>) -> Boolean = { slot, words ->
                budget--
                budget > 0 && slotOk(slot, words, matcher, domains, todoLists, custom, nameScores)
            }
            for (m in template.match(tokens, slotOk = ok)) {
                // Plugin sentences get no boost: a built-in or custom sentence wins a tie.
                val boost = if (custom && !group.intent.startsWith(PLUGIN_INTENT_PREFIX)) 100.0 else 0.0
                var score = template.literalWords * 1.0 + boost + (if (group.language == lang) 0.5 else 0.0)
                m["name"]?.let { score += 2 * (nameScores[it] ?: 0.0) }
                if ("area" in m) score += 1.5
                if ("domain" in m) score += 0.6
                // Generic wildcard captures are the least specific.
                listOf("item", "text", "list").forEach { k -> m[k]?.let { score -= 0.05 * it.size } }
                if (best == null || score > best.score) best = Recognition(group.intent, group.language, m, group.slots, custom, score)
            }
        }
        return best
    }

    private fun slotOk(
        slot: String, words: List<String>, matcher: EntityMatcher, domains: Set<String>?, todoLists: List<EntityState>, custom: Boolean,
        nameScores: MutableMap<List<String>, Double>,
    ): Boolean {
        val joined = words.joinToString(" ")
        return when (slot) {
            "name" -> {
                val hits = matcher.matchName(words, domains)
                if (hits.isNotEmpty()) nameScores[words] = hits[0].score
                hits.isNotEmpty()
            }
            "area" -> matcher.matchArea(words) != null
            "domain" -> BuiltInSentences.DOMAIN_WORDS[joined] != null || words.size == 1 && TextNormalizer.variants(words[0]).any { BuiltInSentences.DOMAIN_WORDS[it] != null }
            "brightness", "volume" -> NumberWords.parse(words)?.let { it in 0.0..100.0 } == true
            "temperature" -> NumberWords.parse(words)?.let { it in 0.0..100.0 } == true
            "minutes", "seconds", "hours" -> NumberWords.parse(words)?.let { it > 0 && it <= 1440 } == true
            "color" -> BuiltInSentences.COLORS[joined] != null || words.size == 1 && TextNormalizer.variants(words[0]).any { BuiltInSentences.COLORS[it] != null }
            "state" -> BuiltInSentences.STATE_WORDS[joined] != null
            "list" -> todoLists.any { listMatches(it, words) }
            "item", "text" -> true
            else -> custom
        }
    }

    private fun listMatches(st: EntityState, words: List<String>): Boolean {
        val spoken = TextNormalizer.key(words.joinToString(" "))
        val names = listOfNotNull(st.attributes["friendly_name"].str(), st.attributes["friendly_name_ar"].str(), st.objectId.replace('_', ' ')).map(TextNormalizer::key)
        return names.any { it == spoken || similarity(it, spoken) >= EntityMatcher.FUZZY }
    }

    /** Handles one utterance. */
    suspend fun process(text: String, language: String? = null, conversationId: String? = null, caller: AssistCaller = AssistCaller()): ConversationResult {
        val convId = conversationId?.takeIf { it.isNotBlank() && it.length <= 64 } ?: newContextId()
        val lang = language?.take(2)?.lowercase()?.takeIf { it == "ar" || it == "en" } ?: if (TextNormalizer.isArabic(text)) "ar" else settings().defaultLanguage
        val norm = TextNormalizer.normalize(text)
        if (norm.isEmpty()) return error(lang, convId, "no_intent_match", "Say something to me.", "قل لي شيئاً.")

        // A pending confirmation of this user in this conversation.
        val p = lock.locked { pending.remove(pendingKey(caller, convId)) }
        if (p != null && runtime.time.now() < p.expires) {
            if (norm in BuiltInSentences.YES) return execute(p.calls, p.intent, lang, convId, caller)
            if (norm in BuiltInSentences.NO) return ConversationResult(say(lang, "Okay, I won't.", "حسناً، لن أفعل."), "action_done", lang, convId, Intents.NEVERMIND)
        }

        val matcher = matcher(lang)
        val rec = recognize(text, lang, matcher)
            ?: return error(lang, convId, "no_intent_match", "Sorry, I didn't understand that.", "عذراً، لم أفهم ذلك.")
        settings().intentScripts[rec.intent]?.let { return runIntentScript(rec, it, lang, convId, caller) }
        return try {
            handle(rec, matcher, lang, convId, caller)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onDetail("assist ${rec.intent} failed: ${e::class.simpleName}: ${e.message}")
            error(lang, convId, "failed_to_handle", "Sorry, that failed.", "عذراً، فشل ذلك.")
        }
    }

    /**
     * Runs an intent script. Only admins may run one unless the script says `allow_users`. Its actions run as the
     * caller (user, admin flag and transport), so the same checks apply to the services they call. Wildcard slots
     * stay text: [AssistSystem] rejects scripts that put them into an entity or target field.
     */
    private suspend fun runIntentScript(rec: Recognition, script: IntentScript, lang: String, convId: String, caller: AssistCaller): ConversationResult {
        if (!caller.isAdmin && !script.allowUsers && script.action.isNotEmpty()) {
            return error(lang, convId, "not_allowed", "You may not run that.", "غير مسموح لك بتنفيذ ذلك.")
        }
        if (!caller.isAdmin && script.action.isNotEmpty() && !caller.mayCall("intent_script", rec.intent)) {
            return error(lang, convId, "not_allowed", "You may not run that.", "غير مسموح لك بتنفيذ ذلك.")
        }
        val slots = rec.slots.mapValues { it.value.joinToString(" ") }
        val vars: Map<String, Any?> = mapOf("slots" to (slots + rec.fixed)) + slots + rec.fixed
        if (script.action.isNotEmpty()) runActions?.invoke(script.action, vars, Context(userId = caller.userId, isAdmin = caller.isAdmin, source = "assist"))
        val speech = script.speech?.let { runCatching { renderSpeech(it, vars) }.getOrDefault(it) } ?: say(lang, "Done", "تم")
        return ConversationResult(speech, "action_done", lang, convId, rec.intent)
    }

    private suspend fun handle(rec: Recognition, m: EntityMatcher, lang: String, convId: String, caller: AssistCaller): ConversationResult {
        val number = { slot: String -> rec.slots[slot]?.let(NumberWords::parse) }
        return when (rec.intent) {
            Intents.NEVERMIND -> ConversationResult(say(lang, "Okay.", "حسناً."), "action_done", lang, convId, rec.intent)
            Intents.TURN_ON -> act(rec, m, lang, convId, caller, DomainActions.Verb.ON)
            Intents.TURN_OFF -> act(rec, m, lang, convId, caller, DomainActions.Verb.OFF)
            Intents.TOGGLE -> act(rec, m, lang, convId, caller, DomainActions.Verb.TOGGLE)
            Intents.COVER_OPEN -> act(rec, m, lang, convId, caller, DomainActions.Verb.OPEN)
            Intents.COVER_CLOSE -> act(rec, m, lang, convId, caller, DomainActions.Verb.CLOSE)
            Intents.LIGHT_SET -> {
                val targets = targets(rec, m, setOf("light")).ifEmpty { return noTargets(lang, convId, rec) }
                val data = buildJsonObject {
                    number("brightness")?.let { put("brightness_pct", it.toInt()) }
                    rec.text("color")?.let { c -> colorOf(c)?.let { rgb -> putJsonArray("rgb_color") { rgb.forEach { add(JsonPrimitive(it)) } } } }
                }
                val done = say(lang, "Set ${names(targets)}", "تم ضبط ${names(targets)}")
                call(targets.map { PendingCall("light", "turn_on", it.entityId, it.displayName, data) }, rec.intent, lang, convId, caller, done)
            }
            Intents.CLIMATE_SET_TEMPERATURE -> {
                val t = number("temperature") ?: return error(lang, convId, "no_valid_targets", "Which temperature?", "أي درجة حرارة؟")
                var targets = targets(rec, m, setOf("climate", "water_heater"))
                if (targets.isEmpty() && rec.slots["name"] == null && rec.slots["area"] == null) targets = m.ofDomain(setOf("climate"))
                if (targets.isEmpty()) return noTargets(lang, convId, rec)
                val spoken = if (t == kotlin.math.floor(t)) t.toInt().toString() else t.toString()
                call(targets.map { PendingCall(it.domain, "set_temperature", it.entityId, it.displayName, buildJsonObject { put("temperature", t) }) }, rec.intent, lang, convId, caller,
                    say(lang, "Set ${names(targets)} to $spoken degrees", "تم ضبط ${names(targets)} على $spoken درجة"))
            }
            Intents.MEDIA_PAUSE, Intents.MEDIA_UNPAUSE, Intents.MEDIA_NEXT -> {
                val (service, wantState) = when (rec.intent) {
                    Intents.MEDIA_PAUSE -> "media_pause" to "playing"
                    Intents.MEDIA_UNPAUSE -> "media_play" to "paused"
                    else -> "media_next_track" to "playing"
                }
                var targets = targets(rec, m, setOf("media_player"))
                if (rec.slots["name"] == null && rec.slots["area"] == null) targets = m.ofDomain(setOf("media_player")).filter { it.state.state == wantState }
                if (targets.isEmpty()) return noTargets(lang, convId, rec)
                val done = when (rec.intent) {
                    Intents.MEDIA_PAUSE -> say(lang, "Paused", "تم الإيقاف المؤقت")
                    Intents.MEDIA_UNPAUSE -> say(lang, "Resumed", "تم الاستئناف")
                    else -> say(lang, "Playing the next track", "تشغيل المقطع التالي")
                }
                call(targets.map { PendingCall("media_player", service, it.entityId, it.displayName, JsonObject(emptyMap())) }, rec.intent, lang, convId, caller, done)
            }
            Intents.SET_VOLUME -> {
                val v = number("volume") ?: return noTargets(lang, convId, rec)
                var targets = targets(rec, m, setOf("media_player"))
                if (rec.slots["name"] == null && rec.slots["area"] == null) targets = m.ofDomain(setOf("media_player")).filter { it.state.state == "playing" }.ifEmpty { m.ofDomain(setOf("media_player")).take(1) }
                if (targets.isEmpty()) return noTargets(lang, convId, rec)
                call(targets.map { PendingCall("media_player", "volume_set", it.entityId, it.displayName, buildJsonObject { put("volume_level", (v / 100.0).coerceIn(0.0, 1.0)) }) },
                    rec.intent, lang, convId, caller, say(lang, "Volume set to ${v.toInt()}%", "تم ضبط الصوت على ${v.toInt()}٪"))
            }
            Intents.GET_STATE -> getState(rec, m, lang, convId)
            Intents.START_TIMER -> {
                val tm = timers ?: return error(lang, convId, "failed_to_handle", "Timers are not available.", "المؤقتات غير متاحة.")
                val d: Duration = number("minutes")?.let { it.minutes } ?: number("seconds")?.let { it.seconds } ?: number("hours")?.let { it.hours }
                    ?: return error(lang, convId, "no_valid_targets", "For how long?", "لكم من الوقت؟")
                tm.start(d, null, lang)
                ConversationResult(say(lang, "Timer set for ${spokenDuration(d, "en")}", "تم ضبط مؤقت لمدة ${spokenDuration(d, "ar")}"), "action_done", lang, convId, rec.intent)
            }
            Intents.CANCEL_TIMER -> {
                val n = timers?.cancel() ?: 0
                if (n == 0) error(lang, convId, "no_valid_targets", "There is no timer running.", "لا يوجد مؤقت يعمل.")
                else ConversationResult(say(lang, if (n == 1) "Timer cancelled" else "$n timers cancelled", "تم إلغاء المؤقت"), "action_done", lang, convId, rec.intent)
            }
            Intents.SHOPPING_LIST_ADD, Intents.LIST_ADD -> {
                val td = todo ?: return error(lang, convId, "failed_to_handle", "Lists are not available.", "القوائم غير متاحة.")
                val item = rec.text("item")?.trim().orEmpty()
                if (item.isEmpty()) return error(lang, convId, "no_valid_targets", "What should I add?", "ماذا أضيف؟")
                val listId = if (rec.intent == Intents.LIST_ADD) {
                    val words = rec.slots["list"].orEmpty()
                    runtime.states.states.value.values.firstOrNull { it.domain == "todo" && listMatches(it, words) }?.entityId ?: TodoManager.SHOPPING_ENTITY
                } else TodoManager.SHOPPING_ENTITY
                if (!caller.mayCall("todo", "add_item")) return error(lang, convId, "not_allowed", "You may not change that list.", "غير مسموح لك بتعديل هذه القائمة.")
                // Spoken text keeps the original casing when it can be found in the input.
                td.add(listId, item)
                val listName = runtime.states[listId]?.attributes?.get(if (lang == "ar") "friendly_name_ar" else "friendly_name").str()
                    ?: runtime.states[listId]?.attributes?.get("friendly_name").str() ?: listId
                ConversationResult(say(lang, "Added $item to $listName", "تمت إضافة $item إلى $listName"), "action_done", lang, convId, rec.intent,
                    success = listOf(listId to listName))
            }
            Intents.CREATE_AUTOMATION -> {
                val body = listOfNotNull(rec.fixed["lead"], rec.text("text")).joinToString(" ")
                val draft = AutomationDrafter(m).draft(body)
                if (draft.config.isEmpty() || draft.problems.any { it == "no_action" || it == "trigger_not_understood" }) {
                    ConversationResult(
                        say(lang, "I could not draft that automation. Try: when the front door opens after sunset turn on the porch light.",
                            "لم أستطع صياغة هذه الأتمتة. جرّب: عندما يفتح الباب بعد الغروب شغل ضوء المدخل."),
                        "error", lang, convId, rec.intent, errorCode = "failed_to_handle",
                        extra = buildJsonObject { put("automation_draft", draft.config); putJsonArray("problems") { draft.problems.forEach { add(JsonPrimitive(it)) } } },
                    )
                } else ConversationResult(
                    say(lang, "I drafted the automation. Review it in the editor and save it.", "صغت الأتمتة. راجعها في المحرر ثم احفظها."),
                    "action_done", lang, convId, rec.intent,
                    extra = buildJsonObject { put("automation_draft", draft.config); putJsonArray("problems") { draft.problems.forEach { add(JsonPrimitive(it)) } } },
                )
            }
            else -> error(lang, convId, "no_intent_match", "I can't do that yet.", "لا أستطيع فعل ذلك بعد.")
        }
    }

    private suspend fun act(rec: Recognition, m: EntityMatcher, lang: String, convId: String, caller: AssistCaller, verb: DomainActions.Verb): ConversationResult {
        val targets = targets(rec, m, null).ifEmpty { return noTargets(lang, convId, rec) }
        val calls = targets.mapNotNull { t -> DomainActions.service(t.domain, verb)?.let { PendingCall(t.domain, it, t.entityId, t.displayName, JsonObject(emptyMap())) } }
        if (calls.isEmpty()) return error(lang, convId, "no_valid_targets", "${names(targets)} can't do that.", "${names(targets)} لا يدعم ذلك.")
        val done = when (verb) {
            DomainActions.Verb.ON -> if (calls.all { it.domain == "lock" }) say(lang, "Locked ${names(targets)}", "تم قفل ${names(targets)}")
                else if (calls.all { it.domain == "scene" || it.domain == "script" || it.domain == "automation" }) say(lang, "Running ${names(targets)}", "جارٍ تشغيل ${names(targets)}")
                else say(lang, "Turned on ${names(targets)}", "تم تشغيل ${names(targets)}")
            DomainActions.Verb.OFF -> if (calls.all { it.domain == "lock" }) say(lang, "Unlocked ${names(targets)}", "تم فتح قفل ${names(targets)}") else say(lang, "Turned off ${names(targets)}", "تم إطفاء ${names(targets)}")
            DomainActions.Verb.TOGGLE -> say(lang, "Toggled ${names(targets)}", "تم تبديل ${names(targets)}")
            DomainActions.Verb.OPEN -> if (calls.all { it.domain == "lock" }) say(lang, "Unlocked ${names(targets)}", "تم فتح قفل ${names(targets)}") else say(lang, "Opened ${names(targets)}", "تم فتح ${names(targets)}")
            DomainActions.Verb.CLOSE -> if (calls.all { it.domain == "lock" }) say(lang, "Locked ${names(targets)}", "تم قفل ${names(targets)}") else say(lang, "Closed ${names(targets)}", "تم إغلاق ${names(targets)}")
        }
        return call(calls, rec.intent, lang, convId, caller, done)
    }

    /** Runs [calls] now, or asks first when one of them needs a confirmation. */
    private suspend fun call(calls: List<PendingCall>, intent: String, lang: String, convId: String, caller: AssistCaller, doneSpeech: String): ConversationResult {
        val s = settings()
        if (calls.any { it.domain == "alarm_control_panel" }) {
            return error(lang, convId, "not_allowed", "For safety, use the alarm panel with your code.", "للأمان، استخدم لوحة الإنذار مع الرمز الخاص بك.")
        }
        val sensitive = calls.filter { c -> runtime.states[c.entityId]?.let { Exposure.needsConfirmation(it, s) } == true }
        if (sensitive.isNotEmpty()) {
            lock.locked { putPending(pendingKey(caller, convId), Pending(calls, runtime.time.now() + CONFIRM_TTL, intent, lang)) }
            val n = sensitive.joinToString(", ") { it.name }
            return ConversationResult(
                say(lang, "Are you sure you want me to do that to $n? Say yes to confirm.", "هل أنت متأكد أنك تريد ذلك لـ $n؟ قل نعم للتأكيد."),
                "query_answer", lang, convId, intent, continueConversation = true,
                extra = buildJsonObject { put("requires_confirmation", true); putJsonArray("entities") { sensitive.forEach { add(JsonPrimitive(it.entityId)) } } },
            )
        }
        return execute(calls, intent, lang, convId, caller, doneSpeech)
    }

    private suspend fun execute(calls: List<PendingCall>, intent: String, lang: String, convId: String, caller: AssistCaller, doneSpeech: String? = null): ConversationResult {
        val ok = ArrayList<Pair<String, String>>()
        val bad = ArrayList<Pair<String, String>>()
        for (c in calls) {
            if (!caller.mayCall(c.domain, c.service)) { bad += c.entityId to c.name; continue }
            runtime.services.call(c.domain, c.service, c.data, ServiceTarget.entities(c.entityId),
                Context(userId = caller.userId, isAdmin = caller.isAdmin, source = "assist"))
                .onSuccess { ok += c.entityId to c.name }.onFailure { bad += c.entityId to c.name }
        }
        if (ok.isEmpty()) return ConversationResult(say(lang, "Sorry, that did not work.", "عذراً، لم ينجح ذلك."), "error", lang, convId, intent,
            failed = bad, errorCode = "failed_to_handle")
        val speech = doneSpeech ?: say(lang, "Done", "تم")
        return ConversationResult(speech, "action_done", lang, convId, intent, success = ok, failed = bad)
    }

    private fun getState(rec: Recognition, m: EntityMatcher, lang: String, convId: String): ConversationResult {
        val stateWord = rec.text("state")?.let { BuiltInSentences.STATE_WORDS[it] }
        val asksTemperature = rec.slots["name"] == null && rec.slots["domain"] == null
        if (asksTemperature) {
            val area = rec.slots["area"]?.let { m.matchArea(it)?.first }
            val pool = if (area != null) m.inArea(area.id) else m.entities
            val sensor = pool.firstOrNull { it.domain == "sensor" && it.state.attributes["device_class"].str() == "temperature" }
            val climate = pool.firstOrNull { it.domain == "climate" && it.state.attributes["current_temperature"] != null }
            val value = sensor?.let { it.state.state + (it.state.attributes["unit_of_measurement"].str()?.let { u -> " $u" } ?: "") }
                ?: climate?.let { (it.state.attributes["current_temperature"] as? JsonPrimitive)?.doubleOrNull?.let { v -> "$v °" } }
                ?: return error(lang, convId, "no_valid_targets", "I don't know the temperature there.", "لا أعرف درجة الحرارة هناك.")
            val where = area?.name
            return ConversationResult(
                if (where != null) say(lang, "It is $value in $where", "درجة الحرارة في $where $value") else say(lang, "It is $value", "درجة الحرارة $value"),
                "query_answer", lang, convId, rec.intent, success = listOfNotNull((sensor ?: climate)?.let { it.entityId to it.displayName }),
            )
        }
        val targets = targets(rec, m, null)
        if (targets.isEmpty()) return noTargets(lang, convId, rec)
        if (stateWord == null) {
            val t = targets.first()
            val v = t.state.state + (t.state.attributes["unit_of_measurement"].str()?.let { " $it" } ?: "")
            return ConversationResult(say(lang, "${t.displayName} is ${spokenState(v, "en")}", "${t.displayName} ${spokenState(v, "ar")}"), "query_answer", lang, convId, rec.intent,
                success = listOf(t.entityId to t.displayName))
        }
        val matching = targets.filter { it.state.state == stateWord }
        return if (rec.slots["domain"] != null) {
            if (matching.isEmpty()) ConversationResult(say(lang, "No, none are ${spokenState(stateWord, "en")}", "لا، لا يوجد أي منها ${spokenState(stateWord, "ar")}"), "query_answer", lang, convId, rec.intent)
            else ConversationResult(say(lang, "Yes, ${names(matching)}", "نعم، ${names(matching)}"), "query_answer", lang, convId, rec.intent, success = matching.map { it.entityId to it.displayName })
        } else {
            val t = targets.first()
            if (t.state.state == stateWord) ConversationResult(say(lang, "Yes, ${t.displayName} is ${spokenState(stateWord, "en")}", "نعم، ${t.displayName} ${spokenState(stateWord, "ar")}"), "query_answer", lang, convId, rec.intent, success = listOf(t.entityId to t.displayName))
            else ConversationResult(say(lang, "No, ${t.displayName} is ${spokenState(t.state.state, "en")}", "لا، ${t.displayName} ${spokenState(t.state.state, "ar")}"), "query_answer", lang, convId, rec.intent, success = listOf(t.entityId to t.displayName))
        }
    }

    /** Targets named by the recognition: a name (best matches), else area and/or domain. */
    private fun targets(rec: Recognition, m: EntityMatcher, domains: Set<String>?): List<AssistEntity> {
        val slotDomain = (rec.text("domain"))?.let { d -> BuiltInSentences.DOMAIN_WORDS[d] ?: TextNormalizer.variants(d).firstNotNullOfOrNull { BuiltInSentences.DOMAIN_WORDS[it] } ?: d.takeIf { it.matches(Regex("[a-z_]+")) } }
        val domainSet = when {
            slotDomain != null && domains != null -> domains.intersect(setOf(slotDomain)).ifEmpty { domains }
            slotDomain != null -> setOf(slotDomain)
            else -> domains
        }
        rec.slots["name"]?.let { words -> return m.matchName(words, domainSet ?: INTENT_DOMAINS[rec.intent]).map { it.entity } }
        val area = rec.slots["area"]?.let { m.matchArea(it)?.first }
        return when {
            area != null -> m.inArea(area.id, domainSet)
            domainSet != null -> m.ofDomain(domainSet)
            else -> emptyList()
        }
    }

    private fun noTargets(lang: String, convId: String, rec: Recognition) =
        error(lang, convId, "no_valid_targets", "I couldn't find that device.", "لم أجد هذا الجهاز.", rec.intent)

    private fun error(lang: String, convId: String, code: String, en: String, ar: String, intent: String? = null) =
        ConversationResult(say(lang, en, ar), "error", lang, convId, intent, errorCode = code)

    private fun names(t: List<AssistEntity>): String = when {
        t.size <= 3 -> t.joinToString(", ") { it.displayName }
        else -> "${t.size} devices"
    }

    private fun pendingKey(caller: AssistCaller, convId: String) = "${caller.userId ?: "-"}|$convId"

    /** Stores a confirmation, dropping expired ones and the oldest beyond [MAX_PENDING]. Call under [lock]. */
    private fun putPending(key: String, p: Pending) {
        val now = runtime.time.now()
        pending.entries.removeAll { it.value.expires <= now }
        pending.remove(key)
        pending[key] = p
        while (pending.size > MAX_PENDING) pending.remove(pending.keys.first())
    }

    companion object {
        val CONFIRM_TTL: Duration = 30.seconds
        const val MAX_PENDING = 256
        const val PLUGIN_INTENT_PREFIX = "plugin:"
        /** Slot names that take free words (no fixed vocabulary). An intent script may not put them into an entity field. */
        val WILDCARD_SLOTS = setOf("item", "text", "list")
        /** Slot checks one utterance may make before matching stops. */
        const val MATCH_BUDGET = 20_000

        /** Intents the built-in agent handles. A plugin may not claim one of these names. */
        val BUILT_IN_INTENTS: Set<String> = setOf(
            Intents.NEVERMIND, Intents.TURN_ON, Intents.TURN_OFF, Intents.TOGGLE, Intents.COVER_OPEN, Intents.COVER_CLOSE,
            Intents.LIGHT_SET, Intents.CLIMATE_SET_TEMPERATURE, Intents.MEDIA_PAUSE, Intents.MEDIA_UNPAUSE, Intents.MEDIA_NEXT,
            Intents.SET_VOLUME, Intents.GET_STATE, Intents.START_TIMER, Intents.CANCEL_TIMER, Intents.SHOPPING_LIST_ADD,
            Intents.LIST_ADD, Intents.CREATE_AUTOMATION,
        )

        /** Domains each intent may address by name. */
        val INTENT_DOMAINS: Map<String, Set<String>> = mapOf(
            Intents.LIGHT_SET to setOf("light"),
            Intents.CLIMATE_SET_TEMPERATURE to setOf("climate", "water_heater"),
            Intents.MEDIA_PAUSE to setOf("media_player"), Intents.MEDIA_UNPAUSE to setOf("media_player"), Intents.MEDIA_NEXT to setOf("media_player"),
            Intents.SET_VOLUME to setOf("media_player"),
        )

        fun say(lang: String, en: String, ar: String) = if (lang == "ar") ar else en

        fun colorOf(words: String): List<Int>? = BuiltInSentences.COLORS[words] ?: TextNormalizer.variants(words).firstNotNullOfOrNull { BuiltInSentences.COLORS[it] }

        private val AR_STATES = mapOf(
            "on" to "شغال", "off" to "مطفأ", "open" to "مفتوح", "closed" to "مغلق", "locked" to "مقفل", "unlocked" to "غير مقفل",
            "home" to "في البيت", "not_home" to "خارج البيت", "playing" to "يعمل", "paused" to "متوقف مؤقتاً", "idle" to "خامل", "unavailable" to "غير متاح",
        )

        fun spokenState(state: String, lang: String): String = if (lang == "ar") AR_STATES[state] ?: state else state.replace('_', ' ')

        fun spokenDuration(d: Duration, lang: String): String {
            val h = d.inWholeHours; val m = d.inWholeMinutes % 60; val s = d.inWholeSeconds % 60
            val parts = ArrayList<String>()
            if (lang == "ar") {
                if (h > 0) parts += "$h ساعة"; if (m > 0) parts += "$m دقيقة"; if (s > 0) parts += "$s ثانية"
                return parts.joinToString(" و")
            }
            if (h > 0) parts += "$h hour" + if (h > 1) "s" else ""
            if (m > 0) parts += "$m minute" + if (m > 1) "s" else ""
            if (s > 0) parts += "$s second" + if (s > 1) "s" else ""
            return parts.joinToString(" and ")
        }
    }
}

internal fun JsonElement.isPrimitiveTrue() = (this as? JsonPrimitive)?.content == "true"
