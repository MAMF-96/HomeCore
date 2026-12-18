package com.homecore.smarthome

import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.repository.SeedData
import com.homecore.smarthome.voice.VoiceCommandHandler
import com.homecore.smarthome.voice.VoiceIntent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VoiceCommandHandlerTest {
    private val handler = VoiceCommandHandler()
    private fun parse(t: String) = handler.parse(t, SeedData.devices, SeedData.scenes)

    @Test fun englishLightOn() {
        val i = assertIs<VoiceIntent.Control>(parse("Turn on living room light"))
        assertEquals(listOf("light_living"), i.commands.map { it.deviceId })
        assertEquals(true, i.commands.single().isOn)
    }

    @Test fun englishOff() {
        val i = assertIs<VoiceIntent.Control>(parse("switch off the kitchen light"))
        assertEquals(false, i.commands.single().isOn)
    }

    @Test fun acTemperature() {
        val i = assertIs<VoiceIntent.Control>(parse("Set AC to 22"))
        assertTrue(i.commands.all { it.targetTempC == 22 })
        assertEquals(setOf("ac_living", "ac_bedroom"), i.commands.map { it.deviceId }.toSet())
    }

    @Test fun brightnessPercent() {
        val i = assertIs<VoiceIntent.Control>(parse("Bedroom lamp 30%"))
        assertEquals(30, i.commands.single().brightness)
    }

    @Test fun arabicLight() {
        val i = assertIs<VoiceIntent.Control>(parse("شغل نور الصالة"))
        assertEquals("light_living", i.commands.single().deviceId)
        assertEquals(true, i.commands.single().isOn)
    }

    @Test fun arabicAcWithArabicDigits() {
        val i = assertIs<VoiceIntent.Control>(parse("اضبط مكيف غرفة النوم على ٢٤"))
        assertEquals("ac_bedroom", i.commands.single().deviceId)
        assertEquals(24, i.commands.single().targetTempC)
    }

    @Test fun arabicOffKettle() {
        val i = assertIs<VoiceIntent.Control>(parse("طفي الغلاية"))
        assertEquals("plug_kettle", i.commands.single().deviceId)
        assertEquals(false, i.commands.single().isOn)
    }

    @Test fun arabicCoolMode() {
        val i = assertIs<VoiceIntent.Control>(parse("وضع تبريد لمكيف غرفة النوم"))
        assertEquals(AcMode.COOL, i.commands.single().acMode)
    }

    @Test fun scenes() {
        assertEquals("movie_night", assertIs<VoiceIntent.RunScene>(parse("Movie night")).scene.id)
        assertEquals("good_morning", assertIs<VoiceIntent.RunScene>(parse("صباح الخير")).scene.id)
    }

    @Test fun everythingOff() {
        val i = assertIs<VoiceIntent.Control>(parse("turn off everything"))
        assertTrue(i.commands.size >= 7)
        assertTrue(i.commands.all { it.isOn == false })
    }

    @Test fun query() {
        val i = assertIs<VoiceIntent.Query>(parse("What's the temperature in the bedroom?"))
        assertTrue(i.devices.any { it.id == "sensor_bedroom" })
    }

    @Test fun noFalseMatchOnSubstrings() {
        assertIs<VoiceIntent.Unknown>(parse("teach me something"))
    }
}
