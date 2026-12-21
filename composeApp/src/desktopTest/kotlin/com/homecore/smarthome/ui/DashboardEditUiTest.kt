package com.homecore.smarthome.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.geometry.Offset
import com.homecore.smarthome.dashboard.DashboardStore
import com.homecore.smarthome.dashboard.LovelaceConfig
import com.homecore.smarthome.dashboard.LovelaceView
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.hub.LocalHubApi
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import com.homecore.smarthome.ui.dashboard.DashboardModel
import com.homecore.smarthome.ui.dashboard.DashboardScreen
import com.homecore.smarthome.ui.strings.EnStrings
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.theme.HomeCoreTheme
import com.homecore.smarthome.ui.theme.LocalGlass
import com.homecore.smarthome.ui.theme.glassStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Desktop Compose UI tests of the dashboard edit mode: add a card from the picker, move, undo, drag, save. */
@OptIn(ExperimentalTestApi::class)
class DashboardEditUiTest {
    private fun tile(entity: String) = JsonObject(mapOf("type" to JsonPrimitive("tile"), "entity" to JsonPrimitive(entity)))

    private fun setup(): Triple<DashboardModel, DashboardStore, CoroutineScope> {
        val rt = EntityRuntime()
        rt.states.set("light.kitchen", "on", JsonObject(mapOf("friendly_name" to JsonPrimitive("Kitchen"))))
        rt.states.set("sensor.temp", "21.5", JsonObject(mapOf("friendly_name" to JsonPrimitive("Temperature"), "unit_of_measurement" to JsonPrimitive("°C"))))
        val store = DashboardStore(InMemoryKeyValueStore())
        store.saveConfig(null, LovelaceConfig("Test", listOf(LovelaceView("Home", "home", cards = listOf(tile("light.kitchen"), tile("sensor.temp"))))))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = DashboardModel(MutableStateFlow<HubApi>(LocalHubApi(rt, null, store)), scope)
        return Triple(model, store, scope)
    }

    private fun types(model: DashboardModel) = model.editor.value!!.doc.views[0].cards.map { it.config["type"].toString().trim('"') + ":" + (it.config["entity"]?.toString()?.trim('"') ?: "") }

    @Test
    fun editModeAddMoveUndoSave() = runComposeUiTest {
        val (model, store, scope) = setup()
        setContent {
            HomeCoreTheme(dark = true) {
                CompositionLocalProvider(LocalStrings provides EnStrings, LocalGlass provides glassStyle(true)) {
                    DashboardScreen(model, expanded = true)
                }
            }
        }
        onNodeWithTag("dashboard-edit").performClick()
        waitForIdle()
        assertNotNull(model.editor.value)

        // Add a markdown card from the picker.
        onNodeWithTag("add-card").performClick()
        onNodeWithTag("pick-markdown").assertDoesNotExist() // "Other" category, not the first tab
        onNodeWithTag("pick-tile").performClick()
        waitForIdle()
        assertEquals(3, types(model).size)
        assertEquals("tile", types(model)[2].substringBefore(':'))

        // Move the first card one place later, then undo.
        val first = model.editor.value!!.doc.views[0].cards[0].key
        onNodeWithTag("move-down-$first").performClick()
        waitForIdle()
        assertEquals("tile:sensor.temp", types(model)[0])
        onNodeWithTag("undo").performClick()
        waitForIdle()
        assertEquals("tile:light.kitchen", types(model)[0])

        // Save and leave edit mode: the store has the new card.
        onNodeWithTag("dashboard-done").performClick()
        waitForIdle()
        assertNull(model.editor.value)
        assertEquals(3, store.config(null)!!.views[0].cards.size)
        scope.cancel()
    }

    @Test
    fun dragHandleReordersCards() = runComposeUiTest {
        val (model, _, scope) = setup()
        setContent {
            HomeCoreTheme(dark = true) {
                CompositionLocalProvider(LocalStrings provides EnStrings, LocalGlass provides glassStyle(true)) {
                    DashboardScreen(model, expanded = true)
                }
            }
        }
        onNodeWithTag("dashboard-edit").performClick()
        waitForIdle()
        val first = model.editor.value!!.doc.views[0].cards[0].key
        val second = model.editor.value!!.doc.views[0].cards[1].key
        val a = onNodeWithTag("card-$first").fetchSemanticsNode().boundsInRoot
        val b = onNodeWithTag("card-$second").fetchSemanticsNode().boundsInRoot
        onNodeWithTag("drag-$first").performMouseInput {
            moveTo(center)
            press()
            moveBy(Offset((b.center.x - a.center.x) / 2, (b.center.y - a.center.y) / 2))
            moveBy(Offset((b.center.x - a.center.x) / 2, (b.center.y - a.center.y) / 2))
            release()
        }
        waitForIdle()
        assertEquals(listOf(second, first), model.editor.value!!.doc.views[0].cards.map { it.key })
        scope.cancel()
    }
}
