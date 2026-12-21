package com.homecore.smarthome.ui

import com.homecore.smarthome.hub.AppWorkspace
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import com.homecore.smarthome.ui.automation.AutomationsModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Regressions from the Phase 3 review: new ids never collide, and the app workspace can be stopped and started again. */
class Phase3RegressionTest {
    @Test
    fun newIdsGetASuffixWhenTaken() {
        assertEquals("kitchen_lights", AutomationsModel.uniqueId("kitchen_lights", emptySet()))
        assertEquals("kitchen_lights_2", AutomationsModel.uniqueId("kitchen_lights", setOf("kitchen_lights")))
        assertEquals(
            "kitchen_lights_3",
            AutomationsModel.uniqueId("kitchen_lights", setOf("kitchen_lights", "kitchen_lights_2")),
        )
        // A taken suffix is skipped too, not reused.
        assertEquals("x_3", AutomationsModel.uniqueId("x", setOf("x", "x_2")))
    }

    @Test
    fun workspaceRestartsAfterStop() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val workspace = AppWorkspace(
                scope = scope,
                store = InMemoryKeyValueStore(),
                devices = MutableStateFlow(emptyList()),
                send = { Result.success(Unit) },
            )
            assertFalse(workspace.isRunning)
            workspace.stop() // not running: no-op
            workspace.start()
            workspace.start() // idempotent while running
            assertTrue(workspace.isRunning)
            workspace.stop()
            assertFalse(workspace.isRunning)
            // A start right after a stop waits for the stop to finish, then runs again.
            workspace.start()
            assertTrue(workspace.isRunning)
            delay(100)
            workspace.stop()
            assertFalse(workspace.isRunning)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }
}
