package com.homecore.smarthome

import com.homecore.smarthome.model.apply
import com.homecore.smarthome.platform.AssistantIntent
import com.homecore.smarthome.platform.DeepLinkRouter
import com.homecore.smarthome.repository.SeedData
import com.homecore.smarthome.voice.VoiceAssistantAdapter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class VoiceAssistantAdapterTest {
    private val adapter = VoiceAssistantAdapter()
    private val devices = SeedData.devices

    @Test fun alexaPowerDirective() {
        val req = assertNotNull(adapter.parseAlexaDirective(adapter.sampleAlexaDirective("light_bedroom", true), devices))
        assertEquals(true, req.commands.single().isOn)
        val updated = devices.map { d -> req.commands.fold(d) { acc, c -> if (c.deviceId == d.id) acc.apply(c) else acc } }
        val resp = req.respond(updated, emptyMap())
        val props = resp["context"]!!.jsonObject["properties"]!!.jsonArray
        val power = props.first { it.jsonObject["name"]!!.jsonPrimitive.content == "powerState" }
        assertEquals("ON", power.jsonObject["value"]!!.jsonPrimitive.content)
    }

    @Test fun alexaThermostat() {
        val req = assertNotNull(adapter.parseAlexaDirective(adapter.sampleAlexaThermostatDirective("ac_living", 21), devices))
        assertEquals(21, req.commands.single().targetTempC)
    }

    @Test fun googleExecute() {
        val req = assertNotNull(adapter.parseGoogleRequest(adapter.sampleGoogleExecute("light_kitchen", 40), devices))
        assertEquals(40, req.commands.single().brightness)
        val resp = req.respond(devices, emptyMap())
        val status = resp["payload"]!!.jsonObject["commands"]!!.jsonArray.first().jsonObject["status"]!!.jsonPrimitive.content
        assertEquals("SUCCESS", status)
    }

    @Test fun googleSyncHasAllDevices() {
        val sync = adapter.googleSync(devices, "r", "u")
        assertEquals(devices.size, sync["payload"]!!.jsonObject["devices"]!!.jsonArray.size)
        // Round-trips as valid JSON
        Json.parseToJsonElement(adapter.pretty(sync))
    }

    @Test fun googleQuery() {
        val req = assertNotNull(adapter.parseGoogleRequest(adapter.sampleGoogleQuery(listOf("sensor_living")), devices))
        val state = req.respond(devices, emptyMap())["payload"]!!.jsonObject["devices"]!!.jsonObject["sensor_living"]!!.jsonObject
        assertNotNull(state["temperatureAmbientCelsius"])
    }

    @Test fun deepLinks() {
        assertEquals(AssistantIntent.RunScene("movie_night"), DeepLinkRouter.parse("homecore://scene/movie_night"))
        assertEquals(AssistantIntent.SetPower("plug_tv", false), DeepLinkRouter.parse("homecore://device/plug_tv/off"))
        assertEquals(AssistantIntent.FreeText("turn on tv"), DeepLinkRouter.parse("homecore://command?text=turn%20on+tv"))
        assertEquals(AssistantIntent.FreeText("شغل"), DeepLinkRouter.parse("homecore://command?text=%D8%B4%D8%BA%D9%84"))
    }
}
