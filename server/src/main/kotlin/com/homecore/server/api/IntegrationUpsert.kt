package com.homecore.server.api

import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.SECRET_OPTION_KEYS
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

private val upsertJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** Option keys that survive an update that does not mention them: credentials and the pinned certificate. */
private val PRESERVED_OPTION_KEYS: Set<String> = SECRET_OPTION_KEYS + "fingerprint"

/** Options that say where an integration connects to (next to kind, host and port). */
private val DESTINATION_OPTION_KEYS = listOf("scheme", "calendar_path")

/** A destination option with its default filled in (`scheme` absent = https), so spelling the default out is no change. */
private fun destinationOption(c: IntegrationConfig, key: String): String = (c.options[key] ?: if (key == "scheme") "https" else "").trim().lowercase()

sealed interface UpsertOutcome {
    data class Ok(val config: IntegrationConfig) : UpsertOutcome
    data class Rejected(val message: String) : UpsertOutcome
}

private fun JsonElement.isMarker(): Boolean = (this as? JsonPrimitive)?.let { it.isString && it.content == Redaction.REDACTED } == true

/**
 * Merges an `integrations/upsert` payload [raw] into the stored config [existing] (null = a new integration).
 *
 * - The redaction marker (what `list` shows) is not a value: the stored one stays.
 * - Without `options`, or without a credential / `fingerprint` key in it, the stored value stays; it is cleared only by
 *   sending the key as an empty string.
 * - Stored secrets never follow an integration to another destination (kind, host, port, scheme, calendar path or feed URL):
 *   the new destination needs them again. A stored certificate fingerprint is dropped when kind, host or port change.
 */
fun mergeIntegrationUpsert(raw: JsonObject, existing: IntegrationConfig?): UpsertOutcome {
    val redactedKeys = raw.filterValues { it.isMarker() }.keys
    val sent = JsonObject(raw.filterKeys { it !in redactedKeys })
    val integrationId = (sent["id"] as? JsonPrimitive)?.content.orEmpty()
    val stored = existing?.let { upsertJson.encodeToJsonElement(IntegrationConfig.serializer(), it).jsonObject }
    val kept = if (stored == null) emptyMap() else redactedKeys.filter { it != "id" && it != "options" }.mapNotNull { key -> stored[key]?.let { key to it } }.toMap()
    val decoded = try {
        upsertJson.decodeFromJsonElement(IntegrationConfig.serializer(), JsonObject(sent + kept + ("id" to JsonPrimitive(integrationId))))
    } catch (e: SerializationException) {
        return UpsertOutcome.Rejected("Invalid integration config")
    } catch (e: IllegalArgumentException) {
        return UpsertOutcome.Rejected("Invalid integration config")
    }
    val optionsSent = "options" in sent
    val sentOptions = if (optionsSent) decoded.options else emptyMap()
    if (sentOptions.size > 32 || sentOptions.any { (k, v) -> k.length > 64 || v.length > 2_048 }) return UpsertOutcome.Rejected("Too many or too long options")

    val options = LinkedHashMap<String, String>()
    val carried = LinkedHashSet<String>()
    if (existing == null || !optionsSent) {
        options += if (existing == null) sentOptions.filterValues { it != Redaction.REDACTED } else existing.options
    } else {
        options += sentOptions.filterKeys { it !in PRESERVED_OPTION_KEYS }
        for (key in PRESERVED_OPTION_KEYS) {
            val v = sentOptions[key]
            val old = existing.options[key]
            when {
                v == null || v == Redaction.REDACTED -> if (old != null) { options[key] = old; carried += key }
                v.isEmpty() -> Unit // explicit clear
                else -> options[key] = v
            }
        }
    }
    if (!optionsSent && existing != null) carried += PRESERVED_OPTION_KEYS.filter { it in options }

    var config = decoded.copy(options = options)
    if (config.host.isBlank() || config.name.isBlank() || config.host.length > 255 || config.name.length > 100) return UpsertOutcome.Rejected("name and host are required")

    if (existing != null) {
        val addressChanged = config.host != existing.host || config.port != existing.port || config.kind != existing.kind
        val destinationChanged = addressChanged ||
            DESTINATION_OPTION_KEYS.any { destinationOption(config, it) != destinationOption(existing, it) } ||
            ("url" !in carried && config.options["url"].orEmpty() != existing.options["url"].orEmpty())
        if (addressChanged && "fingerprint" in carried) { config = config.copy(options = config.options - "fingerprint"); carried -= "fingerprint" }
        if (destinationChanged) {
            val secretsCarried = carried.filter { it in SECRET_OPTION_KEYS }
            if (secretsCarried.isNotEmpty()) return UpsertOutcome.Rejected("${secretsCarried.joinToString()} is required again when the destination changes")
        }
        config = when {
            "password" in sent -> config
            destinationChanged && existing.password.isNotEmpty() -> return UpsertOutcome.Rejected("The password is required when the host, port, kind or URL changes")
            else -> config.copy(password = existing.password)
        }
    }
    return UpsertOutcome.Ok(config)
}
