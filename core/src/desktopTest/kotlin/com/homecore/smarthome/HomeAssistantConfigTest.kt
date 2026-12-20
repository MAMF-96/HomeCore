package com.homecore.smarthome

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationCondition
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.repository.HomeAssistantRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class HomeAssistantConfigTest {
    private val repo = HomeAssistantRepository(CoroutineScope(Dispatchers.Unconfined), DebugLogger(), { HubConfig() }, HttpClient(CIO))

    @Test fun parsesModernHaAutomation() {
        val cfg = Json.parseToJsonElement("""
        {"id":"1700","alias":"Evening","mode":"single",
         "triggers":[{"trigger":"time","at":"18:30:00"},{"trigger":"state","entity_id":"switch.kettle","to":"on"}],
         "conditions":[{"condition":"time","after":"07:00:00","before":"23:00:00"}],
         "actions":[
           {"action":"light.turn_on","target":{"entity_id":"light.living"},"data":{"brightness_pct":60}},
           {"delay":{"minutes":5}},
           {"action":"climate.set_hvac_mode","target":{"entity_id":"climate.ac"},"data":{"hvac_mode":"cool"}},
           {"action":"scene.turn_on","target":{"entity_id":"scene.movie"}},
           {"action":"notify.mobile_app_phone","data":{"message":"done"}}
         ]}""").jsonObject
        val rule = repo.fromHaConfig("automation.evening", cfg)
        assertNull(rule.readOnlyReason)
        assertEquals(AutomationTrigger.Time("18:30"), rule.triggers[0])
        assertEquals(AutomationTrigger.State("switch.kettle", true), rule.triggers[1])
        assertEquals(AutomationCondition.TimeWindow("07:00", "23:00"), rule.conditions.single())
        assertEquals(60, assertIs<AutomationAction.Device>(rule.actions[0]).command.brightness)
        assertEquals(AutomationAction.Delay(300), rule.actions[1])
        assertEquals(AcMode.COOL, assertIs<AutomationAction.Device>(rule.actions[2]).command.acMode)
        assertEquals(AutomationAction.Scene("scene.movie"), rule.actions[3])
        assertEquals(AutomationAction.Notify("done"), rule.actions[4])
    }

    @Test fun legacySchemaAndUnsupportedMarkedReadOnly() {
        val cfg = Json.parseToJsonElement("""
        {"alias":"Sun","trigger":{"platform":"sun","event":"sunset"},"action":[{"service":"switch.turn_on","entity_id":"switch.porch"}]}
        """).jsonObject
        val rule = repo.fromHaConfig("automation.sun", cfg)
        assertNotNull(rule.readOnlyReason)
        assertEquals(1, rule.actions.size)
    }

    @Test fun roundTrip() {
        val cfg = Json.parseToJsonElement("""
        {"alias":"Hot","triggers":[{"trigger":"numeric_state","entity_id":"sensor.t","above":28}],
         "conditions":[{"condition":"state","entity_id":"switch.x","state":"off"}],
         "actions":[{"delay":"00:01:30"}]}""").jsonObject
        val rule = repo.fromHaConfig("automation.hot", cfg)
        val back = repo.toHaConfig(rule, "cfg1")
        val again = repo.fromHaConfig("automation.hot", back)
        assertEquals(rule.copy(readOnlyReason = null), again.copy(readOnlyReason = null))
        assertEquals(AutomationAction.Delay(90), rule.actions.single())
    }
}
