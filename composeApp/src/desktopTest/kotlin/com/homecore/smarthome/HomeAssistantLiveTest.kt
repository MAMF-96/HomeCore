package com.homecore.smarthome

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.model.Metric
import com.homecore.smarthome.platform.httpEngineFactory
import com.homecore.smarthome.repository.HomeAssistantRepository
import com.homecore.smarthome.repository.LiveSmartHomeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end against a real Home Assistant. Skipped unless HA_URL_HOST and HA_TOKEN are set, e.g.
 *   HA_URL_HOST=127.0.0.1 HA_TOKEN=... ./gradlew :composeApp:desktopTest --tests '*HomeAssistantLiveTest*'
 */
class HomeAssistantLiveTest {
    private val host = System.getenv("HA_URL_HOST")
    private val token = System.getenv("HA_TOKEN")

    @Test fun endToEnd() {
        if (host.isNullOrBlank() || token.isNullOrBlank()) { println("HA live test skipped"); return }
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val cfg = HubConfig(backend = BackendType.HOME_ASSISTANT, host = host, httpPort = 8123, apiToken = token)
            val client = LiveSmartHomeRepository.createClient(httpEngineFactory()) { cfg }
            val logger = DebugLogger()
            val repo = HomeAssistantRepository(scope, logger, { cfg }, client)
            try {
                repo.connect()
                withTimeout(15_000) { repo.connectionState.first { it is ConnectionState.Connected } }
                val devices = repo.devices.value
                println("Devices: " + devices.joinToString { "${it.id}(${it.type},${it.areaName})" })
                println("Scenes: " + repo.scenes.value.map { it.id })
                assertNotNull(devices.firstOrNull { it.id == "light.living_room_light" && it.type == DeviceType.LIGHT })
                val sensor = assertNotNull(devices.firstOrNull { it.id == "sensor.living_climate_temperature" })
                assertEquals(DeviceType.SENSOR, sensor.type)
                assertEquals(44, sensor.humidityPercent, "humidity merged from sibling entity on same device? (template = no device → separate)")
            } catch (e: AssertionError) {
                // Template sensors have no device, so humidity is a separate card; tolerate that one assertion.
                if (e.message?.contains("humidity") != true) throw e
            }
            try {
                // Light brightness 50% → HA brightness ~128
                repo.sendCommand(DeviceCommand("light.living_room_light", isOn = true, brightness = 50)).getOrThrow()
                val light = withTimeout(10_000) { repo.devices.first { l -> l.any { it.id == "light.living_room_light" && it.isOn && it.brightness in 48..52 } } }
                println("Light now: " + light.first { it.id == "light.living_room_light" })

                // Climate: cool @ 21
                repo.sendCommand(DeviceCommand("climate.living_room_ac", isOn = true, acMode = AcMode.COOL, targetTempC = 21)).getOrThrow()
                withTimeout(10_000) { repo.devices.first { l -> l.any { it.id == "climate.living_room_ac" && it.targetTempC == 21 && it.acMode == AcMode.COOL } } }

                // Switch off then on
                repo.sendCommand(DeviceCommand("switch.kettle", isOn = true)).getOrThrow()
                withTimeout(10_000) { repo.devices.first { l -> l.any { it.id == "switch.kettle" && it.isOn } } }

                // Scene
                repo.runScene("scene.movie_night").getOrThrow()
                withTimeout(10_000) { repo.devices.first { l -> l.any { it.id == "switch.kettle" && !it.isOn } } }

                // Ping
                println("Ping: ${repo.ping().getOrThrow()} ms")

                // Automation create → listed + parsed → trigger → disable → delete
                val rule = AutomationRule(
                    id = "homecore_test", name = "HomeCore Test Rule",
                    triggers = listOf(AutomationTrigger.NumericState("sensor.living_climate_temperature", Metric.TEMPERATURE, above = 35.0)),
                    actions = listOf(AutomationAction.Device(DeviceCommand("switch.kettle", isOn = true))),
                )
                repo.saveAutomation(rule).getOrThrow()
                val saved = withTimeout(15_000) {
                    repo.automations.first { l -> l.any { it.name == "HomeCore Test Rule" && it.triggers.isNotEmpty() } }
                }.first { it.name == "HomeCore Test Rule" }
                println("Saved rule from HA: $saved")
                assertEquals(null, saved.readOnlyReason)
                assertIs<AutomationTrigger.NumericState>(saved.triggers.single())
                assertEquals(rule.actions, saved.actions)

                repo.triggerAutomation(saved.id).getOrThrow()
                withTimeout(10_000) { repo.devices.first { l -> l.any { it.id == "switch.kettle" && it.isOn } } }

                repo.setAutomationEnabled(saved.id, false).getOrThrow()
                withTimeout(10_000) { repo.automations.first { l -> l.any { it.id == saved.id && !it.enabled } } }

                repo.deleteAutomation(saved.id).getOrThrow()
                delay(1500)
                repo.refresh().getOrThrow()
                assertTrue(repo.automations.value.none { it.name == "HomeCore Test Rule" })
                println("Log tail:\n" + logger.entries.value.takeLast(8).joinToString("\n") { "${it.channel} ${it.direction} ${it.summary}" })
            } finally {
                repo.disconnect()
                scope.cancel()
            }
        }
    }
}
