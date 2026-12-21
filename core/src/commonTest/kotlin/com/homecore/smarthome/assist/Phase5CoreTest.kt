package com.homecore.smarthome.assist

import com.homecore.smarthome.automation.AutomationHarness
import com.homecore.smarthome.automation.json
import com.homecore.smarthome.domains.AlarmCodeException
import com.homecore.smarthome.domains.CodeHasher
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EventTypes
import com.homecore.smarthome.plugins.PluginException
import com.homecore.smarthome.plugins.PluginManifest
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class AlarmTest {
    private suspend fun kotlinx.coroutines.test.TestScope.panel(): AutomationHarness {
        val h = AutomationHarness(this)
        h.start()
        h.system.domains.create(json(
            "domain" to "alarm_control_panel", "name" to "House", "code" to "1234",
            "arming_time" to json("armed_away" to 60, "armed_home" to 0), "delay_time" to json("armed_away" to 30, "armed_home" to 0),
            "trigger_time" to 120, "max_attempts" to 3, "lockout_seconds" to 60,
        ))
        testScheduler.runCurrent()
        return h
    }

    /** A call from a signed-in, non-admin user over the WebSocket (the default: the panel's code rules apply). */
    private fun user(id: String = "owner") = Context(userId = id, isAdmin = false, source = "ws")
    private val admin = Context(userId = "admin", isAdmin = true, source = "ws")

    private suspend fun AutomationHarness.alarm(service: String, code: String? = null, context: Context = user()) =
        runtime.services.call("alarm_control_panel", service,
            if (code == null) json("entity_id" to "alarm_control_panel.house") else json("entity_id" to "alarm_control_panel.house", "code" to code),
            context = context)

    @Test
    fun armsAfterArmingTimeAndTriggersAfterDelay() = runTest {
        val h = panel()
        assertEquals("disarmed", h.state("alarm_control_panel.house"))
        assertTrue(h.alarm("alarm_arm_away").isFailure) // code required
        h.alarm("alarm_arm_away", "1234").getOrThrow()
        assertEquals("arming", h.state("alarm_control_panel.house"))
        assertEquals("armed_away", h.attr("alarm_control_panel.house", "next_state"))
        h.advance(59.seconds); assertEquals("arming", h.state("alarm_control_panel.house"))
        h.advance(2.seconds); assertEquals("armed_away", h.state("alarm_control_panel.house"))
        h.alarm("alarm_trigger", "1234").getOrThrow()
        assertEquals("pending", h.state("alarm_control_panel.house"))
        h.advance(31.seconds); assertEquals("triggered", h.state("alarm_control_panel.house"))
        h.advance(121.seconds); assertEquals("armed_away", h.state("alarm_control_panel.house"))
        h.alarm("alarm_disarm", "1234").getOrThrow()
        assertEquals("disarmed", h.state("alarm_control_panel.house"))
        // armed_home has no arming / delay time.
        h.alarm("alarm_arm_home", "1234").getOrThrow(); assertEquals("armed_home", h.state("alarm_control_panel.house"))
        h.alarm("alarm_trigger", "1234").getOrThrow(); assertEquals("triggered", h.state("alarm_control_panel.house"))
        h.alarm("alarm_disarm", "1234").getOrThrow(); assertEquals("disarmed", h.state("alarm_control_panel.house"))
        // A trigger while disarmed does nothing.
        h.alarm("alarm_trigger", "1234").getOrThrow(); assertEquals("disarmed", h.state("alarm_control_panel.house"))
    }

    @Test
    fun lockoutAfterWrongCodesDoublesAndResets() = runTest {
        val h = panel()
        h.alarm("alarm_arm_home", "1234").getOrThrow()
        repeat(2) { assertTrue(h.alarm("alarm_disarm", "0000").exceptionOrNull() is AlarmCodeException) }
        val third = h.alarm("alarm_disarm", "9999").exceptionOrNull()
        assertTrue(third?.message!!.contains("locked"), third.message)
        // Even the right code is refused during the lockout.
        assertTrue(h.alarm("alarm_disarm", "1234").isFailure)
        assertEquals("armed_home", h.state("alarm_control_panel.house"))
        assertNotNull(h.attr("alarm_control_panel.house", "locked_out_until"))
        h.advance(61.seconds)
        repeat(3) { h.alarm("alarm_disarm", "1111") }
        h.advance(61.seconds)
        assertTrue(h.alarm("alarm_disarm", "1234").isFailure, "second lockout lasts 120 s")
        h.advance(60.seconds)
        h.alarm("alarm_disarm", "1234").getOrThrow()
        assertEquals("disarmed", h.state("alarm_control_panel.house"))
    }

    @Test
    fun codesAreNeverStoredReturnedOrPublished() = runTest {
        val h = panel()
        val events = mutableListOf<String>()
        backgroundScope.launch { h.runtime.bus.events.collect { if (it.type == EventTypes.CALL_SERVICE) events += it.data.toString() } }
        testScheduler.runCurrent()
        h.alarm("alarm_arm_home", "1234").getOrThrow()
        testScheduler.runCurrent()
        assertTrue(events.isNotEmpty() && events.none { "1234" in it }, events.toString())
        assertFalse("1234" in h.system.domains.list().toString())
        assertFalse(h.store.snapshot().values.any { "1234" in it })
        assertFalse(h.runtime.states["alarm_control_panel.house"].toString().contains("1234"))
        h.system.domains.setAlarmCode("alarm_control_panel.house", "Omar", "5678", "u2")
        h.alarm("alarm_disarm", "5678", user("u2")).getOrThrow()
        assertTrue(h.system.domains.list().toString().contains("Omar"))
    }

    @Test
    fun hashing() {
        val stored = CodeHasher.hash("2468")
        assertTrue(CodeHasher.verify("2468", stored))
        assertFalse(CodeHasher.verify("2469", stored))
        assertFalse(CodeHasher.verify("2468", "garbage"))
    }

    @Test
    fun cameraMotionBlueprintTriggersArmedAlarm() = runTest {
        val h = panel()
        h.set("binary_sensor.cam_motion", "off")
        h.automation("""
            use_blueprint:
              path: homecore/camera_motion_alarm.yaml
              input:
                motion_entity: binary_sensor.cam_motion
                alarm_panel: alarm_control_panel.house
        """.trimIndent())
        h.set("binary_sensor.cam_motion", "on")
        assertEquals("disarmed", h.state("alarm_control_panel.house"))
        h.set("binary_sensor.cam_motion", "off")
        h.alarm("alarm_arm_away", "1234").getOrThrow(); h.advance(61.seconds)
        h.set("binary_sensor.cam_motion", "on")
        assertEquals("pending", h.state("alarm_control_panel.house"))
    }
}

class DomainServicesTest {
    private suspend fun kotlinx.coroutines.test.TestScope.home(): AutomationHarness = AutomationHarness(this).also { it.start() }

    private suspend fun AutomationHarness.call(domain: String, service: String, id: String, vararg data: Pair<String, Any?>) =
        runtime.services.call(domain, service, json("entity_id" to id, *data)).getOrThrow()

    @Test
    fun everyDomain() = runTest {
        val h = home()
        val d = h.system.domains
        val cover = d.create(json("domain" to "cover", "name" to "Blind", "supports_tilt" to true))
        h.call("cover", "set_cover_position", cover, "position" to 40); assertEquals("open", h.state(cover)); assertEquals("40", h.attr(cover, "current_position"))
        h.call("cover", "set_cover_tilt_position", cover, "tilt_position" to 70); assertEquals("70", h.attr(cover, "current_tilt_position"))
        h.call("cover", "close_cover", cover); assertEquals("closed", h.state(cover))
        h.runtime.services.call("homeassistant", "turn_on", json("entity_id" to cover)).getOrThrow(); assertEquals("open", h.state(cover))

        val fan = d.create(json("domain" to "fan", "name" to "Fan", "preset_modes" to JsonArray(listOf(JsonPrimitive("sleep"))), "speed_count" to 4))
        h.call("fan", "turn_on", fan); assertEquals("on", h.state(fan)); assertEquals("25", h.attr(fan, "percentage"))
        h.call("fan", "increase_speed", fan); assertEquals("50", h.attr(fan, "percentage"))
        h.call("fan", "oscillate", fan, "oscillating" to true); assertEquals("true", h.attr(fan, "oscillating"))
        h.call("fan", "set_direction", fan, "direction" to "reverse"); assertEquals("reverse", h.attr(fan, "direction"))
        h.call("fan", "set_preset_mode", fan, "preset_mode" to "sleep"); assertEquals("sleep", h.attr(fan, "preset_mode"))
        h.call("fan", "set_percentage", fan, "percentage" to 0); assertEquals("off", h.state(fan))
        assertTrue(h.runtime.services.call("fan", "set_preset_mode", json("entity_id" to fan, "preset_mode" to "turbo")).isFailure)

        val vac = d.create(json("domain" to "vacuum", "name" to "Robot"))
        h.call("vacuum", "start", vac); assertEquals("cleaning", h.state(vac))
        h.call("vacuum", "pause", vac); assertEquals("paused", h.state(vac))
        h.call("vacuum", "set_fan_speed", vac, "fan_speed" to "turbo"); assertEquals("turbo", h.attr(vac, "fan_speed"))
        h.call("vacuum", "return_to_base", vac); assertEquals("returning", h.state(vac))
        h.call("vacuum", "locate", vac)

        val valve = d.create(json("domain" to "valve", "name" to "Water main"))
        h.call("valve", "set_valve_position", valve, "position" to 50); assertEquals("open", h.state(valve))
        h.call("valve", "close_valve", valve); assertEquals("closed", h.state(valve))

        val hum = d.create(json("domain" to "humidifier", "name" to "Humidifier", "available_modes" to JsonArray(listOf(JsonPrimitive("normal"), JsonPrimitive("eco")))))
        h.call("humidifier", "turn_on", hum); h.call("humidifier", "set_humidity", hum, "humidity" to 45); h.call("humidifier", "set_mode", hum, "mode" to "eco")
        assertEquals("45", h.attr(hum, "humidity")); assertEquals("eco", h.attr(hum, "mode"))

        val wh = d.create(json("domain" to "water_heater", "name" to "Boiler"))
        h.call("water_heater", "set_temperature", wh, "temperature" to 60); assertEquals("60.0", h.attr(wh, "temperature"))
        h.call("water_heater", "set_operation_mode", wh, "operation_mode" to "performance"); assertEquals("performance", h.state(wh))
        h.call("water_heater", "turn_off", wh); assertEquals("off", h.state(wh))

        val sel = d.create(json("domain" to "select", "name" to "Mode", "options" to JsonArray(listOf("a", "b", "c").map(::JsonPrimitive))))
        h.call("select", "select_next", sel); assertEquals("b", h.state(sel))
        h.call("select", "select_last", sel); h.call("select", "select_next", sel); assertEquals("a", h.state(sel))
        h.call("select", "select_option", sel, "option" to "c"); assertEquals("c", h.state(sel))

        val num = d.create(json("domain" to "number", "name" to "Level", "min" to 0, "max" to 10, "step" to 0.5))
        h.call("number", "set_value", num, "value" to 7.5); assertEquals("7.5", h.state(num))
        assertTrue(h.runtime.services.call("number", "set_value", json("entity_id" to num, "value" to 11)).isFailure)

        val btn = d.create(json("domain" to "button", "name" to "Doorbell chime"))
        h.call("button", "press", btn); assertTrue(h.state(btn)!!.startsWith("2026-"))

        val txt = d.create(json("domain" to "text", "name" to "Message", "max" to 5))
        h.call("text", "set_value", txt, "value" to "hello"); assertEquals("hello", h.state(txt))
        assertTrue(h.runtime.services.call("text", "set_value", json("entity_id" to txt, "value" to "too long")).isFailure)

        val date = d.create(json("domain" to "date", "name" to "Holiday")); h.call("date", "set_value", date, "date" to "2027-01-07"); assertEquals("2027-01-07", h.state(date))
        val time = d.create(json("domain" to "time", "name" to "Wake")); h.call("time", "set_value", time, "time" to "06:30"); assertEquals("06:30:00", h.state(time))
        val dt = d.create(json("domain" to "datetime", "name" to "Trip")); h.call("datetime", "set_value", dt, "datetime" to "2027-01-07T08:00:00Z"); assertEquals("2027-01-07T08:00:00Z", h.state(dt))

        val ev = d.create(json("domain" to "event", "name" to "Remote", "event_types" to JsonArray(listOf(JsonPrimitive("single"), JsonPrimitive("double")))))
        h.call("event", "trigger", ev, "event_type" to "double"); assertEquals("double", h.attr(ev, "event_type"))

        val img = d.create(json("domain" to "image", "name" to "Map", "url" to "https://example.org/map.png")); assertEquals("https://example.org/map.png", h.attr(img, "entity_picture"))

        val siren = d.create(json("domain" to "siren", "name" to "Siren"))
        h.call("siren", "turn_on", siren, "duration" to 10); assertEquals("on", h.state(siren))
        h.advance(11.seconds); assertEquals("off", h.state(siren))

        val mower = d.create(json("domain" to "lawn_mower", "name" to "Mower"))
        h.call("lawn_mower", "start_mowing", mower); assertEquals("mowing", h.state(mower)); h.call("lawn_mower", "dock", mower); assertEquals("docked", h.state(mower))

        val upd = d.create(json("domain" to "update", "name" to "Firmware", "installed_version" to "1.0", "latest_version" to "1.1"))
        assertEquals("on", h.state(upd)); h.call("update", "install", upd); assertEquals("off", h.state(upd)); assertEquals("1.1", h.attr(upd, "installed_version"))

        val lock = d.create(json("domain" to "lock", "name" to "Shed", "code" to "4321"))
        assertTrue(h.runtime.services.call("lock", "unlock", json("entity_id" to lock, "code" to "0000")).isFailure)
        h.call("lock", "unlock", lock, "code" to "4321"); assertEquals("unlocked", h.state(lock))
        assertEquals("^\\d{4,32}$", h.attr(lock, "code_format"))
    }

    @Test
    fun statePersistsAcrossRestarts() = runTest {
        val h = home()
        val fan = h.system.domains.create(json("domain" to "fan", "name" to "Fan"))
        h.call("fan", "set_percentage", fan, "percentage" to 75)
        h.system.stop()
        val h2 = AutomationHarness(this, h.store)
        h2.start()
        assertEquals("on", h2.state(fan)); assertEquals("75", h2.attr(fan, "percentage"))
        h2.system.domains.delete(fan)
        assertEquals(null, h2.state(fan))
    }

    @Test
    fun badConfigsAreRefused() = runTest {
        val h = home()
        assertFailsWith<Exception> { h.system.domains.create(json("domain" to "teleporter", "name" to "X")) }
        assertFailsWith<Exception> { h.system.domains.create(json("domain" to "select", "name" to "X")) }
        assertFailsWith<Exception> { h.system.domains.create(json("domain" to "alarm_control_panel", "name" to "X", "code" to "12")) }
    }
}

class DrafterTest {
    @Test
    fun draftsEnglishAndArabic() = runTest {
        val h = assistHome()
        h.set("binary_sensor.front_door", "off", json("friendly_name" to "Front door sensor", "friendly_name_ar" to "حساس الباب", "device_class" to "door"))
        h.set("light.porch", "off", json("friendly_name" to "Porch light", "friendly_name_ar" to "ضوء المدخل"))
        val m = h.system.assist.agent.matcher()
        val d = AutomationDrafter(m)
        val en = d.draft("when the front door sensor opens after sunset turn on the porch light")
        assertTrue(en.complete, en.problems.toString())
        val trig = en.config["triggers"]!!.jsonArray[0].jsonObject
        assertEquals("binary_sensor.front_door", trig["entity_id"]!!.jsonPrimitive.content)
        assertEquals("on", trig["to"]!!.jsonPrimitive.content)
        assertEquals("sunset", en.config["conditions"]!!.jsonArray[0].jsonObject["after"]!!.jsonPrimitive.content)
        assertEquals("light.turn_on", en.config["actions"]!!.jsonArray[0].jsonObject["action"]!!.jsonPrimitive.content)

        val ar = d.draft("عندما يفتح حساس الباب بعد الغروب شغل ضوء المدخل")
        assertTrue(ar.complete, ar.problems.toString())
        assertEquals(en.config["triggers"], ar.config["triggers"])
        assertEquals(en.config["actions"], ar.config["actions"])

        val time = d.draft("at 7:30 pm turn off the kitchen blinds and the coffee machine")
        assertTrue(time.complete, time.problems.toString())
        assertEquals("19:30:00", time.config["triggers"]!!.jsonArray[0].jsonObject["at"]!!.jsonPrimitive.content)
        assertEquals(2, time.config["actions"]!!.jsonArray.size)

        val sun = d.draft("at sunset turn on the living lamp")
        assertEquals("sun", sun.config["triggers"]!!.jsonArray[0].jsonObject["trigger"]!!.jsonPrimitive.content)

        assertFalse(d.draft("make me a sandwich").complete)
        // Valid for the engine.
        h.system.automations.save("drafted", en.config)
    }

    @Test
    fun assistCreatesDraftNotAutomation() = runTest {
        val h = assistHome()
        h.set("light.porch", "off", json("friendly_name" to "Porch light"))
        val r = h.system.assist.agent.process("create an automation when the front door unlocks turn on the porch light")
        assertEquals("action_done", r.responseType, r.speech)
        assertNotNull(r.extra?.get("automation_draft"))
        assertTrue(h.system.automations.configs().isEmpty())
    }
}

class SuggestionsTest {
    private val tz = TimeZone.UTC
    private val day0 = LocalDate(2026, 12, 1).atStartOfDayIn(tz)
    private fun at(day: Int, h: Int, m: Int) = day0 + day.days + h.hours + m.minutes

    @Test
    fun dailyRoutineBecomesTimeTrigger() {
        val hist = (0 until 10).flatMap { d -> listOf(StateRecord("light.hall", "on", at(d, 7, if (d % 2 == 0) 2 else 9)), StateRecord("light.hall", "off", at(d, 9, 15 + d * 7))) }
        val out = AutomationSuggestions(tz, names = { "Hall light" }).suggest(hist, at(11, 0, 0))
        val s = out.first { it.kind == "routine_time" && it.id.endsWith(":on") }
        assertEquals("07:05:00", s.automation["triggers"]!!.jsonArray[0].jsonObject["at"]!!.jsonPrimitive.content)
        assertTrue(s.titleAr.isNotBlank())
        // Already automated or dismissed → gone.
        assertTrue(AutomationSuggestions(tz).suggest(hist, at(11, 0, 0), usedEntities = setOf("light.hall")).none { it.kind.startsWith("routine") })
        assertTrue(AutomationSuggestions(tz).suggest(hist, at(11, 0, 0), dismissed = setOf(s.id)).none { it.id == s.id })
    }

    @Test
    fun sunsetRoutineBecomesSunTrigger() {
        // Sunset drifts 4 minutes a day; the light follows it, the clock time does not.
        val sunset = { d: LocalDate -> val i = (d.toEpochDays() - LocalDate(2026, 12, 1).toEpochDays()); (day0 + i.days + 16.hours + (i * 4).minutes) to null as Instant? }
        val hist = (0 until 10).flatMap { d -> listOf(StateRecord("light.porch", "on", at(d, 16, 10 + d * 4)), StateRecord("light.porch", "off", at(d, 23, 0))) }
        val s = AutomationSuggestions(tz, sunTimes = { sunset(it) }).suggest(hist, at(11, 0, 0)).first { it.kind.startsWith("routine") && it.id.endsWith(":on") }
        assertEquals("routine_sun", s.kind)
        assertEquals("sunset", s.automation["triggers"]!!.jsonArray[0].jsonObject["event"]!!.jsonPrimitive.content)
    }

    @Test
    fun presenceAndEnergy() {
        val hist = ArrayList<StateRecord>()
        for (d in 0 until 5) {
            hist += StateRecord("person.a", "home", at(d, 6, 0))
            hist += StateRecord("light.desk", "on", at(d, 7, 0))
            hist += StateRecord("switch.tv", "on", at(d, 7, 30))
            hist += StateRecord("person.a", "not_home", at(d, 8, 0))
            hist += StateRecord("switch.tv", "off", at(d, 8, 5))
            hist += StateRecord("person.a", "home", at(d, 18, 0))
            hist += StateRecord("light.desk", "off", at(d, 23, 0))
        }
        hist += StateRecord("switch.heater", "on", at(0, 20, 0))
        hist += StateRecord("switch.heater", "off", at(4, 6, 0))
        val out = AutomationSuggestions(tz).suggest(hist.sortedBy { it.time }, at(6, 0, 0))
        assertTrue(out.any { it.kind == "presence_leave" && it.entityId == "switch.tv" }, out.map { it.id }.toString())
        assertTrue(out.any { it.kind == "energy_left_on" && it.entityId == "switch.heater" }, out.map { it.id }.toString())
        assertTrue(out.any { it.kind == "energy_away" && it.entityId == "light.desk" }, out.map { it.id }.toString())
    }
}

class PluginManifestTest {
    private val good = """
        id: garden_pack
        name: Garden pack
        version: 1.2.0
        author: Example
        permissions: [blueprints, dashboards, template_entities, "rest:api.example.org"]
        blueprints:
          - yaml: |
              blueprint: {name: Water, domain: automation}
              triggers: []
              actions: []
        dashboards:
          - url_path: plugin-garden
            title: Garden
            config: {views: [{title: Garden, cards: []}]}
        template_entities:
          - name: Soil dry
            state: "{{ 1 }}"
        rest_sensors:
          - name: Rain
            resource: https://api.example.org/rain
            scan_interval: 600
    """.trimIndent()

    @Test
    fun validManifest() {
        val m = PluginManifest.parse(good)
        assertEquals("garden_pack", m.id)
        assertEquals(setOf("api.example.org"), m.restHosts)
        assertTrue(PluginManifest.older("1.2.0", "1.10.0"))
        assertTrue(PluginManifest.older("1.0.0-beta", "1.0.0"))
    }

    @Test
    fun refusals() {
        fun bad(text: String, what: String) = assertTrue(assertFailsWith<PluginException> { PluginManifest.parse(text) }.message!!.contains(what, ignoreCase = true), what)
        bad(good.replace("id: garden_pack", "id: Garden!"), "id")
        bad(good.replace("version: 1.2.0", "version: one"), "version")
        bad(good.replace("permissions: [blueprints, ", "permissions: ["), "blueprints")
        bad(good.replace("https://api.example.org/rain", "https://evil.example.com/rain"), "not in the plugin")
        bad(good.replace("https://api.example.org/rain", "http://api.example.org/rain"), "https")
        bad(good.replace("scan_interval: 600", "scan_interval: 5"), "30 seconds")
        bad(good.replace("url_path: plugin-garden", "url_path: lovelace"), "plugin-")
        bad("$good\njar: evil.jar", "Unknown key")
        bad(good.replace("permissions: [", "permissions: [code_exec, "), "Unknown permission")
        bad(good + "\nvirtual_entities:\n  - {domain: lock, name: x}", "virtual_entities")
        bad(good.replace("permissions: [", "permissions: [virtual_entities, ") + "\nvirtual_entities:\n  - {domain: lock, name: x}", "cannot create lock")
        bad(good.replace("permissions: [", "permissions: [command_line, ") + "\ncommand_line_sensors:\n  - {name: x, command: \"rm -rf /\"}", "argv")
    }
}

class WyomingCodecTest {
    @Test
    fun roundTrip() = runTest {
        val events = listOf(
            WyomingEvent("synthesize", json("text" to "مرحبا hello")),
            WyomingEvent("audio-chunk", json("rate" to 16000, "width" to 2, "channels" to 1), ByteArray(3200) { it.toByte() }),
            WyomingEvent("audio-stop"),
        )
        val bytes = events.map { WyomingCodec.encode(it) }.reduce { a, b -> a + b }
        val src = ByteArraySource(bytes)
        val back = generateSequence { null }.let { listOfNotNull(WyomingCodec.decode(src), WyomingCodec.decode(src), WyomingCodec.decode(src)) }
        assertEquals(events.map { it.type }, back.map { it.type })
        assertEquals("مرحبا hello", back[0].data["text"]!!.jsonPrimitive.content)
        assertTrue(events[1].payload!!.contentEquals(back[1].payload!!))
        assertEquals(null, WyomingCodec.decode(src))
        // Inline data (older peers) is read too.
        val inline = ByteArraySource("""{"type":"transcript","data":{"text":"hi"}}""".encodeToByteArray() + 10)
        assertEquals("hi", WyomingCodec.decode(inline)!!.data["text"]!!.jsonPrimitive.content)
        assertFailsWith<WyomingException> { WyomingCodec.decode(ByteArraySource("""{"type":"x","payload_length":999999999}""".encodeToByteArray() + 10)) }
        assertFailsWith<WyomingException> { WyomingCodec.decode(ByteArraySource("not json\n".encodeToByteArray())) }
        val wav = PcmAudio(16000, 2, 1, ByteArray(100)).toWav()
        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString()); assertEquals(144, wav.size)
    }
}

private operator fun ByteArray.plus(b: Int): ByteArray = this + byteArrayOf(b.toByte())
private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.content
