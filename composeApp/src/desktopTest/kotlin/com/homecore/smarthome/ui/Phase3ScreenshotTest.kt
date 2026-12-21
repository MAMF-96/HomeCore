package com.homecore.smarthome.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.homecore.smarthome.automation.AutomationSystem
import com.homecore.smarthome.dashboard.DashboardStore
import com.homecore.smarthome.dashboard.Lovelace
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.hub.LocalHubApi
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import com.homecore.smarthome.ui.automation.AutomationsModel
import com.homecore.smarthome.ui.automation.AutomationsScreen
import com.homecore.smarthome.ui.components.AmbientBackground
import com.homecore.smarthome.ui.dashboard.DashboardModel
import com.homecore.smarthome.ui.dashboard.DashboardScreen
import com.homecore.smarthome.ui.devtools.DevToolsScreen
import com.homecore.smarthome.ui.strings.ArStrings
import com.homecore.smarthome.ui.strings.EnStrings
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.theme.HomeCoreTheme
import com.homecore.smarthome.ui.theme.LocalGlass
import com.homecore.smarthome.ui.theme.glassStyle
import com.homecore.smarthome.yaml.Yaml
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * Renders the Phase 3 screens to PNGs (only when `PHASE3_SCREENSHOT_DIR` is set):
 * `./gradlew :composeApp:desktopTest --tests '*Phase3ScreenshotTest*'`.
 */
@OptIn(ExperimentalTestApi::class)
class Phase3ScreenshotTest {
    private val dir = System.getenv("PHASE3_SCREENSHOT_DIR")?.let(::File)

    private fun demo(): Pair<EntityRuntime, AutomationSystem> {
        val rt = EntityRuntime()
        fun set(id: String, state: String, attrs: String) = rt.states.set(id, state, Yaml.parse(attrs) as JsonObject)
        set("light.living_room", "on", "friendly_name: Living room\nbrightness: 180")
        set("light.kitchen", "off", "friendly_name: Kitchen")
        set("switch.coffee", "on", "friendly_name: Coffee machine")
        set("sensor.living_temperature", "22.4", "friendly_name: Temperature\nunit_of_measurement: °C\ndevice_class: temperature")
        set("sensor.humidity", "48", "friendly_name: Humidity\nunit_of_measurement: '%'\ndevice_class: humidity")
        set("sensor.power", "412", "friendly_name: House power\nunit_of_measurement: W\ndevice_class: power")
        set("climate.hall", "heat", "friendly_name: Hall thermostat\ntemperature: 21.5\ncurrent_temperature: 20.8")
        set("media_player.tv", "playing", "friendly_name: TV\nmedia_title: Night Sky\nmedia_artist: Documentary")
        set("weather.home", "partlycloudy", "friendly_name: Home\ntemperature: 18\nhumidity: 60\nwind_speed: 12\nwind_speed_unit: km/h")
        set("camera.front_door", "idle", "friendly_name: Front door")
        set("lock.front", "locked", "friendly_name: Front lock")
        set("binary_sensor.hall_motion", "off", "friendly_name: Hall motion\ndevice_class: motion")
        val sys = AutomationSystem(rt, InMemoryKeyValueStore())
        return rt to sys
    }

    private val dashboardYaml = """
        title: Home
        views:
          - title: Overview
            path: overview
            icon: mdi:home
            cards:
              - type: weather-forecast
                entity: weather.home
              - type: light
                entity: light.living_room
              - type: thermostat
                entity: climate.hall
              - type: tile
                entity: switch.coffee
              - type: tile
                entity: lock.front
              - type: gauge
                entity: sensor.humidity
                severity: {green: 0, yellow: 60, red: 80}
              - type: sensor
                entity: sensor.living_temperature
              - type: media-control
                entity: media_player.tv
              - type: entities
                title: Lights
                entities: [light.living_room, light.kitchen, switch.coffee]
              - type: glance
                title: At a glance
                entities: [binary_sensor.hall_motion, lock.front, sensor.power, sensor.humidity]
              - type: markdown
                content: "## Good evening\n**{{ states('sensor.living_temperature') }} °C** inside, lights on: {{ states.light | selectattr('state','eq','on') | list | count }}"
              - type: picture-entity
                entity: camera.front_door
          - title: Energy
            path: energy
            icon: mdi:flash
            cards:
              - type: history-graph
                entities: [sensor.power]
    """.trimIndent()

    @Composable
    private fun Frame(arabic: Boolean = false, content: @Composable () -> Unit) {
        HomeCoreTheme(dark = true, arabic = arabic) {
            CompositionLocalProvider(
                LocalStrings provides if (arabic) ArStrings else EnStrings,
                LocalGlass provides glassStyle(true),
                LocalLayoutDirection provides if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
                androidx.compose.material3.LocalContentColor provides androidx.compose.material3.MaterialTheme.colorScheme.onBackground,
            ) { AmbientBackground { content() } }
        }
    }

    private fun ComposeUiTest.shot(name: String) {
        waitForIdle()
        val roots = onAllNodes(isRoot()).fetchSemanticsNodes()
        val img = onAllNodes(isRoot())[roots.size - 1].captureToImage().toAwtImage()
        ImageIO.write(img, "png", File(dir, "phase3_$name.png"))
    }

    private fun dashboard(name: String, arabic: Boolean, steps: ComposeUiTest.() -> Unit) {
        val out = dir ?: return
        out.mkdirs()
        val (rt, _) = demo()
        val store = DashboardStore(InMemoryKeyValueStore())
        store.saveConfig(null, Lovelace.fromYaml(dashboardYaml).config)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = DashboardModel(MutableStateFlow<HubApi>(LocalHubApi(rt, null, store)), scope)
        runDesktopComposeUiTest(1360, 900) {
            setContent { Frame(arabic) { DashboardScreen(model, expanded = true) } }
            Thread.sleep(400)
            steps()
            shot(name)
        }
        scope.cancel()
    }

    @Test fun dashboardView() = dashboard("dashboard", false) {}
    @Test fun dashboardViewArabic() = dashboard("dashboard_ar", true) {}
    @Test fun editMode() = dashboard("edit_mode", false) { onNodeWithTag("dashboard-edit").performClick() }
    @Test fun cardPicker() = dashboard("card_picker", false) {
        onNodeWithTag("dashboard-edit").performClick()
        onNodeWithTag("add-card").performClick()
    }
    @Test fun cardEditor() = dashboard("card_editor", false) {
        onNodeWithTag("dashboard-edit").performClick()
        waitForIdle()
        onAllNodesWithTag("edit-2")[0].performClick()
    }

    @Test fun automationEditor() {
        val out = dir ?: return
        out.mkdirs()
        val (rt, sys) = demo()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        runBlocking { sys.start(scope) }
        val api = LocalHubApi(rt, sys, DashboardStore(InMemoryKeyValueStore()))
        runBlocking {
            api.saveConfig("automation", "evening", Yaml.parse("""
                alias: Evening lights
                description: Turn on the living room at sunset when someone moves
                triggers:
                  - trigger: sun
                    event: sunset
                    offset: "-00:15:00"
                  - trigger: state
                    entity_id: binary_sensor.hall_motion
                    to: "on"
                conditions:
                  - condition: state
                    entity_id: lock.front
                    state: locked
                actions:
                  - action: light.turn_on
                    target: {entity_id: light.living_room}
                    data: {brightness: 200}
                  - choose:
                      - conditions:
                          - condition: numeric_state
                            entity_id: sensor.living_temperature
                            below: 20
                        sequence:
                          - action: climate.set_temperature
                            target: {entity_id: climate.hall}
                            data: {temperature: 22}
                    default:
                      - delay: "00:05:00"
                  - repeat:
                      count: 2
                      sequence:
                        - action: switch.toggle
                          target: {entity_id: switch.coffee}
                mode: single
            """.trimIndent()) as JsonObject)
        }
        val model = AutomationsModel(MutableStateFlow<HubApi>(api), scope)
        runDesktopComposeUiTest(1360, 1300) {
            setContent { Frame { AutomationsScreen(model, rt.states.states.value, expanded = true) } }
            shot("automations")
            model.open(model.items.value.first())
            waitForIdle()
            shot("automation_editor")
        }
        runBlocking { sys.stop() }
        scope.cancel()
    }

    @Test fun devTools() {
        val out = dir ?: return
        out.mkdirs()
        val (rt, _) = demo()
        val api = LocalHubApi(rt, null, DashboardStore(InMemoryKeyValueStore()))
        runDesktopComposeUiTest(1360, 900) {
            setContent { Frame { DevToolsScreen(api, rt.states.states.value, expanded = true) } }
            shot("devtools")
        }
    }
}
