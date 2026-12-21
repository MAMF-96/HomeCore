package com.homecore.smarthome.system

import com.homecore.smarthome.energy.EnergyPrefs
import com.homecore.smarthome.energy.EnergySummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** A backup file on the server. */
data class BackupItem(val slug: String, val kind: String, val sizeBytes: Long, val createdAt: String, val encrypted: Boolean)

data class BackupScheduleInfo(val enabled: Boolean, val intervalHours: Int, val retention: Int, val encrypt: Boolean, val lastRun: String?, val hasPassword: Boolean)

data class BackupOverview(val items: List<BackupItem>, val schedule: BackupScheduleInfo, val restorePending: Boolean, val canRestart: Boolean)

/** One line of the logbook. [message] is a verb for events (`triggered`, `started`) and null for state changes. */
data class LogEntry(val whenSec: Double, val entityId: String?, val name: String?, val domain: String?, val state: String?, val message: String?, val source: String?)

data class StatRowInfo(val startMs: Long, val endMs: Long, val mean: Double?, val min: Double?, val max: Double?, val state: Double?, val sum: Double?, val change: Double?)

data class StatisticId(val id: String, val unit: String?, val stateClass: String, val name: String?)

data class RepairInfo(val id: String, val severity: String, val key: String, val subject: String?, val detail: String?, val ignored: Boolean)

data class UpdateInfo(val enabled: Boolean, val repo: String?, val installed: String?, val latest: String?, val releaseUrl: String?, val title: String?, val updateAvailable: Boolean, val checkedAt: String?, val error: String?)

data class NotifyTargetInfo(val name: String, val kind: String, val options: Map<String, String>, val default: Boolean)

data class PersistentNote(val id: String, val title: String?, val message: String, val createdAt: String)

data class RegEntity(
    val entityId: String, val name: String?, val originalName: String?, val platform: String?, val deviceId: String?, val areaId: String?,
    val icon: String?, val disabled: Boolean, val hidden: Boolean, val labels: List<String>,
) { val label: String get() = name ?: originalName ?: entityId }

data class RegDevice(val id: String, val name: String?, val nameByUser: String?, val manufacturer: String?, val model: String?, val areaId: String?, val disabled: Boolean, val labels: List<String>) {
    val label: String get() = nameByUser ?: name ?: id
}

data class RegArea(val id: String, val name: String, val floorId: String?, val icon: String?)
data class RegFloor(val id: String, val name: String, val level: Int?, val icon: String?)
data class RegLabel(val id: String, val name: String, val color: String?, val icon: String?, val description: String?)

/**
 * Typed access to the Phase 4 commands (backups, logbook, statistics, energy, registries, notifications, health). It
 * works over any command channel ([call]): the server's WebSocket, or the embedded hub for the commands it supports. Parsing
 * is lenient (unknown fields are ignored) so an older or newer server still works.
 */
class SystemClient(private val call: suspend (type: String, body: JsonObject) -> JsonElement) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private suspend fun run(type: String, vararg fields: Pair<String, Any?>): JsonElement = call(type, obj(*fields))

    // ------------------------------------------------------------------ backups

    suspend fun backups(): BackupOverview {
        val o = run("backup/list").jsonObject
        return BackupOverview(
            o.arr("backups").map { it.jsonObject.backup() },
            o.obj("schedule").schedule(),
            o.bool("restore_pending") == true, o.bool("can_restart") == true,
        )
    }

    suspend fun createBackup(password: String?): BackupItem = run("backup/create", "password" to password?.takeIf { it.isNotEmpty() }).jsonObject.backup()
    suspend fun deleteBackup(slug: String) { run("backup/delete", "slug" to slug) }
    /** A short-lived (60 s, single use) path to download [slug]: `/api/backup/download/<token>`. */
    suspend fun downloadPath(slug: String): String = run("backup/download-token", "slug" to slug).jsonObject.str("path") ?: error("No download path")
    /** Stages a restore; the server restarts to apply it. Returns the number of files in the backup. */
    suspend fun restore(slug: String, password: String?): Int = run("backup/restore", "slug" to slug, "confirm" to true, "password" to password?.takeIf { it.isNotEmpty() }).jsonObject.int("files") ?: 0
    suspend fun cancelRestore() { run("backup/cancel_restore") }
    suspend fun setSchedule(enabled: Boolean?, intervalHours: Int?, retention: Int?, encrypt: Boolean?, password: String?): BackupScheduleInfo =
        run("backup/schedule/set", "enabled" to enabled, "interval_hours" to intervalHours, "retention" to retention, "encrypt" to encrypt, "password" to password?.takeIf { it.isNotEmpty() }).jsonObject.schedule()

    // ------------------------------------------------------------------ logbook, statistics, energy

    suspend fun logbook(startIso: String, endIso: String? = null, entityIds: List<String>? = null, limit: Int = 300): List<LogEntry> =
        run("logbook/get_events", "start_time" to startIso, "end_time" to endIso, "entity_ids" to entityIds, "limit" to limit).jsonArray.map { it.jsonObject.logEntry() }

    suspend fun statisticIds(): List<StatisticId> =
        run("recorder/list_statistic_ids").jsonArray.map { val o = it.jsonObject; StatisticId(o.str("statistic_id").orEmpty(), o.str("unit"), o.str("state_class").orEmpty(), o.str("name")) }

    suspend fun statistics(ids: List<String>, startIso: String, endIso: String?, period: String, timeZone: String? = null): Map<String, List<StatRowInfo>> =
        run("recorder/statistics_during_period", "statistic_ids" to ids, "start_time" to startIso, "end_time" to endIso, "period" to period, "time_zone" to timeZone)
            .jsonObject.mapValues { (_, v) -> v.jsonArray.map { r -> r.jsonObject.let { StatRowInfo(it.long("start") ?: 0, it.long("end") ?: 0, it.dbl("mean"), it.dbl("min"), it.dbl("max"), it.dbl("state"), it.dbl("sum"), it.dbl("change")) } } }

    suspend fun energyPrefs(): EnergyPrefs = json.decodeFromJsonElement(EnergyPrefs.serializer(), run("energy/get_prefs"))
    suspend fun saveEnergyPrefs(prefs: EnergyPrefs) { run("energy/save_prefs", "prefs" to json.encodeToJsonElement(EnergyPrefs.serializer(), prefs)) }
    suspend fun energy(startIso: String, endIso: String?, timeZone: String? = null): EnergySummary =
        json.decodeFromJsonElement(EnergySummary.serializer(), run("energy/get_data", "start_time" to startIso, "end_time" to endIso, "time_zone" to timeZone))

    // ------------------------------------------------------------------ system

    suspend fun health(): JsonObject = run("system_health/info").jsonObject
    suspend fun repairs(): List<RepairInfo> = run("repairs/list").jsonArray.map { val o = it.jsonObject; RepairInfo(o.str("issue_id").orEmpty(), o.str("severity") ?: "warning", o.str("translation_key").orEmpty(), o.str("subject"), o.str("detail"), o.bool("ignored") == true) }
    suspend fun ignoreRepair(id: String, ignore: Boolean) { run("repairs/ignore", "issue_id" to id, "ignore" to ignore) }
    suspend fun update(): UpdateInfo = run("update/info").jsonObject.updateInfo()
    suspend fun configureUpdate(enabled: Boolean?, repo: String?): UpdateInfo = run("update/configure", "enabled" to enabled, "repo" to repo).jsonObject.updateInfo()
    suspend fun checkUpdate(): UpdateInfo = run("update/check").jsonObject.updateInfo()

    /** A WireGuard peer for a phone: `client_config`, `server_peer` and `public_key`. The private key is only in this reply. */
    suspend fun wireGuard(serverPublicKey: String, endpoint: String, clientAddress: String, allowedIps: String): JsonObject =
        run("homecore/wireguard/generate", "server_public_key" to serverPublicKey, "endpoint" to endpoint, "client_address" to clientAddress, "allowed_ips" to allowedIps).jsonObject

    // ------------------------------------------------------------------ notifications

    suspend fun persistentNotifications(): List<PersistentNote> =
        run("notify/persistent/list").jsonArray.map { val o = it.jsonObject; PersistentNote(o.str("notification_id").orEmpty(), o.str("title"), o.str("message").orEmpty(), o.str("created_at").orEmpty()) }
    suspend fun dismissNotification(id: String?) { run("notify/persistent/dismiss", "notification_id" to id) }
    suspend fun notifyTargets(): List<NotifyTargetInfo> =
        run("notify/targets/list").jsonObject.arr("targets").map { val o = it.jsonObject; NotifyTargetInfo(o.str("name").orEmpty(), o.str("kind").orEmpty(), o.obj("options").mapValues { (_, v) -> (v as? JsonPrimitive)?.content.orEmpty() }, o.bool("default") == true) }
    suspend fun saveNotifyTarget(name: String, kind: String, options: Map<String, String>, default: Boolean?) {
        run("notify/targets/upsert", "name" to name, "kind" to kind, "options" to JsonObject(options.mapValues { JsonPrimitive(it.value) }), "default" to default)
    }
    suspend fun deleteNotifyTarget(name: String) { run("notify/targets/delete", "name" to name) }
    suspend fun testNotifyTarget(name: String) { run("notify/targets/test", "name" to name) }

    // ------------------------------------------------------------------ registries

    suspend fun entities(): List<RegEntity> = run("config/entity_registry/list").jsonArray.map {
        val o = it.jsonObject
        RegEntity(o.str("entity_id").orEmpty(), o.str("name"), o.str("original_name"), o.str("platform"), o.str("device_id"), o.str("area_id"), o.str("icon"), o.str("disabled_by") != null, o.str("hidden_by") != null, o.strs("labels"))
    }
    suspend fun devices(): List<RegDevice> = run("config/device_registry/list").jsonArray.map {
        val o = it.jsonObject
        RegDevice(o.str("id").orEmpty(), o.str("name"), o.str("name_by_user"), o.str("manufacturer"), o.str("model"), o.str("area_id"), o.str("disabled_by") != null, o.strs("labels"))
    }
    suspend fun areas(): List<RegArea> = run("config/area_registry/list").jsonArray.map { val o = it.jsonObject; RegArea(o.str("area_id").orEmpty(), o.str("name").orEmpty(), o.str("floor_id"), o.str("icon")) }
    suspend fun floors(): List<RegFloor> = run("config/floor_registry/list").jsonArray.map { val o = it.jsonObject; RegFloor(o.str("floor_id").orEmpty(), o.str("name").orEmpty(), o.int("level"), o.str("icon")) }
    suspend fun labels(): List<RegLabel> = run("config/label_registry/list").jsonArray.map { val o = it.jsonObject; RegLabel(o.str("label_id").orEmpty(), o.str("name").orEmpty(), o.str("color"), o.str("icon"), o.str("description")) }

    /** [patch] (see [SystemClient.patch]): fields left out stay as they are, a field with a null value is cleared. */
    suspend fun updateEntity(entityId: String, patch: JsonObject) { call("config/entity_registry/update", JsonObject(patch + ("entity_id" to JsonPrimitive(entityId)))) }
    suspend fun updateDevice(deviceId: String, patch: JsonObject) { call("config/device_registry/update", JsonObject(patch + ("device_id" to JsonPrimitive(deviceId)))) }
    suspend fun createArea(name: String, floorId: String?) { run("config/area_registry/create", "name" to name, "floor_id" to floorId) }
    suspend fun updateArea(id: String, patch: JsonObject) { call("config/area_registry/update", JsonObject(patch + ("area_id" to JsonPrimitive(id)))) }
    suspend fun deleteArea(id: String) { run("config/area_registry/delete", "area_id" to id) }
    suspend fun createFloor(name: String, level: Int?) { run("config/floor_registry/create", "name" to name, "level" to level) }
    suspend fun deleteFloor(id: String) { run("config/floor_registry/delete", "floor_id" to id) }
    suspend fun createLabel(name: String, color: String?) { run("config/label_registry/create", "name" to name, "color" to color) }
    suspend fun deleteLabel(id: String) { run("config/label_registry/delete", "label_id" to id) }

    companion object {
        internal fun obj(vararg fields: Pair<String, Any?>): JsonObject = buildJsonObject {
            for ((k, v) in fields) when (v) {
                null -> Unit
                is String -> put(k, v)
                is Boolean -> put(k, v)
                is Int -> put(k, v)
                is Long -> put(k, v)
                is Double -> put(k, v)
                is JsonElement -> put(k, v)
                is List<*> -> put(k, JsonArray(v.map { JsonPrimitive(it.toString()) }))
                else -> error("Unsupported value for $k")
            }
        }

        /** A registry patch value: [value] null clears the field (sent as JSON null); absent keys are not sent. */
        fun patch(vararg fields: Pair<String, Any?>): JsonObject = buildJsonObject {
            for ((k, v) in fields) when (v) {
                null -> put(k, JsonNull)
                is String -> put(k, v)
                is Boolean -> put(k, v)
                is Int -> put(k, v)
                is List<*> -> put(k, JsonArray(v.map { JsonPrimitive(it.toString()) }))
                else -> error("Unsupported value for $k")
            }
        }

        private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
        private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
        private fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
        private fun JsonObject.dbl(k: String): Double? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull
        private fun JsonObject.arr(k: String): JsonArray = this[k] as? JsonArray ?: JsonArray(emptyList())
        private fun JsonObject.obj(k: String): JsonObject = this[k] as? JsonObject ?: JsonObject(emptyMap())
        private fun JsonObject.strs(k: String): List<String> = arr(k).mapNotNull { (it as? JsonPrimitive)?.content }

        private fun JsonObject.backup() = BackupItem(str("slug").orEmpty(), str("kind").orEmpty(), long("size_bytes") ?: 0, str("created_at").orEmpty(), bool("encrypted") == true)
        private fun JsonObject.schedule() = BackupScheduleInfo(bool("enabled") == true, int("interval_hours") ?: 24, int("retention") ?: 7, bool("encrypt") != false, str("last_run"), bool("has_password") == true)
        private fun JsonObject.logEntry() = LogEntry(dbl("when") ?: 0.0, str("entity_id"), str("name"), str("domain"), str("state"), str("message"), str("source"))
        private fun JsonObject.updateInfo() = UpdateInfo(bool("enabled") == true, str("repo"), str("installed_version"), str("latest_version"), str("release_url"), str("title"), bool("update_available") == true, str("checked_at"), str("error"))
    }
}
