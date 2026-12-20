package com.homecore.server.config

import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.repository.LocalHubRepository
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

/**
 * `integrations.json` in the data dir: a JSON array of [IntegrationConfig] (the core's own serialization).
 * Applied at every start as an upsert keyed by `id`, so the file is declarative for the entries it lists; entries
 * added from the app stay. Each entry needs an explicit, stable `id`: a generated one would duplicate on each start.
 */
object IntegrationsFile {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(text: String): List<IntegrationConfig> {
        val list = json.decodeFromString(ListSerializer(IntegrationConfig.serializer()), text)
        list.forEachIndexed { index, config ->
            require(config.id.isNotBlank()) { "integrations.json entry #$index (${config.name}) needs a non-empty \"id\"" }
        }
        val duplicates = list.groupBy { it.id }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "integrations.json has duplicate ids: ${duplicates.joinToString()}" }
        return list
    }

    /** Loads [file] if present and upserts its entries into [hub]. Returns how many entries were applied. */
    suspend fun apply(hub: LocalHubRepository, file: Path): Int {
        if (!Files.isRegularFile(file)) return 0
        val configs = parse(Files.readString(file))
        configs.forEach { hub.addIntegration(it) }
        return configs.size
    }
}
