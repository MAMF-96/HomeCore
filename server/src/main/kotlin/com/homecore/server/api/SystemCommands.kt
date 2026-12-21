package com.homecore.server.api

import com.homecore.server.MAX_SUBSCRIPTIONS_PER_CONNECTION
import com.homecore.server.ServerContext
import com.homecore.server.auth.Principal
import com.homecore.server.backup.BackupException
import com.homecore.server.backup.BackupInfo
import com.homecore.server.backup.BackupSchedule
import com.homecore.server.notify.NotifyTargetConfig
import com.homecore.server.recorder.Logbook
import com.homecore.server.system.SystemHealth
import com.homecore.server.system.WireGuard
import com.homecore.server.system.toJson
import com.homecore.smarthome.energy.EnergyBucket
import com.homecore.smarthome.energy.EnergyCalc
import com.homecore.smarthome.energy.EnergyPrefs
import com.homecore.smarthome.notify.NotifyException
import com.homecore.smarthome.system.Caller
import com.homecore.smarthome.system.SystemApi
import com.homecore.smarthome.system.SystemApiException
import io.ktor.server.websocket.DefaultWebSocketServerSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/** Phase 4 commands that only admins may run (backup, restore, notify targets, update settings, system health, WireGuard). */
val PHASE4_ADMIN_COMMANDS = setOf(
    "backup/list", "backup/create", "backup/delete", "backup/download-token", "backup/restore", "backup/cancel_restore",
    "backup/schedule/get", "backup/schedule/set",
    "notify/targets/list", "notify/targets/upsert", "notify/targets/delete", "notify/targets/test",
    "system_health/info", "update/configure", "update/check",
    "homecore/wireguard/generate",
    "energy/save_prefs", "notify/persistent/dismiss",
) + SystemApi.WRITES

private val SYSTEM_COMMANDS = PHASE4_ADMIN_COMMANDS + SystemApi.COMMANDS + setOf(
    "logbook/get_events", "logbook/subscribe",
    "recorder/statistics_during_period", "recorder/list_statistic_ids",
    "energy/get_prefs", "energy/get_data",
    "homecore/mobile/register", "homecore/mobile/unregister", "homecore/mobile/devices", "homecore/mobile/subscribe_notifications",
    "homecore/mobile/update_location", "homecore/mobile/notification_action",
    "repairs/list", "repairs/ignore", "update/info",
    "notify/persistent/list", "notify/persistent/dismiss",
)

/** The server's own (richer) registry lists, with the `hc_*` extensions the app reads; they stay in [handleExtendedCommand]. */
private val LEGACY_LISTS = setOf("config/area_registry/list", "config/device_registry/list", "config/entity_registry/list")

private val sysJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull

/** A JSON number (never a string such as `"12.5"` or `"NaN"`), finite; absent gives null, anything else is an `invalid_format` error. */
private fun JsonObject.strictNum(k: String): Double? {
    val v = this[k] ?: return null
    if (v is kotlinx.serialization.json.JsonNull) return null
    val p = v as? JsonPrimitive
    if (p == null || p.isString) throw Bad("invalid_format", "$k must be a number")
    return p.doubleOrNull?.takeIf { it.isFinite() } ?: throw Bad("invalid_format", "$k must be a finite number")
}

private fun JsonObject.strictInt(k: String): Int? {
    val d = strictNum(k) ?: return null
    if (d != kotlin.math.floor(d) || d !in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) throw Bad("invalid_format", "$k must be an integer")
    return d.toInt()
}
private fun JsonObject.strings(k: String): List<String>? = (this[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

private class Bad(val code: String, message: String) : Exception(message)

/** Maximum span of one statistics or logbook request. */
private const val MAX_SPAN_MS = 400L * 24 * 3600 * 1000

/** Answers a Phase 4 command; false when [type] is not one of them. */
internal suspend fun DefaultWebSocketServerSession.handleSystemCommand(
    ctx: ServerContext,
    principal: Principal,
    id: Long,
    type: String,
    message: JsonObject,
    subscriptions: ConcurrentHashMap<Long, Job>,
): Boolean {
    if (type !in SYSTEM_COMMANDS || type in LEGACY_LISTS) return false
    if (type in PHASE4_ADMIN_COMMANDS && !principal.isAdmin) {
        reply(WsMessages.error(id, "unauthorized", "Admin access required"))
        return true
    }
    try {
        when (type) {
            "logbook/subscribe" -> return logbookSubscribe(ctx, principal, id, message, subscriptions)
            "homecore/mobile/subscribe_notifications" -> return mobileSubscribe(ctx, principal, id, message, subscriptions)
        }
        val result = system(ctx, principal, type, message)
        reply(WsMessages.result(id, result))
        if (type == "backup/restore") {
            // The restore is staged; the process exits after the reply is out so its supervisor restarts it and applies it.
            ctx.restart?.let { restart -> launch { delay(1_000); restart() } }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Bad) {
        reply(WsMessages.error(id, e.code, e.message ?: "Request rejected"))
    } catch (e: SystemApiException) {
        reply(WsMessages.error(id, e.code, e.message ?: "Request rejected"))
    } catch (e: BackupException) {
        reply(WsMessages.error(id, e.code, e.message ?: "Backup failed"))
    } catch (e: NotifyException) {
        reply(WsMessages.error(id, "invalid_format", e.message ?: "Request rejected"))
    } catch (e: IllegalArgumentException) {
        reply(WsMessages.error(id, "invalid_format", e.message ?: "Invalid request"))
    } catch (e: Exception) {
        wsLog2.warn("Command {} failed", type, e)
        reply(WsMessages.error(id, "failed", Redaction.string(e.message ?: "Request failed").take(200)))
    }
    return true
}

private val wsLog2 = org.slf4j.LoggerFactory.getLogger("homecore.server.system")

private fun need(v: String?, name: String): String = v?.takeIf { it.isNotBlank() } ?: throw Bad("invalid_format", "$name is required")

private fun BackupInfo.json(): JsonObject = buildJsonObject {
    put("slug", slug); put("kind", kind); put("size_bytes", sizeBytes); put("created_at", createdAt.toString()); put("encrypted", encrypted)
}

private fun scheduleJson(ctx: ServerContext): JsonObject {
    val b = ctx.backups ?: throw Bad("not_supported", "Backups are not available on this server")
    val s = b.schedule()
    return buildJsonObject {
        put("enabled", s.enabled); put("interval_hours", s.intervalHours); put("retention", s.retention); put("encrypt", s.encrypt)
        put("last_run", s.lastRunMs?.let { Instant.fromEpochMilliseconds(it).toString() })
        put("has_password", b.hasSchedulePassword())
    }
}

private suspend fun system(ctx: ServerContext, principal: Principal, type: String, m: JsonObject): JsonElement {
    val now = Clock.System.now()
    fun backups() = ctx.backups ?: throw Bad("not_supported", "Backups are not available on this server")
    fun recorder() = ctx.recorder ?: throw Bad("not_supported", "Recorder is disabled")
    fun stats() = ctx.statistics ?: throw Bad("not_supported", "Statistics are not available")
    fun mobile() = ctx.mobile ?: throw Bad("not_supported", "Mobile notifications are not available")
    fun targets() = ctx.notifyTargets ?: throw Bad("not_supported", "Notify targets are not available")
    fun password(): CharArray? = m.str("password")?.takeIf { it.isNotEmpty() }?.toCharArray()

    if (type in SystemApi.COMMANDS) {
        val sys = ctx.automation?.systemApi ?: throw Bad("not_supported", "Not available on this server")
        return sys.handle(type, m, Caller(principal.isAdmin, principal.userId)) ?: throw Bad("unknown_command", "Unknown command")
    }
    return when (type) {
        "backup/list" -> buildJsonObject {
            put("backups", JsonArray(backups().list().map { it.json() }))
            put("schedule", scheduleJson(ctx))
            put("restore_pending", backups().restorePending())
            put("can_restart", ctx.restart != null)
        }
        "backup/create" -> {
            val pw = password()
            if (pw != null && pw.size < 8) throw Bad("invalid_format", "The password needs at least 8 characters")
            backups().create("manual", pw).json()
        }
        "backup/delete" -> { backups().delete(need(m.str("slug"), "slug")); JsonObject(emptyMap()) }
        "backup/download-token" -> {
            val token = backups().createDownloadToken(need(m.str("slug"), "slug"))
            buildJsonObject { put("token", token); put("path", "/api/backup/download/$token"); put("expires_in", 60) }
        }
        "backup/restore" -> {
            if (m.bool("confirm") != true) throw Bad("invalid_format", "confirm must be true")
            val plan = backups().stageRestore(need(m.str("slug"), "slug"), password())
            buildJsonObject {
                put("slug", plan.slug); put("files", plan.files); put("bytes", plan.bytes); put("created_at", plan.createdAt); put("version", plan.version)
                put("restarting", ctx.restart != null)
            }
        }
        "backup/cancel_restore" -> { backups().cancelRestore(); JsonObject(emptyMap()) }
        "backup/schedule/get" -> scheduleJson(ctx)
        "backup/schedule/set" -> {
            val b = backups()
            val cur = b.schedule()
            m.str("password")?.let { pw -> b.setSchedulePassword(pw) }
            if (m["clear_password"].let { (it as? JsonPrimitive)?.booleanOrNull } == true) b.setSchedulePassword(null)
            val next = cur.copy(
                enabled = m.bool("enabled") ?: cur.enabled,
                intervalHours = m.int("interval_hours") ?: cur.intervalHours,
                retention = m.int("retention") ?: cur.retention,
                encrypt = m.bool("encrypt") ?: cur.encrypt,
            )
            if (next.enabled && next.encrypt && !b.hasSchedulePassword()) throw Bad("invalid_format", "Encrypted scheduled backups need a password")
            b.setSchedule(next)
            scheduleJson(ctx)
        }

        "logbook/get_events" -> {
            val start = m.str("start_time")?.let(::parseTime) ?: throw Bad("invalid_start_time", "Invalid start_time")
            val end = m.str("end_time")?.let { parseTime(it) ?: throw Bad("invalid_end_time", "Invalid end_time") } ?: now
            if (end < start) throw Bad("invalid_end_time", "end_time is before start_time")
            val clampedStart = maxOf(start, end.minus(kotlin.time.Duration.parse("PT${MAX_SPAN_MS / 1000}S")))
            val ids = m.strings("entity_ids")
            if (ids != null && (ids.size > 100 || ids.any { !com.homecore.smarthome.entity.StateMachine.isValidEntityId(it) })) throw Bad("invalid_entity_ids", "Invalid entity_ids")
            val limit = (m.int("limit") ?: 500).coerceIn(1, 2000)
            JsonArray(Logbook.query(recorder(), clampedStart, end, ids, limit) { ctx.canSeeEntity(principal, it) }.map { it.toJson() })
        }
        "recorder/list_statistic_ids" -> JsonArray(stats().list().filter { ctx.canSeeEntity(principal, it.statisticId) }.map { meta ->
            buildJsonObject { put("statistic_id", meta.statisticId); put("unit", meta.unit); put("state_class", meta.stateClass.wire); put("name", meta.name) }
        })
        "recorder/statistics_during_period" -> {
            val start = m.str("start_time")?.let(::parseTime) ?: throw Bad("invalid_start_time", "Invalid start_time")
            val end = m.str("end_time")?.let { parseTime(it) ?: throw Bad("invalid_end_time", "Invalid end_time") } ?: now
            if (end <= start) throw Bad("invalid_end_time", "end_time must be after start_time")
            if ((end - start).inWholeMilliseconds > MAX_SPAN_MS) throw Bad("too_large", "At most 400 days per request")
            if (m.str("period") == "5minute" && (end - start).inWholeMilliseconds > com.homecore.server.recorder.Statistics.MAX_5MIN_SPAN_MS) throw Bad("too_large", "At most 10 days per request for 5minute statistics")
            val ids = (m.strings("statistic_ids") ?: throw Bad("invalid_format", "statistic_ids is required")).also {
                if (it.size > 50 || it.any { id -> !com.homecore.smarthome.entity.StateMachine.isValidEntityId(id) }) throw Bad("invalid_format", "Invalid statistic_ids")
            }.filter { ctx.canSeeEntity(principal, it) }
            val period = m.str("period") ?: "hour"
            if (period !in com.homecore.server.recorder.Statistics.PERIODS) throw Bad("invalid_format", "period must be one of ${com.homecore.server.recorder.Statistics.PERIODS.joinToString()}")
            val zone = zoneOf(ctx, m.str("time_zone"))
            val data = try { stats().during(start, end, ids, period, zone) } catch (e: com.homecore.server.recorder.StatisticsTooLargeException) { throw Bad("too_large", e.message ?: "Too much data requested") }
            JsonObject(data.mapValues { (_, rows) -> JsonArray(rows.map { it.toJson() }) })
        }
        "energy/get_prefs" -> sysJson.encodeToJsonElement(EnergyPrefs.serializer(), (ctx.energy ?: throw Bad("not_supported", "Energy is not available")).get())
        "energy/save_prefs" -> {
            val store = ctx.energy ?: throw Bad("not_supported", "Energy is not available")
            val prefs = try { sysJson.decodeFromJsonElement(EnergyPrefs.serializer(), m["prefs"] ?: throw Bad("invalid_format", "prefs is required")) } catch (e: kotlinx.serialization.SerializationException) { throw Bad("invalid_format", "Invalid prefs") }
            store.save(prefs)
            sysJson.encodeToJsonElement(EnergyPrefs.serializer(), prefs)
        }
        "energy/get_data" -> {
            val prefs = (ctx.energy ?: throw Bad("not_supported", "Energy is not available")).get()
            val start = m.str("start_time")?.let(::parseTime) ?: throw Bad("invalid_start_time", "Invalid start_time")
            val end = m.str("end_time")?.let { parseTime(it) ?: throw Bad("invalid_end_time", "Invalid end_time") } ?: now
            if (end <= start || (end - start).inWholeMilliseconds > MAX_SPAN_MS) throw Bad("invalid_end_time", "Invalid range")
            val zone = zoneOf(ctx, m.str("time_zone"))
            val ids = prefs.statisticIds()
            val rows = if (ids.isEmpty()) emptyMap() else try { stats().during(start, end, ids, "hour", zone) } catch (e: com.homecore.server.recorder.StatisticsTooLargeException) { throw Bad("too_large", e.message ?: "Too much data requested") }
            val changes = rows.mapValues { (_, list) -> list.mapNotNull { r -> r.change?.let { EnergyBucket(r.startMs, it) } } }
            val summary = EnergyCalc.compute(prefs, changes, zone)
            sysJson.encodeToJsonElement(com.homecore.smarthome.energy.EnergySummary.serializer(), summary)
        }

        "notify/targets/list" -> buildJsonObject {
            put("targets", JsonArray(targets().list().map { targets().redacted(it) }))
            put("mobile", JsonArray(ctx.mobile?.devices(principal.userId, true).orEmpty().map { it.name }.map(::JsonPrimitive)))
        }
        "notify/targets/upsert" -> {
            val name = need(m.str("name"), "name")
            val opts = (m["options"] as? JsonObject)?.mapValues { (_, v) -> (v as? JsonPrimitive)?.content.orEmpty() } ?: emptyMap()
            targets().redacted(targets().upsert(NotifyTargetConfig(name, need(m.str("kind"), "kind"), opts), m.bool("default")))
        }
        "notify/targets/delete" -> { if (!targets().delete(need(m.str("name"), "name"))) throw Bad("not_found", "Unknown target"); JsonObject(emptyMap()) }
        "notify/targets/test" -> { targets().test(need(m.str("name"), "name")); JsonObject(emptyMap()) }
        "notify/persistent/list" -> JsonArray(ctx.automation?.notifications?.notifications().orEmpty().map { it.toJson() })
        "notify/persistent/dismiss" -> {
            val center = ctx.automation?.notifications ?: throw Bad("not_supported", "Not available")
            m.str("notification_id")?.let { center.dismiss(it) } ?: center.dismissAll()
            JsonObject(emptyMap())
        }

        "homecore/mobile/register" -> mobile().register(principal.userId, need(m.str("device_id"), "device_id"), need(m.str("device_name"), "device_name"), m.str("app_version")).json()
        "homecore/mobile/unregister" -> { mobile().unregister(principal.userId, principal.isAdmin, need(m.str("device_id"), "device_id")); JsonObject(emptyMap()) }
        "homecore/mobile/devices" -> JsonArray(mobile().devices(principal.userId, principal.isAdmin).map { it.json() })
        "homecore/mobile/update_location" -> {
            val loc = (m["location"] as? JsonObject) ?: m
            val lat = loc.strictNum("latitude") ?: loc.strictNum("lat") ?: throw Bad("invalid_format", "latitude is required")
            val lon = loc.strictNum("longitude") ?: loc.strictNum("lon") ?: throw Bad("invalid_format", "longitude is required")
            val applied = mobile().updateLocation(principal.userId, need(m.str("device_id"), "device_id"), lat, lon, loc.strictNum("accuracy") ?: 0.0, loc.strictInt("battery"))
            buildJsonObject { put("applied", applied) }
        }
        "homecore/mobile/notification_action" -> {
            mobile().actionPressed(principal.userId, need(m.str("device_id"), "device_id"), need(m.str("action"), "action"), need(m.str("notification_id"), "notification_id"))
            JsonObject(emptyMap())
        }

        "system_health/info" -> SystemHealth.info(ctx, ctx.startedAt, now)
        "repairs/list" -> if (!principal.isAdmin) throw Bad("unauthorized", "Admin access required") else JsonArray(ctx.repairs.list(ctx, now, ctx.startedAt).map { it.toJson() })
        "repairs/ignore" -> {
            if (!principal.isAdmin) throw Bad("unauthorized", "Admin access required")
            ctx.repairs.setIgnored(need(m.str("issue_id"), "issue_id"), m.bool("ignore") ?: true)
            JsonObject(emptyMap())
        }
        "update/info" -> ctx.updates?.toJson() ?: buildJsonObject { put("enabled", false); put("installed_version", ctx.version) }
        "update/configure" -> {
            val u = ctx.updates ?: throw Bad("not_supported", "Not available")
            u.configure(m.bool("enabled"), m.str("repo"))
            u.toJson()
        }
        "update/check" -> {
            val u = ctx.updates ?: throw Bad("not_supported", "Not available")
            u.check()
            u.toJson()
        }
        "homecore/wireguard/generate" -> {
            val r = WireGuard.generate(
                need(m.str("server_public_key"), "server_public_key"), need(m.str("endpoint"), "endpoint"), need(m.str("client_address"), "client_address"),
                m.str("allowed_ips") ?: "10.8.0.0/24", m.str("dns"), m.bool("preshared_key") ?: true,
            )
            buildJsonObject { put("client_config", r.clientConfig); put("server_peer", r.serverPeer); put("public_key", r.publicKey) }
        }
        else -> throw Bad("unknown_command", "Unknown command")
    }
}

private fun zoneOf(ctx: ServerContext, name: String?): TimeZone {
    if (name != null) return runCatching { TimeZone.of(name) }.getOrElse { throw Bad("invalid_format", "Invalid time_zone") }
    return ctx.automation?.location?.value?.zone ?: TimeZone.UTC
}

private fun com.homecore.server.notify.MobileDevice.json(): JsonObject = buildJsonObject {
    put("device_id", id); put("device_name", name); put("user_id", userId); put("tracker", tracker); put("app_version", appVersion); put("registered_at", registeredAt)
}

private fun com.homecore.server.recorder.StatRow.toJson(): JsonObject = buildJsonObject {
    put("start", startMs); put("end", endMs)
    put("mean", point.mean); put("min", point.min); put("max", point.max)
    put("state", point.state); put("sum", point.sum); put("change", change)
}

private fun com.homecore.smarthome.notify.PersistentNotification.toJson(): JsonObject = buildJsonObject {
    put("notification_id", id); put("title", title); put("message", message); put("created_at", createdAt)
}

private suspend fun DefaultWebSocketServerSession.logbookSubscribe(ctx: ServerContext, principal: Principal, id: Long, message: JsonObject, subscriptions: ConcurrentHashMap<Long, Job>): Boolean {
    if (!subscriptions.containsKey(id) && subscriptions.size >= MAX_SUBSCRIPTIONS_PER_CONNECTION) {
        reply(WsMessages.error(id, "too_many_subscriptions", "At most $MAX_SUBSCRIPTIONS_PER_CONNECTION subscriptions per connection"))
        return true
    }
    val ids = message.strings("entity_ids")?.toSet()
    val job = launch(start = CoroutineStart.UNDISPATCHED) {
        ctx.entities.bus.events.collect { event ->
            val entry = Logbook.fromStateChange(event) { ctx.canSeeEntity(principal, it) }
                ?: Logbook.fromEvent(event.type, event.data, Clock.System.now(), null)?.let { with(Logbook) { it.redacted { id -> ctx.canSeeEntity(principal, id) } } }
            if (entry != null && (entry.entityId == null || ctx.canSeeEntity(principal, entry.entityId!!)) && (ids == null || entry.entityId in ids)) {
                reply(buildJsonObject { put("id", id); put("type", "event"); put("event", entry.toJson()) })
            }
        }
    }
    subscriptions.put(id, job)?.cancel()
    reply(WsMessages.result(id))
    return true
}

private suspend fun DefaultWebSocketServerSession.mobileSubscribe(ctx: ServerContext, principal: Principal, id: Long, message: JsonObject, subscriptions: ConcurrentHashMap<Long, Job>): Boolean {
    val mobile = ctx.mobile
    if (mobile == null) { reply(WsMessages.error(id, "not_supported", "Mobile notifications are not available")); return true }
    if (!subscriptions.containsKey(id) && subscriptions.size >= MAX_SUBSCRIPTIONS_PER_CONNECTION) {
        reply(WsMessages.error(id, "too_many_subscriptions", "At most $MAX_SUBSCRIPTIONS_PER_CONNECTION subscriptions per connection"))
        return true
    }
    val flow = try {
        mobile.subscribe(principal.userId, need(message.str("device_id"), "device_id"))
    } catch (e: NotifyException) {
        reply(WsMessages.error(id, "invalid_format", e.message ?: "Request rejected")); return true
    } catch (e: Bad) {
        reply(WsMessages.error(id, e.code, e.message ?: "Request rejected")); return true
    }
    val job = launch(start = CoroutineStart.UNDISPATCHED) {
        flow.collect { payload -> reply(buildJsonObject { put("id", id); put("type", "event"); put("event", payload) }) }
    }
    subscriptions.put(id, job)?.cancel()
    reply(WsMessages.result(id))
    return true
}
