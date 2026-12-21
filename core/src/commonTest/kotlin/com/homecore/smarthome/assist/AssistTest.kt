package com.homecore.smarthome.assist

import com.homecore.smarthome.automation.AutomationHarness
import com.homecore.smarthome.automation.json
import com.homecore.smarthome.entity.Area
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A home with lights, a cover, a lock, a thermostat and a speaker, in English and Arabic. */
internal suspend fun TestScope.assistHome(): AutomationHarness {
    val h = AutomationHarness(this)
    val rt = h.runtime
    rt.registries.upsertArea(Area("kitchen", "Kitchen", aliases = listOf("المطبخ")))
    rt.registries.upsertArea(Area("living", "Living room", aliases = listOf("الصالة", "الصالون")))
    fun put(id: String, state: String, area: String?, attrs: JsonObject) {
        rt.states.set(id, state, attrs)
        rt.registries.getOrCreateEntity(id.substringBefore('.'), "test", id, id.substringAfter('.')) { it.copy(areaId = area) }
    }
    put("light.kitchen_ceiling", "off", "kitchen", json("friendly_name" to "Ceiling", "friendly_name_ar" to "السقف"))
    put("light.kitchen_counter", "off", "kitchen", json("friendly_name" to "Counter light"))
    put("light.living_lamp", "off", "living", json("friendly_name" to "Living lamp", "friendly_name_ar" to "ضوء الصالة"))
    put("switch.coffee", "off", "kitchen", json("friendly_name" to "Coffee machine", "friendly_name_ar" to "ماكينة القهوة"))
    put("sensor.kitchen_temperature", "22.5", "kitchen", json("friendly_name" to "Kitchen temperature", "device_class" to "temperature", "unit_of_measurement" to "°C"))
    put("climate.hall", "heat", "living", json("friendly_name" to "Thermostat", "friendly_name_ar" to "المكيف", "temperature" to 20))
    put("media_player.speaker", "playing", "living", json("friendly_name" to "Speaker", "friendly_name_ar" to "السماعة", "volume_level" to 0.3))
    put("alarm_control_panel.house", "armed_away", null, json("friendly_name" to "House alarm"))
    for (svc in listOf("set_temperature")) rt.services.register("climate", svc) { c -> h.calls += c; c.entityIds.forEach { rt.states.set(it, "heat", json("friendly_name" to "Thermostat", "temperature" to (c.data["temperature"] as JsonPrimitive).content.toDouble())) } }
    for (svc in listOf("media_pause", "media_play", "media_next_track", "volume_set")) rt.services.register("media_player", svc) { c ->
        h.calls += c
        c.entityIds.forEach { id -> if (svc == "media_pause") rt.states.set(id, "paused", rt.states[id]!!.attributes) else if (svc == "media_play") rt.states.set(id, "playing", rt.states[id]!!.attributes) }
    }
    // Like the harness's fake lights, but keeping the names.
    for (domain in listOf("light", "switch")) {
        rt.services.register(domain, "turn_on") { c -> h.calls += c; c.entityIds.forEach { rt.states.set(it, "on", rt.states[it]!!.attributes) } }
        rt.services.register(domain, "turn_off") { c -> h.calls += c; c.entityIds.forEach { rt.states.set(it, "off", rt.states[it]!!.attributes) } }
        rt.services.register(domain, "toggle") { c -> h.calls += c; c.entityIds.forEach { rt.states.set(it, if (rt.states[it]!!.state == "on") "off" else "on", rt.states[it]!!.attributes) } }
    }
    h.start()
    h.system.domains.create(json("domain" to "cover", "name" to "Garage door", "name_ar" to "باب الكراج", "device_class" to "garage", "area_id" to "living"))
    h.system.domains.create(json("domain" to "cover", "name" to "Kitchen blinds", "name_ar" to "ستارة المطبخ", "area_id" to "kitchen"))
    h.system.domains.create(json("domain" to "lock", "name" to "Front door", "name_ar" to "الباب الأمامي"))
    testScheduler.runCurrent()
    return h
}

class AssistTest {
    private suspend fun AutomationHarness.say(text: String, conv: String? = null) = system.assist.agent.process(text, conversationId = conv)

    @Test
    fun normalisesArabicAndDigits() {
        assertEquals("اضاءه المطبخ 50 %", TextNormalizer.normalize("إضاءةُ المطبخِ ٥٠٪"))
        assertEquals(listOf("المطبخ", "مطبخ"), TextNormalizer.variants("المطبخ"))
        assertTrue("مطبخ" in TextNormalizer.variants("بالمطبخ"))
        assertEquals(25.0, NumberWords.parse(listOf("twenty", "five")))
        assertEquals(25.0, NumberWords.parse(listOf("خمسه", "وعشرين")))
        assertNull(NumberWords.parse(listOf("five", "five")))
    }

    @Test
    fun templatesMatchAlternativesOptionalsAndSlots() {
        val t = SentenceTemplate.parse("(turn|switch) on [the] {name} [please]")
        val m = t.match(TextNormalizer.tokens("switch on the kitchen light please"))
        assertTrue(m.any { it["name"] == listOf("kitchen", "light") })
        assertTrue(t.match(TextNormalizer.tokens("turn on lamp")).isNotEmpty())
        assertTrue(t.match(TextNormalizer.tokens("turn off lamp")).isEmpty())
        val ar = SentenceTemplate.parse("(شغل|ولع) {domain} [في] {area}")
        assertTrue(ar.match(TextNormalizer.tokens("ولّع الضوء في المطبخ")).isNotEmpty())
    }

    /** The intent matrix: sentence → (intent, entity it acts on / answer). */
    @Test
    fun intentMatrixEnglishAndArabic() = runTest {
        val h = assistHome()
        val agent = h.system.assist.agent
        val cases = listOf(
            "turn on the ceiling" to Intents.TURN_ON,
            "switch the coffee machine on" to Intents.TURN_ON,
            "turn off the kitchen lights" to Intents.TURN_OFF,
            "turn on the lights in the living room" to Intents.TURN_ON,
            "toggle living lamp" to Intents.TOGGLE,
            "set the living lamp to 40%" to Intents.LIGHT_SET,
            "make the counter light red" to Intents.LIGHT_SET,
            "set the temperature to 23 degrees" to Intents.CLIMATE_SET_TEMPERATURE,
            "is the front door locked" to Intents.GET_STATE,
            "what is the temperature in the kitchen" to Intents.GET_STATE,
            "open the kitchen blinds" to Intents.COVER_OPEN,
            "close the garage door" to Intents.COVER_CLOSE,
            "pause the speaker" to Intents.MEDIA_PAUSE,
            "resume the music" to Intents.MEDIA_UNPAUSE,
            "next track" to Intents.MEDIA_NEXT,
            "set the volume to 30 percent" to Intents.SET_VOLUME,
            "set a timer for 5 minutes" to Intents.START_TIMER,
            "cancel the timer" to Intents.CANCEL_TIMER,
            "add milk to the shopping list" to Intents.SHOPPING_LIST_ADD,
            "شغل السقف" to Intents.TURN_ON,
            "ولّع ضوء الصالة" to Intents.TURN_ON,
            "شغّل الأضواء في المطبخ" to Intents.TURN_ON,
            "أطفئ ماكينة القهوة" to Intents.TURN_OFF,
            "خلي ضوء الصالة على ٥٠٪" to Intents.LIGHT_SET,
            "غير لون ضوء الصالة الى الأحمر" to Intents.LIGHT_SET,
            "اضبط الحرارة على 22 درجة" to Intents.CLIMATE_SET_TEMPERATURE,
            "هل الباب الأمامي مقفل" to Intents.GET_STATE,
            "كم درجة الحرارة في المطبخ" to Intents.GET_STATE,
            "افتح ستارة المطبخ" to Intents.COVER_OPEN,
            "سكر باب الكراج" to Intents.COVER_CLOSE,
            "ايقاف مؤقت السماعة" to Intents.MEDIA_PAUSE,
            "اضبط الصوت على 40" to Intents.SET_VOLUME,
            "اضبط مؤقت لمدة 10 دقائق" to Intents.START_TIMER,
            "الغ المؤقت" to Intents.CANCEL_TIMER,
            "أضف حليب إلى قائمة التسوق" to Intents.SHOPPING_LIST_ADD,
        )
        val failures = cases.mapNotNull { (text, intent) -> agent.recognize(text)?.intent.takeIf { it != intent }?.let { "$text → $it (want $intent)" } ?: if (agent.recognize(text) == null) "$text → none" else null }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun actsOnTheRightEntities() = runTest {
        val h = assistHome()
        val r = h.say("turn on the kitchen lights")
        assertEquals("action_done", r.responseType)
        assertEquals("on", h.state("light.kitchen_ceiling"))
        assertEquals("on", h.state("light.kitchen_counter"))
        assertEquals("off", h.state("light.living_lamp"))
        h.say("ولّع ضوء الصالة")
        assertEquals("on", h.state("light.living_lamp"))
        h.say("set the living lamp to 40%")
        assertEquals("40", h.calls.last { it.domain == "light" }.data["brightness_pct"]!!.jsonPrimitive.content)
        h.say("make the counter light red")
        assertEquals(JsonArray(listOf(255, 0, 0).map(::JsonPrimitive)), h.calls.last().data["rgb_color"])
        val t = h.say("اضبط الحرارة على 22 درجة")
        assertEquals("ar", t.language)
        assertEquals(22.0, (h.runtime.states["climate.hall"]!!.attributes["temperature"] as JsonPrimitive).content.toDouble())
        h.say("open the kitchen blinds")
        assertEquals("open", h.state("cover.kitchen_blinds"))
        h.say("pause the speaker")
        assertEquals("paused", h.state("media_player.speaker"))
        h.say("set the volume of the speaker to 30 percent")
        assertEquals(0.3, (h.calls.last().data["volume_level"] as JsonPrimitive).content.toDouble())
    }

    @Test
    fun fuzzyNamesAndAliases() = runTest {
        val h = assistHome()
        h.say("turn on the cieling")   // typo
        assertEquals("on", h.state("light.kitchen_ceiling"))
        val s = h.system.assist.settings.value
        h.system.assist.saveSettings(s.copy(aliases = mapOf("switch.coffee" to listOf("espresso", "الاسبريسو"))))
        h.say("turn on the espresso")
        assertEquals("on", h.state("switch.coffee"))
        h.say("اطفي الاسبريسو")
        assertEquals("off", h.state("switch.coffee"))
        val m = h.system.assist.agent.matcher()
        assertEquals("light.kitchen_ceiling", m.matchName(TextNormalizer.tokens("kitchen ceiling")).single().entity.entityId)
        assertEquals("light.kitchen_ceiling", m.matchName(TextNormalizer.tokens("سقف المطبخ")).single().entity.entityId)
        assertTrue(m.matchName(TextNormalizer.tokens("garden hose")).isEmpty())
    }

    @Test
    fun questionsAreAnswered() = runTest {
        val h = assistHome()
        val a = h.say("is the front door locked")
        assertEquals("query_answer", a.responseType)
        assertTrue(a.speech.startsWith("Yes"), a.speech)
        val b = h.say("what is the temperature in the kitchen")
        assertTrue("22.5" in b.speech, b.speech)
        val c = h.say("هل الباب الأمامي مقفل")
        assertTrue(c.speech.startsWith("نعم"), c.speech)
    }

    @Test
    fun locksAndGarageDoorsNeedConfirmation() = runTest {
        val h = assistHome()
        val ask = h.say("unlock the front door", conv = "c1")
        assertEquals("query_answer", ask.responseType)
        assertTrue(ask.continueConversation)
        assertEquals("locked", h.state("lock.front_door"))
        val done = h.say("yes", conv = "c1")
        assertEquals("action_done", done.responseType)
        assertEquals("unlocked", h.state("lock.front_door"))
        // Another conversation cannot confirm it; an expired one does nothing.
        h.say("close the garage door", conv = "c2")
        h.system.domains.create(json("domain" to "cover", "name" to "Gate", "device_class" to "gate"))
        h.advance(31.seconds)
        val late = h.say("yes", conv = "c2")
        assertEquals("error", late.responseType)
        assertEquals("closed", h.state("cover.garage_door"))
        // "no" cancels.
        h.say("lock the front door", conv = "c3")
        h.say("no", conv = "c3")
        assertEquals("unlocked", h.state("lock.front_door"))
    }

    @Test
    fun alarmPanelsAreNotExposedAndNeverDisarmedByVoice() = runTest {
        val h = assistHome()
        assertEquals("error", h.say("turn off the house alarm").responseType)
        h.system.assist.saveSettings(h.system.assist.settings.value.copy(exposed = mapOf("alarm_control_panel.house" to true)))
        h.runtime.services.register("alarm_control_panel", "alarm_disarm") { h.calls += it }
        val r = h.say("turn off the house alarm")
        assertEquals("error", r.responseType)
        assertTrue(h.calls.none { it.domain == "alarm_control_panel" })
    }

    @Test
    fun unexposedEntitiesAreUnknown() = runTest {
        val h = assistHome()
        h.system.assist.saveSettings(h.system.assist.settings.value.copy(exposed = mapOf("switch.coffee" to false)))
        assertEquals("error", h.say("turn on the coffee machine").responseType)
        assertEquals("off", h.state("switch.coffee"))
    }

    @Test
    fun timersFinishOnVirtualTime() = runTest {
        val h = assistHome()
        val events = mutableListOf<String>()
        backgroundScope.launchCollect(h) { events += it }
        h.say("set a timer for 2 minutes")
        assertEquals(1, h.system.assist.timers.timers.value.size)
        h.advance(119.seconds)
        assertTrue(events.isEmpty())
        h.advance(2.seconds)
        assertEquals(listOf(AssistTimers.FINISHED), events)
        h.say("set a timer for 5 minutes")
        assertEquals("action_done", h.say("cancel the timer").responseType)
        h.advance(6.minutes)
        assertEquals(1, events.size)
    }

    @Test
    fun shoppingListAndTodo() = runTest {
        val h = assistHome()
        h.say("add milk to the shopping list")
        h.say("أضف خبز إلى قائمة التسوق")
        val todo = h.system.assist.todo
        assertEquals(listOf("milk", "خبز"), todo.items(TodoManager.SHOPPING_ENTITY).map { it.summary })
        assertEquals("2", h.state("todo.shopping_list"))
        val chores = todo.createList("Chores")
        h.say("add vacuum the hall to the chores list")
        assertEquals(listOf("vacuum the hall"), todo.items(chores).map { it.summary })
        h.runtime.services.call("todo", "update_item", json("entity_id" to TodoManager.SHOPPING_ENTITY, "item" to "milk", "status" to "completed")).getOrThrow()
        assertEquals("1", h.state("todo.shopping_list"))
        val uid = todo.items(TodoManager.SHOPPING_ENTITY)[1].uid
        todo.move(TodoManager.SHOPPING_ENTITY, uid, null)
        assertEquals("خبز", todo.items(TodoManager.SHOPPING_ENTITY).first().summary)
        h.runtime.services.call("todo", "remove_completed_items", json("entity_id" to TodoManager.SHOPPING_ENTITY)).getOrThrow()
        assertEquals(1, todo.items(TodoManager.SHOPPING_ENTITY).size)
        val resp = h.runtime.services.callWithResponse("todo", "get_items", json("entity_id" to TodoManager.SHOPPING_ENTITY)).getOrThrow()
        assertEquals(1, resp!![TodoManager.SHOPPING_ENTITY]!!.jsonObject["items"]!!.jsonArray.size)
    }

    @Test
    fun customSentencesAndIntentScripts() = runTest {
        val h = assistHome()
        h.system.assist.saveSettings(h.system.assist.settings.value.copy(
            customSentences = listOf(CustomSentences("MovieTime", "en", listOf("(start|begin) movie (time|night)")), CustomSentences("MovieTime", "ar", listOf("وقت الفيلم"))),
            intentScripts = mapOf("MovieTime" to IntentScript("Enjoy the movie", Json.parseToJsonElement("""[{"action":"light.turn_off","target":{"entity_id":"light.living_lamp"}}]""") as JsonArray, allowUsers = true)),
        ))
        h.set("light.living_lamp", "on")
        val r = h.say("start movie night")
        assertEquals("Enjoy the movie", r.speech)
        assertEquals("off", h.state("light.living_lamp"))
        assertEquals("MovieTime", h.system.assist.agent.recognize("وقت الفيلم")?.intent)
        assertFalse(runCatching { h.system.assist.saveSettings(h.system.assist.settings.value.copy(customSentences = listOf(CustomSentences("X", "en", listOf("(broken"))))) }.isSuccess)
    }

    @Test
    fun responseJsonIsHaShaped() = runTest {
        val h = assistHome()
        val j = h.say("turn on the ceiling", conv = "abc").toJson()
        assertEquals("abc", j["conversation_id"]!!.jsonPrimitive.content)
        val resp = j["response"]!!.jsonObject
        assertEquals("action_done", resp["response_type"]!!.jsonPrimitive.content)
        assertNotNull(resp["speech"]!!.jsonObject["plain"]!!.jsonObject["speech"])
        assertEquals("light.kitchen_ceiling", resp["data"]!!.jsonObject["success"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun ruleLikeSentencesAreDraftedAndArabicAnswersUseArabicNames() = runTest {
        val h = assistHome()
        val en = h.say("when the front door unlocks after sunset turn on the living lamp")
        assertEquals(Intents.CREATE_AUTOMATION, en.intent)
        assertNotNull(en.extra?.get("automation_draft"))
        val ar = h.say("لما يفتح الباب الأمامي بعد الغروب شغل ضوء الصالة")
        assertEquals(Intents.CREATE_AUTOMATION, ar.intent)
        val daily = h.say("every day at 7:30 turn on the coffee machine")
        assertEquals("action_done", daily.responseType, daily.speech)
        assertTrue("07:30" in daily.extra!!["automation_draft"].toString())
        val on = h.say("شغل ضوء الصالة")
        assertTrue("ضوء الصالة" in on.speech, on.speech)
        assertTrue("Living lamp" in h.say("turn off the living lamp").speech)
    }

    @Test
    fun noMatchIsAnError() = runTest {
        val h = assistHome()
        val r = h.say("sing me a song about turtles")
        assertEquals("error", r.responseType)
        assertEquals("no_intent_match", r.errorCode)
    }
}

private val Json = kotlinx.serialization.json.Json

private fun kotlinx.coroutines.CoroutineScope.launchCollect(h: AutomationHarness, onType: (String) -> Unit) = launch {
    h.runtime.bus.events.collect { if (it.type == AssistTimers.FINISHED) onType(it.type) }
}
