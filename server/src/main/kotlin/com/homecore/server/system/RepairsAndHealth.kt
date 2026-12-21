package com.homecore.server.system

import com.homecore.server.ServerContext
import com.homecore.server.api.Redaction
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** One problem in Repairs. [severity] is `error`, `warning` or `info`; [key] picks the (translated) text in the app. */
data class RepairIssue(
    val id: String,
    val severity: String,
    val key: String,
    val subject: String? = null,
    val detail: String? = null,
    val ignored: Boolean = false,
)

/**
 * Repairs: issues derived from the server's current state (a failing integration, an invalid automation, no recent backup,
 * no home location, recorder off) plus issues other parts raise. Admins can ignore an issue; the choice persists.
 */
class RepairsRegistry(private val store: KeyValueStore?) {
    @Serializable private data class Doc(val ignored: List<String> = emptyList())
    private var ignored: Set<String> = store?.read(KEY)?.let { runCatching { Json.decodeFromString(Doc.serializer(), it).ignored.toSet() }.getOrNull() }.orEmpty()
    private val raised = LinkedHashMap<String, RepairIssue>()

    @Synchronized fun raise(issue: RepairIssue) { raised[issue.id] = issue }
    @Synchronized fun clear(id: String) { raised.remove(id) }

    @Synchronized
    fun setIgnored(id: String, value: Boolean) {
        ignored = if (value) ignored + id else ignored - id
        store?.write(KEY, Json.encodeToString(Doc.serializer(), Doc(ignored.toList())))
    }

    /** Raised issues plus the ones derived from [ctx] right now. */
    @Synchronized
    fun list(ctx: ServerContext, now: Instant, startedAt: Instant): List<RepairIssue> {
        val out = ArrayList<RepairIssue>(raised.values)
        ctx.hub?.integrations?.value?.forEach { status ->
            val h = status.health
            if (h is IntegrationHealth.Failed) out += RepairIssue("integration_failed:${status.config.id}", "error", "integration_failed", status.config.name, Redaction.string(h.message).take(200))
        }
        ctx.automation?.let { sys ->
            sys.automations.instances.value.forEach { (id, inst) -> inst.error?.let { out += RepairIssue("automation_invalid:$id", "warning", "automation_invalid", id, Redaction.string(it).take(200)) } }
            sys.scripts.instances.value.forEach { (id, inst) -> inst.error?.let { out += RepairIssue("script_invalid:$id", "warning", "script_invalid", id, Redaction.string(it).take(200)) } }
            if (!sys.location.value.hasCoordinates) out += RepairIssue("no_home_location", "warning", "no_home_location")
        }
        if (ctx.recorder == null) out += RepairIssue("recorder_disabled", "info", "recorder_disabled")
        ctx.backups?.let { b ->
            val newest = b.list().maxOfOrNull { it.createdAt }
            if (now - startedAt > 1.hours && (newest == null || now - newest > 7.days)) out += RepairIssue("no_recent_backup", "warning", "no_recent_backup")
        }
        return out.distinctBy { it.id }.map { it.copy(ignored = it.id in ignored) }
    }

    companion object { const val KEY = "server.repairs" }
}

fun RepairIssue.toJson(): JsonObject = buildJsonObject {
    put("issue_id", id); put("severity", severity); put("translation_key", key); put("subject", subject); put("detail", detail); put("ignored", ignored)
}

/** `system_health/info`: what an admin needs to judge the server at a glance. */
object SystemHealth {
    suspend fun info(ctx: ServerContext, startedAt: Instant, now: Instant): JsonObject = buildJsonObject {
        put("homecore", buildJsonObject {
            put("version", ctx.version)
            put("uptime_seconds", (now - startedAt).inWholeSeconds)
            put("java", System.getProperty("java.version"))
            put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"))
            put("time_zone", ctx.automation?.location?.value?.zone?.id ?: kotlinx.datetime.TimeZone.currentSystemDefault().id)
            put("memory_used_mb", (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1_048_576)
            put("memory_max_mb", Runtime.getRuntime().maxMemory() / 1_048_576)
        })
        put("entities", buildJsonObject {
            put("states", ctx.entities.states.states.value.size)
            put("registered", ctx.entities.registries.entities.value.size)
            put("devices", ctx.entities.registries.devices.value.size)
        })
        val rec = ctx.recorder
        put("recorder", buildJsonObject {
            put("enabled", rec != null)
            if (rec != null) {
                put("db_bytes", rec.databaseBytes())
                put("dropped_events", rec.droppedEvents())
                rec.counts().forEach { (k, v) -> put("rows_$k", v) }
            }
        })
        put("integrations", JsonArray(ctx.hub?.integrations?.value.orEmpty().map { s ->
            buildJsonObject {
                put("id", s.config.id)
                put("name", s.config.name)
                put("kind", s.config.kind.name)
                put("devices", s.deviceCount)
                put("health", when (val h = s.health) {
                    IntegrationHealth.Online -> "online"
                    IntegrationHealth.Connecting -> "connecting"
                    IntegrationHealth.Stopped -> "stopped"
                    is IntegrationHealth.Failed -> "failed"
                })
            }
        }))
        val backups = ctx.backups
        put("backup", buildJsonObject {
            put("available", backups != null)
            if (backups != null) {
                val list = backups.list()
                put("count", list.size)
                put("last_at", list.maxOfOrNull { it.createdAt }?.toString())
                put("schedule_enabled", backups.schedule().enabled)
            }
        })
        ctx.updates?.let { put("update", it.toJson()) }
        put("sessions", ctx.sessions.count())
    }
}
