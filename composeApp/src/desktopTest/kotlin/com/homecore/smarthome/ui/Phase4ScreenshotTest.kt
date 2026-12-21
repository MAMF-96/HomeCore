package com.homecore.smarthome.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.homecore.smarthome.dashboard.DashboardStore
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.hub.LocalHubApi
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import com.homecore.smarthome.ui.components.AmbientBackground
import com.homecore.smarthome.ui.strings.ArP4
import com.homecore.smarthome.ui.strings.ArStrings
import com.homecore.smarthome.ui.strings.EnP4
import com.homecore.smarthome.ui.strings.EnStrings
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.system.MapMarker
import com.homecore.smarthome.ui.system.MapView
import com.homecore.smarthome.ui.system.SystemNav
import com.homecore.smarthome.ui.system.SystemScreen
import com.homecore.smarthome.ui.system.SystemSection
import com.homecore.smarthome.ui.theme.HomeCoreTheme
import com.homecore.smarthome.ui.theme.LocalGlass
import com.homecore.smarthome.ui.theme.glassStyle
import com.homecore.smarthome.yaml.Yaml
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp

/** A hub that answers the Phase 4 commands with canned data, so the screens can be drawn without a server. */
private class CannedServerHub(local: LocalHubApi, private val replies: Map<String, String>) : HubApi by local {
    override val kind: String = "server"
    override suspend fun isAdmin(): Boolean = true
    override suspend fun command(type: String, body: JsonObject): JsonElement = replies[type]?.let { Json.parseToJsonElement(it) } ?: JsonNull
}

/**
 * Renders the Phase 4 screens to PNGs (only when `PHASE4_SCREENSHOT_DIR` is set), and checks that both languages carry the
 * same strings: `PHASE4_SCREENSHOT_DIR=... ./gradlew :composeApp:desktopTest --tests '*Phase4ScreenshotTest*'`.
 */
@OptIn(ExperimentalTestApi::class)
class Phase4ScreenshotTest {
    private val dir = System.getenv("PHASE4_SCREENSHOT_DIR")?.let(::File)

    @Test
    fun bothLanguagesHaveTheSameStrings() {
        assertEquals(EnP4.keys, ArP4.keys)
        assertTrue(EnP4.keys.all { EnP4[it].isNotBlank() && ArP4[it].isNotBlank() })
    }

    private fun entities(): EntityRuntime {
        val rt = EntityRuntime()
        fun set(id: String, state: String, attrs: String) = rt.states.set(id, state, Yaml.parse(attrs) as JsonObject)
        set("zone.home", "0", "friendly_name: Home\nlatitude: 30.0444\nlongitude: 31.2357\nradius: 150")
        set("zone.work", "0", "friendly_name: Work\nlatitude: 30.0561\nlongitude: 31.2394\nradius: 200")
        set("person.alice", "home", "friendly_name: Alice\nlatitude: 30.0446\nlongitude: 31.2359")
        set("person.omar", "not_home", "friendly_name: Omar\nlatitude: 30.0575\nlongitude: 31.2400")
        set("light.lamp", "on", "friendly_name: Living lamp")
        set("persistent_notification.n1", "notifying", "title: Backup done\nmessage: The nightly backup finished.\ncreated_at: '2026-03-01T02:00:00Z'")
        return rt
    }

    private val replies = mapOf(
        "backup/list" to """{"backups":[
            {"slug":"homecore-20260301-020000-scheduled.hcbackup.enc","kind":"scheduled","size_bytes":4821331,"created_at":"2026-03-01T02:00:00Z","encrypted":true},
            {"slug":"homecore-20260228-181200-manual.hcbackup","kind":"manual","size_bytes":4790122,"created_at":"2026-02-28T18:12:00Z","encrypted":false}],
            "schedule":{"enabled":true,"interval_hours":24,"retention":7,"encrypt":true,"last_run":"2026-03-01T02:00:00Z","has_password":true},"restore_pending":false,"can_restart":true}""",
        "logbook/get_events" to """[
            {"when":1772330400.0,"entity_id":"light.lamp","name":"Living lamp","domain":"light","state":"on"},
            {"when":1772330100.0,"entity_id":"automation.evening","name":"Evening lights","domain":"automation","message":"triggered"},
            {"when":1772329800.0,"entity_id":"lock.front","name":"Front lock","domain":"lock","state":"locked"},
            {"when":1772329200.0,"entity_id":"person.omar","name":"Omar","domain":"person","state":"not_home"},
            {"when":1772328600.0,"entity_id":"switch.coffee","name":"Coffee machine","domain":"switch","state":"off"}]""",
        "energy/get_prefs" to """{"grid":[{"import_stat":"sensor.grid_energy","export_stat":"sensor.grid_export","import_tariff":{"flat":0.3},"export_tariff":{"flat":0.05}}],"solar":["sensor.pv_energy"],"devices":[{"stat":"sensor.ac_energy","name":"Air conditioner"},{"stat":"sensor.washer_energy","name":"Washer"}],"currency":"EUR"}""",
        "energy/get_data" to """{"grid_import":8.4,"grid_export":2.1,"solar":11.6,"battery_in":0,"battery_out":0,"consumption":17.9,"solar_self_consumed":9.5,"self_sufficiency":0.53,"cost":2.52,"compensation":0.1,"net_cost":2.42,"currency":"EUR",
            "devices":[{"stat":"sensor.ac_energy","name":"Air conditioner","kwh":6.4,"share":0.36},{"stat":"sensor.washer_energy","name":"Washer","kwh":1.8,"share":0.1}],"untracked":9.7,
            "series":[""" + (0 until 24).joinToString(",") { h -> """{"start":${1772236800000L + h * 3600_000L},"grid_import":${(h % 5) * 0.4},"grid_export":0,"solar":${if (h in 8..16) 1.6 else 0.0},"consumption":${0.4 + (h % 7) * 0.15 + if (h in 18..22) 1.1 else 0.0}}""" } + """]}""",
        "recorder/list_statistic_ids" to """[]""",
        "config/area_registry/list" to """[{"area_id":"living","name":"Living room","floor_id":"ground"},{"area_id":"kitchen","name":"Kitchen","floor_id":"ground"},{"area_id":"bedroom","name":"Bedroom","floor_id":"first"}]""",
        "config/floor_registry/list" to """[{"floor_id":"ground","name":"Ground floor","level":0},{"floor_id":"first","name":"First floor","level":1}]""",
        "config/label_registry/list" to """[{"label_id":"energy","name":"Energy"},{"label_id":"security","name":"Security"}]""",
        "config/device_registry/list" to """[{"id":"d1","name":"Hue bridge","manufacturer":"Signify","model":"BSB002","area_id":"living","labels":[]}]""",
        "config/entity_registry/list" to """[
            {"entity_id":"light.lamp","name":"Living lamp","area_id":"living","labels":["energy"],"platform":"hue"},
            {"entity_id":"light.kitchen","original_name":"Kitchen light","area_id":"kitchen","labels":[],"platform":"hue"},
            {"entity_id":"sensor.pv_energy","original_name":"PV energy","labels":["energy"],"hidden_by":"user","platform":"mqtt"},
            {"entity_id":"switch.coffee","original_name":"Coffee machine","area_id":"kitchen","labels":[],"platform":"shelly"},
            {"entity_id":"lock.front","name":"Front lock","area_id":"living","labels":["security"],"platform":"zwave"}]""",
        "system_health/info" to """{"homecore":{"version":"0.4.0","uptime_seconds":273600,"time_zone":"Africa/Cairo","memory_used_mb":182,"memory_max_mb":512},"entities":{"states":214,"registered":231,"devices":38},"recorder":{"enabled":true,"db_bytes":18350080},
            "integrations":[{"id":"hue","name":"Hue bridge","kind":"HUE","devices":12,"health":"online"},{"id":"mqtt","name":"Mosquitto","kind":"MQTT","devices":21,"health":"online"},{"id":"cam","name":"Garden camera","kind":"ONVIF","devices":1,"health":"failed"}],
            "backup":{"available":true,"count":2,"last_at":"2026-03-01T02:00:00Z"},"sessions":3}""",
        "repairs/list" to """[{"issue_id":"integration_failed:cam","severity":"error","translation_key":"integration_failed","subject":"Garden camera","detail":"Connection refused","ignored":false}]""",
        "update/info" to """{"enabled":false,"installed_version":"0.4.0","repo":"mamf-96/homecore","update_available":false}""",
    )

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
        ImageIO.write(img, "png", File(dir, "phase4_$name.png"))
    }

    private fun screen(name: String, section: SystemSection, arabic: Boolean = false, height: Int = 1000) {
        val out = dir ?: return
        out.mkdirs()
        val rt = entities()
        val hub = CannedServerHub(LocalHubApi(rt, null, DashboardStore(InMemoryKeyValueStore())), replies)
        runDesktopComposeUiTest(1360, height) {
            SystemNav.requested.value = section
            setContent { Frame(arabic) { SystemScreen(hub, rt.states.states.value, expanded = true, container = null) {} } }
            shot(name)
        }
    }

    @Test fun backups() = screen("backups", SystemSection.BACKUPS)
    @Test fun backupsArabic() = screen("backups_ar", SystemSection.BACKUPS, arabic = true)
    @Test fun logbook() = screen("logbook", SystemSection.LOGBOOK)
    @Test fun energy() = screen("energy", SystemSection.ENERGY, height = 1100)
    @Test fun registry() = screen("registry", SystemSection.REGISTRY)
    @Test fun overview() = screen("overview", SystemSection.OVERVIEW, height = 1000)
    @Test fun notifications() = screen("notifications", SystemSection.NOTIFICATIONS)
    @Test fun remote() = screen("remote", SystemSection.REMOTE)

    @Test
    fun mapCard() {
        val out = dir ?: return
        out.mkdirs()
        val markers = listOf(
            MapMarker("zone.home", "Home", 30.0444, 31.2357, MapMarker.Kind.HOME, 150.0),
            MapMarker("zone.work", "Work", 30.0561, 31.2394, MapMarker.Kind.ZONE, 200.0),
            MapMarker("person.alice", "Alice", 30.0446, 31.2359, MapMarker.Kind.PERSON),
            MapMarker("person.omar", "Omar", 30.0575, 31.2400, MapMarker.Kind.PERSON),
        )
        runDesktopComposeUiTest(900, 460) {
            setContent { Frame(false) { androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.padding(16.dp)) { MapView(markers, null, height = 400.dp, previewAllowed = true) } } }
            shot("map")
        }
    }
}
