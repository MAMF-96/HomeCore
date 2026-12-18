package com.homecore.smarthome

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.repository.LocalHubRepository
import com.homecore.smarthome.storage.SettingsPreferencesStorage
import com.russhwolf.settings.PreferencesSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end against a real Mosquitto broker plus simulated Zigbee2MQTT / Tasmota / Shelly / ESPHome devices.
 * Run with LOCAL_HUB_LIVE=1 (see scripts in the PR description); skipped otherwise.
 */
class LocalHubLiveTest {
    @Test
    fun localHubDrivesRealProtocols() {
        if (System.getenv("LOCAL_HUB_LIVE") != "1") return
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val http = HttpClient(CIO) { expectSuccess = false; install(HttpTimeout) { requestTimeoutMillis = 6_000 } }
            val settings = PreferencesSettings(java.util.prefs.Preferences.userRoot().node("homecore-livetest-${System.nanoTime()}"))
            val hub = LocalHubRepository(scope, DebugLogger(), SettingsPreferencesStorage(settings), http) { println("NOTIFY $it") }
            hub.connect()
            hub.addIntegration(IntegrationConfig("", IntegrationKind.MQTT, "Broker", "127.0.0.1"))
            hub.addIntegration(IntegrationConfig("", IntegrationKind.SHELLY, "Shelly", "127.0.0.1", port = 8081))
            hub.addIntegration(IntegrationConfig("", IntegrationKind.TASMOTA, "Tasmota", "127.0.0.1", port = 8082))
            hub.addIntegration(IntegrationConfig("", IntegrationKind.ESPHOME, "ESPHome", "127.0.0.1", port = 8083))

            suspend fun waitFor(label: String, pred: (List<SmartDevice>) -> Boolean): List<SmartDevice> =
                kotlinx.coroutines.withTimeoutOrNull(15_000) { hub.devices.first { pred(it) } }?.also { println("✓ $label") } ?: run {
                    println("✗ $label"); hub.devices.value.forEach { println("   have ${it.type} '${it.name}' on=${it.isOn} b=${it.brightness} w=${it.powerWatts} online=${it.isOnline}") }
                    hub.integrations.value.forEach { println("   int ${it.config.kind} ${it.health} ${it.deviceCount}") }
                    error("timeout: $label")
                }
            fun List<SmartDevice>.named(n: String) = first { it.name == n }

            val all = waitFor("all 8 devices discovered") { l ->
                listOf("Kitchen Bulb", "Hall Sensor", "Desk Plug Relay", "Fan Socket", "Garage Light", "Porch Dimmer", "Bedside Lamp", "Bedroom Node")
                    .all { n -> l.any { it.name == n } }
            }
            all.forEach { println("  ${it.type} ${it.name} on=${it.isOn} ${it.brightness ?: ""} ${it.temperatureC ?: ""}") }
            assertTrue(hub.integrations.value.all { it.health == IntegrationHealth.Online })
            assertEquals(DeviceType.LIGHT, all.named("Kitchen Bulb").type)
            assertEquals(22.5, all.named("Hall Sensor").temperatureC)
            assertEquals(23.4, all.named("Bedroom Node").temperatureC)
            assertEquals(31.2, all.named("Garage Door sensor").temperatureC)

            // Zigbee2MQTT light: brightness round-trip through the bridge.
            hub.sendCommand(DeviceCommand(all.named("Kitchen Bulb").id, isOn = true, brightness = 50)).getOrThrow()
            waitFor("Z2M bulb 50%") { l -> l.named("Kitchen Bulb").let { it.isOn && it.brightness == 50 } }
            // HA-discovery switch + sibling power sensor.
            hub.sendCommand(DeviceCommand(all.named("Desk Plug Relay").id, isOn = true)).getOrThrow()
            waitFor("HA-discovery plug on, 61.5 W") { l -> l.named("Desk Plug Relay").let { it.isOn && it.powerWatts == 61.5 } }
            // Tasmota native MQTT.
            hub.sendCommand(DeviceCommand(all.named("Fan Socket").id, isOn = true)).getOrThrow()
            waitFor("Tasmota MQTT on") { l -> l.named("Fan Socket").isOn }
            // Shelly Gen2 HTTP RPC.
            hub.sendCommand(DeviceCommand(all.named("Garage Light").id, isOn = true)).getOrThrow()
            waitFor("Shelly on, 12 W") { l -> l.named("Garage Light").let { it.isOn && it.powerWatts == 12.0 } }
            // Tasmota HTTP dimmer.
            hub.sendCommand(DeviceCommand(all.named("Porch Dimmer").id, brightness = 70)).getOrThrow()
            waitFor("Tasmota dimmer 70%") { l -> l.named("Porch Dimmer").let { it.isOn && it.brightness == 70 } }
            // ESPHome SSE light.
            hub.sendCommand(DeviceCommand(all.named("Bedside Lamp").id, isOn = true, brightness = 80)).getOrThrow()
            waitFor("ESPHome lamp 80%") { l -> l.named("Bedside Lamp").let { it.isOn && it.brightness in 79..80 } }

            // Rooms / renames persist across restarts.
            hub.updateDevice(all.named("Kitchen Bulb").id, "Pendant", RoomId.KITCHEN).getOrThrow()
            waitFor("rename + room") { l -> l.any { it.name == "Pendant" && it.room == RoomId.KITCHEN } }

            // Local scenes + automations run without any server.
            val ids = hub.devices.value.associate { it.name to it.id }
            hub.saveScene(SmartScene("s1", "All off", "إطفاء", "away", listOf(
                DeviceCommand(ids.getValue("Pendant"), isOn = false), DeviceCommand(ids.getValue("Garage Light"), isOn = false),
            ))).getOrThrow()
            hub.runScene("s1").getOrThrow()
            waitFor("scene turned 2 devices off") { l -> !l.named("Pendant").isOn && !l.named("Garage Light").isOn }

            hub.saveAutomation(AutomationRule(
                id = "a1", name = "Plug follows fan",
                triggers = listOf(AutomationTrigger.State(ids.getValue("Fan Socket"), on = false)),
                conditions = emptyList(),
                actions = listOf(AutomationAction.Device(DeviceCommand(ids.getValue("Desk Plug Relay"), isOn = false))),
            )).getOrThrow()
            hub.sendCommand(DeviceCommand(ids.getValue("Fan Socket"), isOn = false)).getOrThrow()
            waitFor("automation fired on state change") { l -> !l.named("Desk Plug Relay").isOn }

            // Empty retained discovery config = device removed (exact entity only).
            val cfgTopic = "homeassistant/switch/esp_plug/relay/config"
            val original = ProcessBuilder("mosquitto_sub", "-t", cfgTopic, "-C", "1", "-W", "3").start().inputStream.bufferedReader().readText().trim()
            ProcessBuilder("mosquitto_pub", "-r", "-t", cfgTopic, "-n").start().waitFor()
            waitFor("HA-discovery removal drops the plug") { l -> l.none { it.name == "Desk Plug Relay" } && l.any { it.name == "Fan Socket" } }
            ProcessBuilder("mosquitto_pub", "-r", "-t", cfgTopic, "-m", original).start().waitFor()
            waitFor("re-announce brings it back") { l -> l.any { it.name == "Desk Plug Relay" } }

            println("ping ${hub.ping().getOrThrow()} ms")
            hub.disconnect()

            // Restart from persisted state.
            val hub2 = LocalHubRepository(scope, DebugLogger(), SettingsPreferencesStorage(settings), http) {}
            hub2.connect()
            withTimeout(15_000) { hub2.devices.first { l -> l.any { it.name == "Pendant" && it.room == RoomId.KITCHEN } } }
            assertEquals(4, hub2.integrations.value.size)
            assertEquals(1, hub2.scenes.value.size)
            assertEquals(1, hub2.automations.value.size)
            println("✓ state restored after restart")
            hub2.disconnect()
            scope.cancel()
        }
    }
}
