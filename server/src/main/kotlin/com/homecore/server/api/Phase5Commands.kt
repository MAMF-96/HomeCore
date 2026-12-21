package com.homecore.server.api

import com.homecore.server.ServerContext
import com.homecore.server.auth.Principal
import com.homecore.server.media.MediaException
import com.homecore.smarthome.assist.AssistCaller
import com.homecore.smarthome.assist.AutomationSuggestions
import com.homecore.smarthome.assist.FeatureApi
import com.homecore.smarthome.assist.PcmAudio
import com.homecore.smarthome.assist.StateRecord
import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.automation.SunCalc
import com.homecore.smarthome.plugins.PluginException
import com.homecore.smarthome.system.Caller
import com.homecore.smarthome.system.SystemApiException
import io.ktor.server.websocket.DefaultWebSocketServerSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.days

/** Phase 5 commands only admins may run (plugins, suggestions, repairs fixes; FeatureApi enforces its own admin set). */
val PHASE5_ADMIN_COMMANDS = setOf(
    "homecore/plugins/list", "homecore/plugins/install", "homecore/plugins/uninstall", "homecore/plugins/enable",
    "homecore/plugins/keys/list", "homecore/plugins/keys/add", "homecore/plugins/keys/remove",
    "homecore/plugins/catalog/get", "homecore/plugins/catalog/set", "homecore/plugins/catalog/refresh", "homecore/plugins/catalog/install",
    "homecore/plugins/inspect",
    "homecore/suggestions/list", "homecore/suggestions/dismiss", "repairs/fix",
) + FeatureApi.ADMIN

private val PHASE5_COMMANDS = PHASE5_ADMIN_COMMANDS + FeatureApi.COMMANDS + setOf(
    "assist_pipeline/run", "assist_pipeline/pipeline/list",
    "media_player/browse_media", "media_source/browse_media", "media_source/resolve_media",
    "homecore/plugins/cards",
)

private class P5Bad(val code: String, message: String) : Exception(message)

private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.b(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull

/** The permissions the admin approved (`accepted_permissions`); a plugin is installed only with exactly its own list. */
private fun acceptedPermissions(m: JsonObject): Set<String> =
    (m["accepted_permissions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet()
        ?: throw P5Bad("consent_required", "The permissions the plugin asks for must be approved first (accepted_permissions)")
private fun need(m: JsonObject, k: String): String = m.s(k)?.takeIf { it.isNotBlank() } ?: throw P5Bad("invalid_format", "$k is required")

private val log5 = org.slf4j.LoggerFactory.getLogger("homecore.server.phase5")

/** Largest PCM upload for `assist_pipeline/run` (about 60 s of 16 kHz mono 16-bit). */
private const val MAX_PIPELINE_AUDIO = 2 * 1024 * 1024

/** Answers a Phase 5 command; false when [type] is not one of them. */
internal suspend fun DefaultWebSocketServerSession.handlePhase5Command(
    ctx: ServerContext,
    principal: Principal,
    id: Long,
    type: String,
    message: JsonObject,
    subscriptions: ConcurrentHashMap<Long, Job>,
): Boolean {
    if (type !in PHASE5_COMMANDS) return false
    if (type in PHASE5_ADMIN_COMMANDS && !principal.isAdmin) {
        reply(WsMessages.error(id, "unauthorized", "Admin access required"))
        return true
    }
    try {
        if (type == "assist_pipeline/run") return runPipeline(ctx, principal, id, message, subscriptions)
        reply(WsMessages.result(id, phase5(ctx, principal, type, message)))
    } catch (e: CancellationException) {
        throw e
    } catch (e: P5Bad) {
        reply(WsMessages.error(id, e.code, e.message ?: "Request rejected"))
    } catch (e: SystemApiException) {
        reply(WsMessages.error(id, e.code, e.message ?: "Request rejected"))
    } catch (e: PluginException) {
        reply(WsMessages.error(id, e.code, e.message ?: "Request rejected"))
    } catch (e: MediaException) {
        reply(WsMessages.error(id, e.code, e.message ?: "Request rejected"))
    } catch (e: ConfigException) {
        reply(WsMessages.error(id, "invalid_format", e.message ?: "Invalid request"))
    } catch (e: IllegalArgumentException) {
        reply(WsMessages.error(id, "invalid_format", e.message ?: "Invalid request"))
    } catch (e: Exception) {
        log5.warn("Command {} failed: {}", type, e.javaClass.simpleName)
        reply(WsMessages.error(id, "failed", Redaction.string(e.message ?: "Request failed").take(200)))
    }
    return true
}

private suspend fun phase5(ctx: ServerContext, principal: Principal, type: String, m: JsonObject): JsonElement {
    val sys = ctx.automation ?: throw P5Bad("not_supported", "Not available on this server")
    if (type in FeatureApi.COMMANDS) {
        return sys.features.handle(type, m, Caller(principal.isAdmin, principal.userId)) { d, s -> ctx.mayCallService(principal, d, s) }
            ?: throw P5Bad("unknown_command", "Unknown command")
    }
    fun plugins() = ctx.plugins ?: throw P5Bad("not_supported", "Plugins are not available on this server")
    fun media() = ctx.media ?: throw P5Bad("not_supported", "Media browsing is not available on this server")
    return when (type) {
        "assist_pipeline/pipeline/list" -> buildJsonObject {
            val s = sys.assist.settings.value
            put("preferred_pipeline", "homecore")
            put("pipelines", JsonArray(listOf(buildJsonObject {
                put("id", "homecore"); put("name", "HomeCore"); put("language", s.defaultLanguage)
                put("conversation_engine", "homecore"); put("conversation_language", s.defaultLanguage)
                put("stt_engine", if (s.stt != null) "wyoming" else null); put("tts_engine", if (s.tts != null) "wyoming" else null)
                put("tts_voice", s.tts?.voice)
            })))
        }

        // -------------------------------------------------------------- media
        "media_player/browse_media" -> {
            val entityId = need(m, "entity_id")
            if (!entityId.startsWith("media_player.") || ctx.entities.states.get(entityId) == null) throw P5Bad("not_found", "Unknown media player")
            media().browse(m.s("media_content_id"))
        }
        "media_source/browse_media" -> media().browse(m.s("media_content_id"))
        "media_source/resolve_media" -> {
            val (path, mime) = media().resolve(need(m, "media_content_id"))
            buildJsonObject { put("url", path); put("mime_type", mime); put("expires_in", 300) }
        }

        // -------------------------------------------------------------- plugins
        "homecore/plugins/list" -> buildJsonObject {
            val p = plugins()
            put("plugins", JsonArray(p.installed().map { p.toJson(it) }))
            put("command_line_allowed", ctx.allowCommandLine)
        }
        "homecore/plugins/cards" -> buildJsonObject {
            val p = ctx.plugins
            put("cards", JsonArray(p?.installed().orEmpty().filter { it.enabled }.flatMap { ip ->
                val j = p!!.toJson(ip)
                (j["cards"] as? JsonArray).orEmpty().map { c -> JsonObject((c as JsonObject) + ("plugin" to JsonPrimitive(ip.id))) }
            }))
        }
        "homecore/plugins/install" -> {
            val text = need(m, "manifest")
            if (text.length > com.homecore.smarthome.plugins.PluginManifest.MAX_TEXT) throw P5Bad("invalid_format", "The manifest is too large")
            plugins().let { p -> p.toJson(p.install(text, m.s("signature")?.takeIf { it.isNotBlank() }, m.b("allow_unsigned") == true, acceptedPermissions(m))) }
        }
        "homecore/plugins/inspect" -> plugins().let { p ->
            m.s("catalog_id")?.let { p.inspectCatalog(it) } ?: p.inspect(need(m, "manifest"))
        }
        "homecore/plugins/uninstall" -> { plugins().uninstall(need(m, "plugin_id")); JsonObject(emptyMap()) }
        "homecore/plugins/enable" -> plugins().let { p -> p.toJson(p.setEnabled(need(m, "plugin_id"), m.b("enabled") ?: true)) }
        "homecore/plugins/keys/list" -> buildJsonObject {
            // Public keys are not secret, but only a short fingerprint is needed to recognise them.
            put("keys", JsonArray(plugins().trustedKeys().map { (n, k) -> buildJsonObject { put("name", n); put("fingerprint", fingerprint(k)) } }))
        }
        "homecore/plugins/keys/add" -> {
            val ids = (m["plugin_ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: throw P5Bad("invalid_format", "plugin_ids is required: the plugin ids this key may sign")
            plugins().trustKey(need(m, "name"), need(m, "public_key"), ids); JsonObject(emptyMap())
        }
        "homecore/plugins/keys/remove" -> { plugins().untrustKey(need(m, "name")); JsonObject(emptyMap()) }
        "homecore/plugins/catalog/get" -> buildJsonObject { put("url", plugins().catalogUrl()); put("plugins", JsonArray(plugins().catalog())) }
        "homecore/plugins/catalog/set" -> { plugins().setCatalogUrl(m.s("url")); JsonObject(emptyMap()) }
        "homecore/plugins/catalog/refresh" -> buildJsonObject { put("plugins", JsonArray(plugins().refreshCatalog())) }
        "homecore/plugins/catalog/install" -> plugins().let { p -> p.toJson(p.installFromCatalog(need(m, "plugin_id"), acceptedPermissions(m))) }

        // -------------------------------------------------------------- suggestions
        "homecore/suggestions/list" -> suggestions(ctx, sys)
        "homecore/suggestions/dismiss" -> {
            val sid = need(m, "suggestion_id").take(200)
            val doc = dismissed(ctx)
            ctx.store?.write(SUGGESTIONS_KEY, Json.encodeToString(Dismissed.serializer(), Dismissed((doc.ids + sid).takeLast(500))))
            JsonObject(emptyMap())
        }

        // -------------------------------------------------------------- repairs
        "repairs/fix" -> {
            val issue = need(m, "issue_id")
            val action = m.s("action") ?: "retry"
            val hub = ctx.hub ?: throw P5Bad("not_supported", "No hub")
            if (!issue.startsWith("integration_failed:")) throw P5Bad("not_supported", "This issue has no automatic fix")
            val integrationId = issue.removePrefix("integration_failed:")
            if (hub.integrationConfigs().none { it.id == integrationId }) throw P5Bad("not_found", "Unknown integration")
            when (action) {
                "retry" -> { hub.setIntegrationEnabled(integrationId, false); hub.setIntegrationEnabled(integrationId, true) }
                "disable" -> hub.setIntegrationEnabled(integrationId, false)
                else -> throw P5Bad("invalid_format", "action must be retry or disable")
            }
            buildJsonObject { put("fixed", true); put("action", action) }
        }
        else -> throw P5Bad("unknown_command", "Unknown command")
    }
}

@Serializable
private data class Dismissed(val ids: List<String> = emptyList())

private const val SUGGESTIONS_KEY = "server.suggestions"

private fun dismissed(ctx: ServerContext): Dismissed =
    ctx.store?.read(SUGGESTIONS_KEY)?.let { runCatching { Json.decodeFromString(Dismissed.serializer(), it) }.getOrNull() } ?: Dismissed()

/** Suggestions from the last 14 days of the recorder (needs it; empty otherwise). */
private suspend fun suggestions(ctx: ServerContext, sys: com.homecore.smarthome.automation.AutomationSystem): JsonObject {
    val recorder = ctx.recorder ?: return buildJsonObject { put("suggestions", JsonArray(emptyList())); put("recorder", false) }
    val now = Clock.System.now()
    val domains = setOf("light", "switch", "cover", "fan", "media_player", "climate", "lock", "input_boolean", "person")
    val ids = ctx.states().map { it.entityId }.filter { it.substringBefore('.') in domains }
    val history = if (ids.isEmpty()) emptyMap() else recorder.statesDuring(now - 14.days, now, ids, includeStartState = true, noAttributes = true)
    val records = history.values.flatten().map { StateRecord(it.entityId, it.state, it.lastChanged) }
    val loc = sys.location.value
    val engine = AutomationSuggestions(
        sys.env.timeZone,
        sunTimes = { day ->
            if (!loc.hasCoordinates) null to null
            else SunCalc.event(day, loc.latitude!!, loc.longitude!!, sys.env.timeZone, sunrise = false) to SunCalc.event(day, loc.latitude!!, loc.longitude!!, sys.env.timeZone, sunrise = true)
        },
        names = { id -> (ctx.entities.states.get(id)?.attributes?.get("friendly_name") as? JsonPrimitive)?.contentOrNull ?: id },
    )
    val used = sys.automations.configs().flatMap { cfg -> Regex("[a-z_]+\\.[a-z0-9_]+").findAll(cfg.toString()).map { it.value }.toList() }.toSet()
    val list = engine.suggest(records, now, used, dismissed(ctx).ids.toSet())
    return buildJsonObject { put("suggestions", JsonArray(list.map { it.toJson() })); put("recorder", true) }
}

private fun fingerprint(key: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(key.trim().toByteArray()).take(8).joinToString("") { "%02x".format(it) }

/**
 * `assist_pipeline/run`: answers `result` first, then streams the pipeline events as `event` messages on this id
 * (HA shape `{type, data, timestamp}`). Audio (16 kHz, 16-bit mono PCM, base64 in `input.audio`) is a HomeCore
 * extension for clients without HA's binary handler.
 */
private suspend fun DefaultWebSocketServerSession.runPipeline(
    ctx: ServerContext,
    principal: Principal,
    id: Long,
    m: JsonObject,
    subscriptions: ConcurrentHashMap<Long, Job>,
): Boolean {
    val sys = ctx.automation ?: throw P5Bad("not_supported", "Not available on this server")
    val input = m["input"] as? JsonObject ?: JsonObject(emptyMap())
    val start = m.s("start_stage") ?: "intent"
    val end = m.s("end_stage") ?: "intent"
    if (start !in setOf("stt", "intent") || end !in setOf("intent", "tts")) throw P5Bad("invalid_format", "start_stage must be stt or intent, end_stage intent or tts")
    val audio = input.s("audio")?.let { b64 ->
        if (b64.length > MAX_PIPELINE_AUDIO * 4 / 3 + 4) throw P5Bad("invalid_format", "Audio is too long")
        val pcm = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: throw P5Bad("invalid_format", "audio must be base64")
        PcmAudio((input["sample_rate"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 16_000, 2, 1, pcm)
    }
    reply(WsMessages.result(id, null))
    val caller = AssistCaller(principal.userId, principal.isAdmin) { d, s -> ctx.mayCallService(principal, d, s) }
    val job = launch {
        sys.assist.runPipeline(
            start, end, input.s("text"), audio, m.s("language"), m.s("conversation_id"), caller,
            emit = { t, data ->
                reply(buildJsonObject {
                    put("id", id); put("type", "event")
                    put("event", buildJsonObject { put("type", t); put("data", data); put("timestamp", Clock.System.now().toString()) })
                })
            },
            ttsUrl = { pcm ->
                val media = ctx.media ?: throw IllegalStateException("No media source to serve speech")
                val (path, _) = media.resolve(media.putSpeech(pcm.toWav()))
                path
            },
        )
        subscriptions.remove(id)
    }
    subscriptions[id] = job
    return true
}
