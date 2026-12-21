package com.homecore.smarthome.assist

import com.homecore.smarthome.entity.EntityState
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Custom sentences for one intent (HA `custom_sentences/<lang>/` files, one `data:` block). */
@Serializable
data class CustomSentences(
    val intent: String,
    val language: String = "en",
    val sentences: List<String>,
    /** Fixed slot values every match gets. */
    val slots: Map<String, String> = emptyMap(),
)

/** HA `intent_script`: what an intent does (actions in automation syntax) and what Assist answers. */
@Serializable
data class IntentScript(
    /** Answer; may be a template that reads the slots (`{{ slots.name }}`). */
    val speech: String? = null,
    /** Actions, as in a script `sequence`. */
    val action: JsonArray = JsonArray(emptyList()),
    /** Whether users other than admins may run it (`allow_users`). Admins always may. */
    @SerialName("allow_users") val allowUsers: Boolean = false,
)

/** A Wyoming service (Whisper for speech-to-text, Piper for text-to-speech) an admin pointed the server at. */
@Serializable
data class WyomingEndpoint(val host: String, val port: Int, val voice: String? = null, val language: String? = null)

/**
 * Assist configuration: which entities Assist may control ([exposed] overrides the per-domain default), extra names
 * ([aliases]), custom sentences and intent scripts, and the speech services. Written only by admins.
 */
@Serializable
data class AssistSettings(
    val exposed: Map<String, Boolean> = emptyMap(),
    val aliases: Map<String, List<String>> = emptyMap(),
    @SerialName("custom_sentences") val customSentences: List<CustomSentences> = emptyList(),
    @SerialName("intent_scripts") val intentScripts: Map<String, IntentScript> = emptyMap(),
    /** Entities that need a spoken "yes" before Assist acts on them, on top of [Exposure.needsConfirmation]. */
    val confirm: Set<String> = emptySet(),
    /** Scripts, scenes and automations an admin let Assist run without a spoken "yes" (see [Exposure.needsConfirmation]). */
    @SerialName("no_confirm") val noConfirm: Set<String> = emptySet(),
    val stt: WyomingEndpoint? = null,
    val tts: WyomingEndpoint? = null,
    @SerialName("default_language") val defaultLanguage: String = "en",
)

/**
 * The exposure rules. By default Assist reaches the everyday domains; alarm panels, cameras, people and updates are
 * not exposed unless an admin exposes them. Locks, garage doors and gates are exposed but every action on them needs a
 * spoken confirmation, and Assist never disarms an alarm (that needs the code, at the panel or in the app).
 */
object Exposure {
    val DEFAULT_EXPOSED_DOMAINS = setOf(
        "light", "switch", "fan", "cover", "climate", "media_player", "scene", "script", "input_boolean", "todo", "sensor",
        "binary_sensor", "humidifier", "water_heater", "vacuum", "valve", "select", "number", "button", "input_button", "lock",
        "lawn_mower", "weather", "timer", "input_number", "input_select",
    )

    /** Domains that are never acted on without an explicit admin override, even when exposed. */
    val SENSITIVE_DOMAINS = setOf("alarm_control_panel", "lock")

    private val CONFIRM_COVER_CLASSES = setOf("garage", "gate", "door")

    fun isExposed(state: EntityState, settings: AssistSettings): Boolean =
        settings.exposed[state.entityId] ?: (state.domain in DEFAULT_EXPOSED_DOMAINS && state.attributes["hidden"] != JsonPrimitive(true))

    /** Domains whose action runs something else (a scene, a script, an automation): asked about unless an admin opts out. */
    val RUN_DOMAINS = setOf("script", "scene", "automation")

    fun needsConfirmation(state: EntityState, settings: AssistSettings): Boolean {
        if (state.entityId in settings.confirm) return true
        if (state.domain in RUN_DOMAINS && state.entityId !in settings.noConfirm) return true
        return when (state.domain) {
            "lock", "alarm_control_panel", "siren" -> true
            "cover" -> (state.attributes["device_class"] as? JsonPrimitive)?.content in CONFIRM_COVER_CLASSES
            "valve" -> (state.attributes["device_class"] as? JsonPrimitive)?.content == "water"
            else -> false
        }
    }
}

internal fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
