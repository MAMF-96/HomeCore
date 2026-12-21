package com.homecore.smarthome.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.automation.AutomationSystem
import com.homecore.smarthome.dashboard.DashboardStore
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.ServiceHandler
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.hub.LocalHubApi
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import com.homecore.smarthome.ui.assist.AssistPanel
import com.homecore.smarthome.ui.assist.AssistSession
import com.homecore.smarthome.ui.components.AmbientBackground
import com.homecore.smarthome.ui.dashboard.LocalEntities
import com.homecore.smarthome.ui.dashboard.LovelaceCard
import com.homecore.smarthome.ui.strings.ArP5
import com.homecore.smarthome.ui.strings.ArStrings
import com.homecore.smarthome.ui.strings.EnP5
import com.homecore.smarthome.ui.strings.EnStrings
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.system.SystemNav
import com.homecore.smarthome.ui.system.SystemScreen
import com.homecore.smarthome.ui.system.SystemSection
import com.homecore.smarthome.ui.theme.HomeCoreTheme
import com.homecore.smarthome.ui.theme.LocalGlass
import com.homecore.smarthome.ui.theme.glassStyle
import com.homecore.smarthome.yaml.Yaml
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A hub answering the Phase 5 admin commands with canned data. */
private class CannedPhase5Hub(private val local: LocalHubApi, private val replies: Map<String, String>) : HubApi by local {
    override val kind: String = "server"
    override suspend fun isAdmin(): Boolean = true
    override suspend fun command(type: String, body: JsonObject): JsonElement =
        replies[type]?.let { Json.parseToJsonElement(it) } ?: runCatching { local.command(type, body) }.getOrDefault(JsonNull)
}

/**
 * Renders the Phase 5 UI to PNGs when `PHASE5_SCREENSHOT_DIR` is set (Assist in English and Arabic, the alarm panel,
 * the new tiles, the plugin store and suggestions), and checks that both languages carry the same strings.
 */
@OptIn(ExperimentalTestApi::class)
class Phase5ScreenshotTest {
    private val dir = System.getenv("PHASE5_SCREENSHOT_DIR")?.let(::File)

    @Test
    fun bothLanguagesHaveTheSameStrings() {
        assertEquals(EnP5.keys, ArP5.keys)
        assertTrue(EnP5.keys.all { EnP5[it].isNotBlank() && ArP5[it].isNotBlank() })
    }

    /** A home with a real automation system (Assist, virtual domains), so the Assist answers are the agent's own. */
    private fun home(): Pair<EntityRuntime, AutomationSystem> {
        val rt = EntityRuntime()
        fun set(id: String, state: String, attrs: String) = rt.states.set(id, state, Yaml.parse(attrs) as JsonObject)
        set("light.kitchen", "off", "friendly_name: Kitchen light\nfriendly_name_ar: نور المطبخ")
        set("light.living_room", "on", "friendly_name: Living room light\nfriendly_name_ar: نور الصالة")
        set("light.hall", "off", "friendly_name: Hall light\nfriendly_name_ar: نور الممر")
        set("binary_sensor.front_door", "off", "friendly_name: Front door\nfriendly_name_ar: الباب الأمامي\ndevice_class: door")
        set("sensor.living_temperature", "23.5", "friendly_name: Living room temperature\nunit_of_measurement: °C\ndevice_class: temperature")
        for (s in listOf("turn_on", "turn_off", "toggle")) rt.services.register("light", s, ServiceHandler { call ->
            call.entityIds.forEach { id -> rt.states.set(id, if (s == "turn_on") "on" else "off", rt.states.get(id)?.attributes ?: JsonObject(emptyMap())) }
        })
        val sys = AutomationSystem(rt, InMemoryKeyValueStore())
        runBlocking { sys.start(CoroutineScope(SupervisorJob() + Dispatchers.Default)) }
        val d = sys.domains
        fun create(yaml: String) = d.create(Yaml.parse(yaml) as JsonObject)
        create("domain: alarm_control_panel\nname: House alarm\ncode: '1234'")
        create("domain: cover\nname: Garage door\nname_ar: باب المرآب\ndevice_class: garage")
        create("domain: cover\nname: Living blinds\nsupports_tilt: true")
        create("domain: fan\nname: Ceiling fan\nspeed_count: 4")
        create("domain: vacuum\nname: Robot vacuum")
        create("domain: select\nname: Heating mode\noptions: [eco, comfort, boost]")
        create("domain: number\nname: Aquarium light\nmin: 0\nmax: 100\nstep: 5")
        create("domain: humidifier\nname: Bedroom humidifier")
        create("domain: water_heater\nname: Boiler")
        create("domain: valve\nname: Water main")
        create("domain: lawn_mower\nname: Mower")
        create("domain: update\nname: Hub firmware\ninstalled_version: '1.4.0'\nlatest_version: '1.5.0'")
        create("domain: siren\nname: Siren")
        create("domain: button\nname: Doorbell chime")
        return rt to sys
    }

    @Composable
    private fun Frame(arabic: Boolean, content: @Composable () -> Unit) {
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
        Thread.sleep(300)
        waitForIdle()
        val roots = onAllNodes(isRoot()).fetchSemanticsNodes()
        val img = onAllNodes(isRoot())[roots.size - 1].captureToImage().toAwtImage()
        ImageIO.write(img, "png", File(dir, "phase5_$name.png"))
    }

    private fun assist(name: String, arabic: Boolean, phrases: List<String>) {
        val out = dir ?: return
        out.mkdirs()
        val (rt, sys) = home()
        val session = AssistSession(LocalHubApi(rt, sys, DashboardStore(InMemoryKeyValueStore())))
        runBlocking { phrases.forEach { session.send(it) } }
        runDesktopComposeUiTest(760, 900) {
            setContent { Frame(arabic) { Box(Modifier.padding(24.dp)) { AssistPanel(session, voice = null, onOpenDraft = {}) } } }
            shot(name)
        }
    }

    @Test fun assistEnglish() = assist("assist", false, listOf(
        "turn on the kitchen light", "what is the living room temperature", "add milk to my shopping list",
        "when the front door opens after sunset turn on the hall light", "open the garage door",
    ))

    @Test fun assistArabic() = assist("assist_ar", true, listOf(
        "شغل نور المطبخ", "أضف خبز إلى قائمة التسوق", "عندما يفتح الباب الأمامي بعد الغروب شغل نور الممر", "افتح باب المرآب",
    ))

    private fun cards(name: String, arabic: Boolean, width: Int, height: Int, cards: List<String>, columns: Int) {
        val out = dir ?: return
        out.mkdirs()
        val (rt, _) = home()
        val parsed = cards.map { Yaml.parse(it) as JsonObject }
        runDesktopComposeUiTest(width, height) {
            setContent {
                Frame(arabic) {
                    CompositionLocalProvider(LocalEntities provides mutableStateOf(rt.states.states.value)) {
                        Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            parsed.chunked((parsed.size + columns - 1) / columns).forEach { col ->
                                Column(Modifier.width(((width - 40 - 14 * (columns - 1)) / columns).dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    col.forEach { LovelaceCard(it, Modifier.fillMaxWidth()) }
                                }
                            }
                        }
                    }
                }
            }
            shot(name)
        }
    }

    @Test fun alarmPanel() = cards("alarm_panel", false, 820, 760, listOf(
        "type: alarm-panel\nentity: alarm_control_panel.house_alarm",
        "type: alarm-panel\nentity: alarm_control_panel.house_alarm\nname: لوحة الإنذار\nstates: [armed_home, armed_away, armed_night]",
    ), 2)

    @Test fun alarmPanelArabic() = cards("alarm_panel_ar", true, 440, 760, listOf("type: alarm-panel\nentity: alarm_control_panel.house_alarm"), 1)

    @Test fun tiles() = cards("tiles", false, 1240, 900, listOf(
        "cover.garage_door", "cover.living_blinds", "fan.ceiling_fan", "vacuum.robot_vacuum", "select.heating_mode", "number.aquarium_light",
        "humidifier.bedroom_humidifier", "water_heater.boiler", "valve.water_main", "lawn_mower.mower", "update.hub_firmware", "siren.siren", "button.doorbell_chime",
    ).map { "type: tile\nentity: $it\nfeatures: auto" }, 3)

    @Test fun tilesArabic() = cards("tiles_ar", true, 840, 760, listOf(
        "cover.living_blinds", "fan.ceiling_fan", "vacuum.robot_vacuum", "select.heating_mode", "water_heater.boiler", "update.hub_firmware",
    ).map { "type: tile\nentity: $it\nfeatures: auto" }, 2)

    private val replies = mapOf(
        "homecore/plugins/list" to """{"command_line_allowed":false,"plugins":[
            {"id":"kitchen_pack","name":"Kitchen pack","name_ar":"حزمة المطبخ","version":"1.0.0","latest_version":"1.1.0","author":"HomeCore Labs","description":"Coffee dashboard, a motion-light blueprint and Assist sentences.","description_ar":"لوحة للقهوة ومخطط إضاءة بالحركة وجمل للمساعد.","enabled":true,"signed_by":"homecore-labs","installed_at":"2026-12-01T10:00:00Z","permissions":["blueprints","dashboards","cards","sentences"]},
            {"id":"weather_poll","name":"Weather station","version":"0.3.2","author":"Local","description":"Polls the garden weather station over HTTPS.","enabled":false,"signed_by":null,"installed_at":"2026-12-10T09:00:00Z","permissions":["template_entities","rest:weather.example.org"]}]}""",
        "homecore/plugins/catalog/get" to """{"url":"https://plugins.example.org/index.json","plugins":[
            {"id":"kitchen_pack","name":"Kitchen pack","version":"1.1.0","author":"HomeCore Labs","description":"Coffee dashboard and blueprint"},
            {"id":"energy_cards","name":"Energy cards","name_ar":"بطاقات الطاقة","version":"2.0.0","author":"HomeCore Labs","description":"Ready-made energy dashboard","description_ar":"لوحة طاقة جاهزة"}]}""",
        "homecore/plugins/keys/list" to """{"keys":[{"name":"homecore-labs","fingerprint":"3fa1c0de9b2e4471"}]}""",
        "homecore/suggestions/list" to """{"recorder":true,"suggestions":[
            {"id":"routine_sun:light.porch:on","kind":"routine_sun","entity_id":"light.porch","title":"Turn on Porch light at sunset","title_ar":"شغّل نور الشرفة عند الغروب","detail":"On 9 of the last 14 days Porch light was turned on within 20 minutes after sunset.","detail_ar":"في 9 من آخر 14 يوماً شُغّل نور الشرفة خلال 20 دقيقة بعد الغروب.","confidence":0.82,"automation":{"alias":"Porch light at sunset","triggers":[{"trigger":"sun","event":"sunset","offset":"00:10:00"}],"actions":[{"action":"light.turn_on","target":{"entity_id":"light.porch"}}]}},
            {"id":"presence_leave:switch.coffee","kind":"presence_leave","entity_id":"switch.coffee","title":"Turn off Coffee machine when everyone leaves","title_ar":"أطفئ آلة القهوة عند مغادرة الجميع","detail":"Coffee machine was switched off soon after the last person left on 5 days.","detail_ar":"أُطفئت آلة القهوة بعد مغادرة آخر شخص بقليل في 5 أيام.","confidence":0.71,"automation":{"alias":"Coffee off when away","triggers":[{"trigger":"state","entity_id":"zone.home","to":"0"}],"actions":[{"action":"switch.turn_off","target":{"entity_id":"switch.coffee"}}]}},
            {"id":"energy_left_on:light.garage","kind":"energy_left_on","entity_id":"light.garage","title":"Garage light is often left on overnight","title_ar":"نور المرآب يُترك مضاءً ليلاً غالباً","detail":"It was on at 3 am on 4 nights. Turn it off at midnight?","detail_ar":"كان مضاءً الساعة 3 فجراً في 4 ليالٍ. إطفاؤه عند منتصف الليل؟","confidence":0.64,"automation":{"alias":"Garage light off at night","triggers":[{"trigger":"time","at":"00:00:00"}],"actions":[{"action":"light.turn_off","target":{"entity_id":"light.garage"}}]}}]}""",
    )

    private fun section(name: String, section: SystemSection, arabic: Boolean, height: Int = 1000) {
        val out = dir ?: return
        out.mkdirs()
        val (rt, sys) = home()
        val hub = CannedPhase5Hub(LocalHubApi(rt, sys, DashboardStore(InMemoryKeyValueStore())), replies)
        runDesktopComposeUiTest(1360, height) {
            SystemNav.requested.value = section
            setContent { Frame(arabic) { SystemScreen(hub, rt.states.states.value, expanded = true, container = null) {} } }
            shot(name)
        }
    }

    @Test fun pluginStore() = section("plugin_store", SystemSection.PLUGINS, false, 1300)
    @Test fun pluginStoreArabic() = section("plugin_store_ar", SystemSection.PLUGINS, true, 1300)
    @Test fun suggestions() = section("suggestions", SystemSection.SUGGESTIONS, false)
    @Test fun suggestionsArabic() = section("suggestions_ar", SystemSection.SUGGESTIONS, true)
    @Test fun assistSettings() = section("assist_settings", SystemSection.ASSIST, false, 1100)
}
