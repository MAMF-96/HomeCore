package com.homecore.smarthome.integration

import kotlinx.serialization.json.JsonObject

/**
 * Admin operations an integration exposes beyond entity services: Z-Wave inclusion / exclusion, Matter commissioning. The server's
 * `homecore/integrations/action` command runs them, admin only; [runAction] answers a JSON object (never secrets).
 */
interface IntegrationActions {
    /** Action names [runAction] accepts. */
    val actions: Set<String>

    suspend fun runAction(action: String, params: JsonObject): JsonObject
}
