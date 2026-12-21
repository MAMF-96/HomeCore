package com.homecore.server.system

import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.storage.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.hours

/** What the update check knows. */
@Serializable
data class UpdateState(
    val enabled: Boolean = false,
    val repo: String = DEFAULT_REPO,
    val latestVersion: String? = null,
    val releaseUrl: String? = null,
    val title: String? = null,
    val summary: String? = null,
    val checkedAt: String? = null,
    val error: String? = null,
) {
    companion object { const val DEFAULT_REPO = "mamf-96/homecore" }
}

/**
 * The `update.homecore_server` entity: `on` when a newer release than [currentVersion] exists. Looking for releases
 * (`GET https://api.github.com/repos/<repo>/releases/latest`) is **off by default** and only an admin can turn it on: it
 * is the only thing in the server that calls out on its own, and it sends nothing but a generic `User-Agent`. HomeCore does
 * not update itself; the entity tells you and links the release notes.
 */
class UpdateChecker(
    private val runtime: EntityRuntime,
    private val store: KeyValueStore,
    private val http: HttpClient,
    private val currentVersion: String,
    private val now: () -> Instant = { kotlinx.datetime.Clock.System.now() },
    private val apiBase: String = "https://api.github.com",
) {
    private var state: UpdateState = store.read(KEY)?.let { runCatching { json.decodeFromString(UpdateState.serializer(), it) }.getOrNull() } ?: UpdateState()

    fun state(): UpdateState = state

    fun start(scope: CoroutineScope) {
        publish()
        scope.launch {
            while (true) {
                if (state.enabled) runCatching { check() }.onFailure { if (it is CancellationException) throw it }
                delay(24.hours)
            }
        }
    }

    fun configure(enabled: Boolean?, repo: String?) {
        if (repo != null && !REPO.matches(repo)) throw IllegalArgumentException("repo must look like owner/name")
        state = state.copy(enabled = enabled ?: state.enabled, repo = repo ?: state.repo)
        save()
        publish()
    }

    /** Asks GitHub for the latest release (when enabled) and updates the entity. Failures are kept in [UpdateState.error]. */
    suspend fun check(): UpdateState {
        if (!state.enabled) throw IllegalStateException("Update checks are turned off")
        state = try {
            val response = http.get("$apiBase/repos/${state.repo}/releases/latest") {
                header("Accept", "application/vnd.github+json")
                header("User-Agent", "HomeCore-update-check")
            }
            if (!response.status.isSuccess()) state.copy(checkedAt = now().toString(), error = "GitHub answered ${response.status.value}")
            else {
                val o = json.parseToJsonElement(response.bodyAsText()).jsonObject
                fun s(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val url = s("html_url")?.takeIf { it.startsWith("https://github.com/") }
                state.copy(latestVersion = s("tag_name")?.removePrefix("v")?.take(40), releaseUrl = url, title = s("name")?.take(120), summary = s("body")?.take(500), checkedAt = now().toString(), error = null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state.copy(checkedAt = now().toString(), error = "Could not reach GitHub (${e.javaClass.simpleName})")
        }
        save()
        publish()
        return state
    }

    private fun publish() {
        val latest = state.latestVersion
        val newer = latest != null && isNewer(latest, currentVersion)
        runtime.states.set("update.homecore_server", if (newer) "on" else "off", buildJsonObject {
            put("friendly_name", "HomeCore Server")
            put("installed_version", currentVersion)
            put("latest_version", latest ?: currentVersion)
            put("release_url", state.releaseUrl)
            put("title", state.title)
            put("release_summary", state.summary)
            put("auto_update", false)
            put("in_progress", false)
            put("update_check_enabled", state.enabled)
            put("checked_at", state.checkedAt)
            put("check_error", state.error)
            put("icon", "mdi:package-up")
        })
    }

    private fun save() { store.write(KEY, json.encodeToString(UpdateState.serializer(), state)) }

    fun toJson(): JsonObject = buildJsonObject {
        put("enabled", state.enabled); put("repo", state.repo); put("installed_version", currentVersion)
        put("latest_version", state.latestVersion); put("release_url", state.releaseUrl); put("checked_at", state.checkedAt); put("error", state.error)
        put("update_available", state.latestVersion?.let { isNewer(it, currentVersion) } ?: false)
    }

    companion object {
        const val KEY = "server.update_check"
        private val REPO = Regex("[A-Za-z0-9_.\\-]{1,39}/[A-Za-z0-9_.\\-]{1,100}")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** `1.10.0` is newer than `1.9.3`; pre-release suffixes (`-rc1`) rank below the release. */
        fun isNewer(candidate: String, current: String): Boolean {
            fun parts(v: String): Pair<List<Int>, Boolean> {
                val core = v.removePrefix("v").substringBefore('+')
                val pre = '-' in core
                return core.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 } to pre
            }
            val (a, aPre) = parts(candidate)
            val (b, bPre) = parts(current)
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return !aPre && bPre
        }
    }
}
