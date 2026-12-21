package com.homecore.server.notify

import com.homecore.server.api.Redaction
import com.homecore.smarthome.notify.NotificationCenter
import com.homecore.smarthome.notify.NotifyException
import com.homecore.smarthome.notify.NotifyMessage
import com.homecore.smarthome.notify.NotifySender
import com.homecore.smarthome.notify.notificationActions
import com.homecore.smarthome.storage.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A configured notify target. [options] depend on [kind]: `email`, `webhook`, `ntfy` or `telegram`. */
@Serializable
data class NotifyTargetConfig(val name: String, val kind: String, val options: Map<String, String> = emptyMap())

/**
 * Configured notification targets (e-mail over SMTP, webhook, ntfy, Telegram), kept in `server.notify_targets` and
 * registered as `notify.<name>` on the [center]. Secrets (SMTP password, tokens) never leave the server: [redacted]
 * replaces them with the [Redaction.REDACTED] marker and an upsert that sends the marker back keeps the stored value.
 */
class NotifyService(
    private val center: NotificationCenter,
    private val store: KeyValueStore,
    private val http: HttpClient,
    private val onWarning: (String) -> Unit = {},
) {
    private var targets: List<NotifyTargetConfig> = load()

    @Serializable private data class Doc(val version: Int = 1, val targets: List<NotifyTargetConfig> = emptyList(), @SerialName("default") val defaults: List<String> = emptyList())

    private var defaults: Set<String> = runCatching { store.read(KEY)?.let { json.decodeFromString(Doc.serializer(), it).defaults.toSet() } }.getOrNull().orEmpty()

    fun start() {
        targets.forEach { register(it) }
        center.setDefaultTargets(defaults)
    }

    fun list(): List<NotifyTargetConfig> = targets

    fun defaults(): Set<String> = defaults

    fun redacted(t: NotifyTargetConfig): JsonObject = buildJsonObject {
        put("name", t.name)
        put("kind", t.kind)
        put("options", JsonObject(t.options.mapValues { (k, v) -> JsonPrimitive(if (k in SECRET_KEYS && v.isNotEmpty()) Redaction.REDACTED else Redaction.string(v)) }))
        put("default", t.name in defaults)
    }

    /** Validates and saves [incoming] (merging redacted secrets with the stored target of the same name) and registers it. */
    fun upsert(incoming: NotifyTargetConfig, default: Boolean? = null): NotifyTargetConfig {
        if (!NAME.matches(incoming.name) || incoming.name.startsWith("mobile_app_") || incoming.name == "notify" || incoming.name == "persistent_notification") throw NotifyException("Invalid target name")
        if (incoming.kind !in KINDS) throw NotifyException("kind must be one of ${KINDS.joinToString()}")
        if (incoming.options.size > 20 || incoming.options.any { (k, v) -> k.length > 40 || v.length > 2048 }) throw NotifyException("Invalid options")
        val old = targets.firstOrNull { it.name == incoming.name }
        // A value that is what the list showed (the redacted form of the stored one, e.g. a URL with `token=REDACTED`) means
        // "unchanged": the stored value stays. The placeholder itself is never stored.
        val merged = incoming.copy(options = incoming.options.mapValues { (k, v) ->
            val stored = old?.options?.get(k)
            when {
                stored != null && v == Redaction.REDACTED && k in SECRET_KEYS -> stored
                stored != null && v != stored && v == Redaction.string(stored) -> stored
                else -> v
            }
        })
        merged.options.forEach { (k, v) -> if (v == Redaction.REDACTED || "=${Redaction.REDACTED}" in v || "private-${Redaction.REDACTED}" in v) throw NotifyException("Option '$k' holds the redacted placeholder instead of a value") }
        validate(merged)
        synchronized(this) {
            targets = targets.filter { it.name != merged.name } + merged
            if (default != null) defaults = if (default) defaults + merged.name else defaults - merged.name
            save()
        }
        register(merged)
        center.setDefaultTargets(defaults)
        return merged
    }

    fun delete(name: String): Boolean {
        val had = synchronized(this) {
            val h = targets.any { it.name == name }
            targets = targets.filter { it.name != name }
            defaults = defaults - name
            if (h) save()
            h
        }
        if (had) { center.removeTarget(name); center.setDefaultTargets(defaults) }
        return had
    }

    /** Sends a test message to [name] and returns normally, or throws [NotifyException] with a redacted reason. */
    suspend fun test(name: String) {
        center.send(name, NotifyMessage("HomeCore", "Test notification from HomeCore"))
    }

    private fun register(t: NotifyTargetConfig) {
        center.registerTarget(t.name) { m -> deliver(t, m) }
    }

    private fun validate(t: NotifyTargetConfig) {
        val o = t.options
        when (t.kind) {
            "email" -> {
                if (o["host"].isNullOrBlank()) throw NotifyException("host is required")
                if ((o["port"]?.toIntOrNull() ?: 587) !in 1..65535) throw NotifyException("Invalid port")
                if (o["security"] != null && o["security"] !in setOf("starttls", "ssl", "none")) throw NotifyException("security must be starttls, ssl or none")
                if (o["from"].isNullOrBlank() || o["to"].isNullOrBlank()) throw NotifyException("from and to are required")
            }
            "webhook" -> {
                if (!isHttp(o["url"])) throw NotifyException("url must be an http(s) address")
                requireSecureTransport(o["url"]!!, carriesAuth = !o["token"].isNullOrBlank() || hasUserInfoOrSecret(o["url"]!!), what = "url")
            }
            "ntfy" -> {
                if (o["topic"].isNullOrBlank() || !Regex("[A-Za-z0-9_\\-]{1,64}").matches(o["topic"]!!)) throw NotifyException("topic is required")
                if (o["server"] != null && !isHttp(o["server"])) throw NotifyException("server must be an http(s) address")
                o["server"]?.let { requireSecureTransport(it, carriesAuth = !o["token"].isNullOrBlank(), what = "server") }
            }
            "telegram" -> {
                if (o["bot_token"].isNullOrBlank() || o["chat_id"].isNullOrBlank()) throw NotifyException("bot_token and chat_id are required")
                // The bot token is part of the request path: it always needs https.
                o["api_url"]?.takeIf { it.isNotBlank() }?.let {
                    if (!isHttp(it)) throw NotifyException("api_url must be an https address")
                    requireSecureTransport(it, carriesAuth = true, what = "api_url")
                }
            }
        }
    }

    private fun hasUserInfoOrSecret(url: String): Boolean = Redaction.string(url) != url

    /** https is required whenever a credential goes along; plain http is accepted only for a private LAN host without one. */
    private fun requireSecureTransport(url: String, carriesAuth: Boolean, what: String) {
        if (url.startsWith("https://", ignoreCase = true)) return
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.removePrefix("[")?.removeSuffix("]")
        if (carriesAuth) throw NotifyException("$what must use https because it carries a credential")
        if (host == null || !(com.homecore.server.api.isLanAddress(host) || host.endsWith(".local", ignoreCase = true))) throw NotifyException("$what must use https (plain http is only allowed for a host on the local network)")
    }

    private fun isHttp(u: String?) = u != null && (u.startsWith("http://") || u.startsWith("https://")) && u.length < 2048 && '\n' !in u && '\r' !in u

    private suspend fun deliver(t: NotifyTargetConfig, m: NotifyMessage) {
        try {
            when (t.kind) {
                "email" -> sendEmail(t, m)
                "webhook" -> post(t.options.getValue("url"), buildJsonObject {
                    put("title", m.title); put("message", m.message); put("data", m.data)
                }.toString(), ContentType.Application.Json, t.options["token"]?.takeIf { it.isNotBlank() }?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty())
                "ntfy" -> {
                    val base = (t.options["server"] ?: "https://ntfy.sh").trimEnd('/')
                    val headers = LinkedHashMap<String, String>()
                    m.title?.let { headers["Title"] = ascii(it) }
                    (m.data["priority"] as? JsonPrimitive)?.content?.takeIf { it in setOf("min", "low", "default", "high", "max", "urgent") }?.let { headers["Priority"] = it }
                    (m.data["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { s -> Regex("[A-Za-z0-9_\\-]{1,32}").matches(s) } }?.takeIf { it.isNotEmpty() }?.let { headers["Tags"] = it.joinToString(",") }
                    t.options["token"]?.takeIf { it.isNotBlank() }?.let { headers["Authorization"] = "Bearer $it" }
                    post("$base/${t.options.getValue("topic")}", m.message, ContentType.Text.Plain, headers)
                }
                "telegram" -> {
                    val api = (t.options["api_url"] ?: "https://api.telegram.org").trimEnd('/')
                    val text = listOfNotNull(m.title, m.message).joinToString("\n")
                    post("$api/bot${t.options.getValue("bot_token")}/sendMessage", buildJsonObject { put("chat_id", t.options.getValue("chat_id")); put("text", text.take(4096)) }.toString(), ContentType.Application.Json, emptyMap())
                }
            }
        } catch (e: NotifyException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = if (e is SmtpException) e.message else e.javaClass.simpleName
            onWarning("Notify target '${t.name}' failed: $reason")
            throw NotifyException("Delivery to '${t.name}' failed: ${Redaction.string(reason ?: "error")}")
        }
    }

    private suspend fun post(url: String, body: String, type: ContentType, headers: Map<String, String>) {
        val response = http.post(url) {
            contentType(type)
            headers.forEach { (k, v) -> header(k, v) }
            setBody(body)
        }
        if (!response.status.isSuccess()) {
            response.bodyAsText() // drain
            throw NotifyException("The server answered ${response.status.value}")
        }
    }

    private suspend fun sendEmail(t: NotifyTargetConfig, m: NotifyMessage) {
        val o = t.options
        val settings = SmtpSettings(
            host = o.getValue("host"),
            port = o["port"]?.toIntOrNull() ?: 587,
            security = when (o["security"]) { "ssl" -> SmtpSecurity.SSL; "none" -> SmtpSecurity.NONE; else -> SmtpSecurity.STARTTLS },
            username = o["username"]?.takeIf { it.isNotBlank() },
            password = o["password"],
            from = o.getValue("from"),
            to = o.getValue("to").split(',').map { it.trim() }.filter { it.isNotEmpty() },
        )
        withContext(Dispatchers.IO) { SmtpClient.send(settings, m.title ?: "HomeCore notification", m.message) }
    }

    private fun ascii(s: String) = s.filter { it.code in 32..126 }.take(200)

    private fun load(): List<NotifyTargetConfig> =
        store.read(KEY)?.let { runCatching { json.decodeFromString(Doc.serializer(), it).targets }.getOrNull() }.orEmpty()

    private fun save() { store.write(KEY, json.encodeToString(Doc.serializer(), Doc(targets = targets, defaults = defaults.toList()))) }

    companion object {
        const val KEY = "server.notify_targets"
        val KINDS = setOf("email", "webhook", "ntfy", "telegram")
        val SECRET_KEYS = setOf("password", "token", "bot_token")
        private val NAME = Regex("[a-z0-9_]{1,40}")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

/** The actions a push carries, as JSON for the phone. */
internal fun NotifyMessage.actionsJson(): JsonArray = JsonArray(data.notificationActions().map { (a, t) -> buildJsonObject { put("action", a); put("title", t) } })
