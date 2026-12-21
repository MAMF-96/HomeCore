package com.homecore.server.plugins

import com.homecore.smarthome.assist.ConversationAgent
import com.homecore.smarthome.assist.CustomSentences
import com.homecore.smarthome.automation.AutomationSystem
import com.homecore.smarthome.dashboard.DashboardStore
import com.homecore.smarthome.dashboard.Lovelace
import com.homecore.smarthome.plugins.PluginException
import com.homecore.smarthome.plugins.PluginManifest
import com.homecore.smarthome.plugins.PluginPermissions
import com.homecore.smarthome.storage.KeyValueStore
import com.homecore.smarthome.template.jsonToValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Duration
import java.util.Base64

/** A plugin as installed: its manifest text (the signed bytes), where it came from and what it created. */
@Serializable
data class InstalledPlugin(
    val id: String,
    val version: String,
    val manifest: String,
    val enabled: Boolean = true,
    /** Name of the trusted key that signed it; null = unsigned local import (allowed only when an admin asked for it). */
    val signedBy: String? = null,
    /** The base64 Ed25519 signature the plugin was installed with; checked again on every start. */
    val signature: String? = null,
    val installedAt: String,
    val applied: Applied = Applied(),
) {
    @Serializable
    data class Applied(
        val blueprints: List<String> = emptyList(),
        val dashboards: List<String> = emptyList(),
        /** The title each dashboard in [dashboards] was created with: uninstall only removes a dashboard it still matches. */
        val dashboardTitles: List<String> = emptyList(),
        val templateHelpers: List<String> = emptyList(),
        val virtualEntities: List<String> = emptyList(),
        val sentences: List<CustomSentences> = emptyList(),
        val sensors: List<String> = emptyList(),
    )
}

@Serializable
private data class PluginState(
    val plugins: List<InstalledPlugin> = emptyList(),
    /** Trusted publisher keys: name → base64 Ed25519 public key (raw 32 bytes or X.509). */
    val trustedKeys: Map<String, String> = emptyMap(),
    /** Plugin ids each trusted key may sign. A key without an entry signs nothing. */
    val keyScopes: Map<String, List<String>> = emptyMap(),
    /** Catalog index URL; null = the catalog is off (the default). */
    val catalogUrl: String? = null,
)

/**
 * Declarative plugins: no code is loaded, a plugin only contributes data that HomeCore already knows how to run
 * (blueprints, dashboards, card configs, template sensors, virtual entities, Assist sentences, REST polling and,
 * when the server operator enables it, command-line sensors). Every section needs its permission in the manifest
 * ([PluginManifest.validate]); everything a plugin created is recorded and removed on disable/uninstall.
 *
 * Trust: a plugin must carry an Ed25519 signature by a key an admin trusted, unless an admin imports a local file and
 * explicitly allows an unsigned plugin. Catalog installs are always signed.
 */
class PluginService(
    private val store: KeyValueStore,
    private val automation: AutomationSystem,
    private val dashboards: DashboardStore?,
    /** `HOMECORE_ALLOW_COMMAND_LINE=1`: command-line sensors may run. Off by default. */
    private val allowCommandLine: Boolean = false,
    private val fetch: suspend (url: String, maxBytes: Int) -> ByteArray = ::httpsGet,
    private val log: (String) -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()
    private var state: PluginState = load()
    private var scope: CoroutineScope? = null
    private val pollers = HashMap<String, List<Job>>()
    @Volatile private var catalog: List<JsonObject> = emptyList()

    private fun load(): PluginState = store.read(KEY)?.let { runCatching { json.decodeFromString(PluginState.serializer(), it) }.getOrNull() } ?: PluginState()
    private fun save() = store.write(KEY, json.encodeToString(PluginState.serializer(), state))

    fun installed(): List<InstalledPlugin> = state.plugins

    /**
     * Starts the pollers of enabled plugins (their entities were restored with the rest of the hub). A signed plugin is
     * verified again first: if its key was untrusted, or its signature no longer checks, it is disabled.
     */
    suspend fun start(scope: CoroutineScope) = mutex.withLock {
        this.scope = scope
        var changed = false
        for (p in state.plugins.toList()) {
            if (!p.enabled) continue
            val still = p.signedBy == null || (p.signature != null && verify(p.manifest.encodeToByteArray(), p.signature, p.id) == p.signedBy)
            if (!still) {
                log("Plugin ${p.id} disabled: its signature no longer checks against a trusted key")
                unapply(p)
                replace(p.copy(enabled = false, applied = InstalledPlugin.Applied()))
                changed = true
                continue
            }
            runCatching { startPollers(PluginManifest.parse(p.manifest)) }.onFailure { log("Plugin ${p.id}: ${it.message}") }
        }
        if (changed) save()
    }

    fun stop() {
        pollers.values.flatten().forEach { it.cancel() }
        pollers.clear()
    }

    // ------------------------------------------------------------------ trust

    fun trustedKeys(): Map<String, String> = state.trustedKeys

    /**
     * Trusts a publisher key for the plugin ids in [pluginIds] only: the key cannot sign any other plugin.
     */
    suspend fun trustKey(name: String, key: String, pluginIds: List<String>) = mutex.withLock {
        if (!Regex("^[A-Za-z0-9 _.-]{1,60}$").matches(name)) throw PluginException("invalid_format", "Invalid key name")
        publicKey(key) ?: throw PluginException("invalid_format", "Not an Ed25519 public key")
        if (pluginIds.isEmpty() || pluginIds.size > 50) throw PluginException("invalid_format", "A key must be bound to 1 to 50 plugin ids")
        for (id in pluginIds) if (!PluginManifest.ID.matches(id)) throw PluginException("invalid_format", "Invalid plugin id '$id'")
        state = state.copy(
            trustedKeys = state.trustedKeys + (name to key.trim()),
            keyScopes = state.keyScopes + (name to pluginIds.distinct()),
        )
        save()
    }

    /** Removes a trusted key and disables every installed plugin it signed. */
    suspend fun untrustKey(name: String) = mutex.withLock {
        state = state.copy(trustedKeys = state.trustedKeys - name, keyScopes = state.keyScopes - name)
        for (p in state.plugins.filter { it.signedBy == name && it.enabled }) {
            unapply(p)
            replace(p.copy(enabled = false, applied = InstalledPlugin.Applied()))
            log("Plugin ${p.id} disabled: its signing key was removed")
        }
        save()
    }

    /**
     * The name of the trusted key that signed [bytes] with [signatureB64] and is bound to [pluginId]; null when none
     * does. A key bound to other plugin ids never counts.
     */
    fun verify(bytes: ByteArray, signatureB64: String, pluginId: String): String? {
        val sig = runCatching { Base64.getDecoder().decode(signatureB64.trim()) }.getOrNull() ?: return null
        if (sig.size != 64) return null
        return state.trustedKeys.entries.firstOrNull { (name, k) ->
            pluginId in state.keyScopes[name].orEmpty() && run {
                val pk = publicKey(k) ?: return@run false
                runCatching { Signature.getInstance("Ed25519").run { initVerify(pk); update(bytes); verify(sig) } }.getOrDefault(false)
            }
        }?.key
    }

    private fun replace(p: InstalledPlugin) {
        state = state.copy(plugins = state.plugins.map { if (it.id == p.id) p else it })
    }

    // ------------------------------------------------------------------ install / update / remove

    /**
     * Installs or updates from manifest [text]. [accepted] must be exactly the permissions the manifest asks for: the
     * admin has seen them and approved them (an update that asks for more needs a new approval the same way). With
     * [signature], it must verify against a key bound to this plugin id; without one the plugin is installed only when
     * [allowUnsigned] (a deliberate admin choice for a local file).
     *
     * An update first takes the old version down (its items share names with the new ones), applies the new one, and
     * if that fails puts the old one back, so the stored state always matches what is running.
     */
    suspend fun install(text: String, signature: String?, allowUnsigned: Boolean, accepted: Set<String>): InstalledPlugin = mutex.withLock {
        val manifest = PluginManifest.parse(text).also { it.validate() }
        if (accepted != manifest.permissions.toSet()) {
            throw PluginException("consent_required", "Approve exactly the permissions the plugin asks for: ${manifest.permissions.joinToString(", ")}")
        }
        val signer = when {
            signature != null -> verify(text.encodeToByteArray(), signature, manifest.id)
                ?: throw PluginException("bad_signature", "The signature does not match a publisher key trusted for this plugin")
            allowUnsigned -> null
            else -> throw PluginException("unsigned", "The plugin is not signed; allow unsigned plugins to import it")
        }
        if (PluginPermissions.COMMAND_LINE in manifest.permissions && !allowCommandLine) {
            throw PluginException("not_allowed", "This plugin runs commands on the server; the server operator has not allowed command_line plugins")
        }
        val previous = state.plugins.firstOrNull { it.id == manifest.id }
        if (previous != null && PluginManifest.older(manifest.version, previous.version)) throw PluginException("downgrade", "Version ${manifest.version} is older than the installed ${previous.version}")
        if (state.plugins.size >= MAX_PLUGINS && previous == null) throw PluginException("limit", "At most $MAX_PLUGINS plugins")
        val enabled = previous?.enabled ?: true
        previous?.let { unapply(it) }
        val applied = try {
            if (enabled) apply(manifest) else InstalledPlugin.Applied()
        } catch (e: Exception) {
            if (previous != null && previous.enabled) restorePrevious(previous)
            throw e
        }
        val record = InstalledPlugin(manifest.id, manifest.version, text, enabled, signer, signature, Clock.System.now().toString(), applied)
        state = state.copy(plugins = state.plugins.filterNot { it.id == manifest.id } + record); save()
        refreshUpdateEntity(record)
        record
    }

    /** Puts an update's previous version back after the new one failed to apply; the stored record keeps what runs. */
    private suspend fun restorePrevious(previous: InstalledPlugin) {
        val restored = runCatching { apply(PluginManifest.parse(previous.manifest)) }
            .onFailure { log("Plugin ${previous.id}: the previous version could not be restored") }.getOrNull() ?: return
        replace(previous.copy(applied = restored))
        save()
    }

    suspend fun setEnabled(id: String, enabled: Boolean): InstalledPlugin = mutex.withLock {
        val p = state.plugins.firstOrNull { it.id == id } ?: throw PluginException("not_found", "Plugin '$id' is not installed")
        if (p.enabled == enabled) return@withLock p
        val manifest = PluginManifest.parse(p.manifest)
        if (enabled && PluginPermissions.COMMAND_LINE in manifest.permissions && !allowCommandLine) throw PluginException("not_allowed", "command_line plugins are not allowed on this server")
        val next = if (enabled) p.copy(enabled = true, applied = apply(manifest)) else { unapply(p); p.copy(enabled = false, applied = InstalledPlugin.Applied()) }
        replace(next); save()
        next
    }

    suspend fun uninstall(id: String) = mutex.withLock {
        val p = state.plugins.firstOrNull { it.id == id } ?: throw PluginException("not_found", "Plugin '$id' is not installed")
        unapply(p)
        automation.runtime.states.remove(updateEntityId(id))
        state = state.copy(plugins = state.plugins.filterNot { it.id == id }); save()
    }

    private suspend fun apply(m: PluginManifest): InstalledPlugin.Applied {
        val created = InstalledPlugin.Applied().let { a ->
            var acc = a
            try {
                m.section("blueprints").forEachIndexed { i, b ->
                    val raw = (b["blueprint"] as? JsonObject)?.let { JsonObject(mapOf("blueprint" to it) + (b - "blueprint" - "yaml" - "file")) }
                        ?: (com.homecore.smarthome.yaml.Yaml.parseAny((b["yaml"] as JsonPrimitive).content) as? JsonObject)
                        ?: throw PluginException("invalid_format", "Blueprint ${i + 1} is not a mapping")
                    val path = "plugins/${m.id}/${(b["file"] as? JsonPrimitive)?.contentOrNull?.let(::slug) ?: "blueprint_${i + 1}"}.yaml"
                    automation.blueprints.save(raw, path, overwrite = true)
                    acc = acc.copy(blueprints = acc.blueprints + path)
                }
                m.section("dashboards").forEach { d ->
                    val store = dashboards ?: throw PluginException("not_supported", "Dashboards are not available")
                    val path = (d["url_path"] as JsonPrimitive).content
                    // Never take over a dashboard the plugin did not create (another plugin's, or one an admin made).
                    if (store.get(path) != null) throw PluginException("conflict", "A dashboard with url_path '$path' already exists")
                    val title = (d["title"] as? JsonPrimitive)?.contentOrNull ?: m.name
                    store.create(path, title, (d["icon"] as? JsonPrimitive)?.contentOrNull, requireAdmin = false)
                    acc = acc.copy(dashboards = acc.dashboards + path, dashboardTitles = acc.dashboardTitles + title)
                    store.saveConfig(path, Lovelace.parse(d["config"]!!).config)
                }
                m.section("template_entities").forEach { t ->
                    val data = JsonObject(t.filterKeys { it in TEMPLATE_KEYS })
                    val created = automation.helpers.create("template", data)
                    acc = acc.copy(templateHelpers = acc.templateHelpers + (created["id"] as JsonPrimitive).content)
                }
                m.section("virtual_entities").forEach { v ->
                    val id = automation.domains.create(v, platform = "plugin:${m.id}")
                    acc = acc.copy(virtualEntities = acc.virtualEntities + id)
                }
                val adminIntents = automation.assist.settings.value.intentScripts.keys
                val sentences = m.section("sentences").map { s ->
                    val name = (s["intent"] as JsonPrimitive).content
                    // A plugin's intents live under its own prefix and never take a built-in or admin-defined name.
                    if (!INTENT_NAME.matches(name) || name in ConversationAgent.BUILT_IN_INTENTS || name in adminIntents) {
                        throw PluginException("invalid_format", "Sentence intent '$name' is not allowed")
                    }
                    CustomSentences(
                        intent = "plugin:${m.id}:$name",
                        language = (s["language"] as? JsonPrimitive)?.contentOrNull ?: "en",
                        sentences = (s["sentences"] as JsonArray).mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                    )
                }
                if (sentences.isNotEmpty()) {
                    val cur = automation.assist.settings.value
                    automation.assist.saveSettings(cur.copy(customSentences = cur.customSentences + sentences))
                    acc = acc.copy(sentences = sentences)
                }
                acc = acc.copy(sensors = sensorIds(m))
                startPollers(m)
            } catch (e: Exception) {
                // Nothing half-installed stays behind.
                unapply(InstalledPlugin(m.id, m.version, "", installedAt = "", applied = acc))
                if (e is CancellationException) throw e
                throw e as? PluginException ?: PluginException("invalid_format", (e.message ?: "Could not install the plugin").take(200))
            }
            acc
        }
        return created
    }

    private suspend fun unapply(p: InstalledPlugin) {
        // Waits for the pollers to stop, so none writes a sensor after it is removed below.
        pollers.remove(p.id)?.forEach { it.cancelAndJoin() }
        val a = p.applied
        a.blueprints.forEach { runCatching { automation.blueprints.delete(it, inUse = false) } }
        // Only a dashboard that still has the title this plugin gave it: an admin's own one at the same path stays.
        dashboards?.let { store ->
            a.dashboards.forEachIndexed { i, path ->
                store.get(path)?.takeIf { it.title == a.dashboardTitles.getOrNull(i) }?.let { d -> runCatching { store.delete(d.id) } }
            }
        }
        a.templateHelpers.forEach { runCatching { automation.helpers.delete("template", it) } }
        a.virtualEntities.forEach { runCatching { automation.domains.delete(it) } }
        if (a.sentences.isNotEmpty()) {
            val cur = automation.assist.settings.value
            val left = cur.customSentences.toMutableList().apply { a.sentences.forEach { remove(it) } }
            runCatching { automation.assist.saveSettings(cur.copy(customSentences = left)) }
        }
        a.sensors.forEach { automation.runtime.states.remove(it) }
    }

    // ------------------------------------------------------------------ REST / command-line sensors

    private fun sensorIds(m: PluginManifest): List<String> =
        (m.section("rest_sensors") + m.section("command_line_sensors")).map { sensorEntityId(m.id, (it["name"] as JsonPrimitive).content) }

    private fun startPollers(m: PluginManifest) {
        val sc = scope ?: return
        pollers.remove(m.id)?.forEach { it.cancel() }
        val jobs = ArrayList<Job>()
        for (r in m.section("rest_sensors")) {
            val url = (r["resource"] as JsonPrimitive).content
            jobs += poll(sc, m, r) { fetch(url, MAX_REST_BYTES).decodeToString() }
        }
        if (allowCommandLine) for (c in m.section("command_line_sensors")) {
            val argv = (c["command"] as JsonArray).map { (it as JsonPrimitive).content }
            jobs += poll(sc, m, c) { runBoundedCommand(argv) }
        }
        pollers[m.id] = jobs
    }

    private fun poll(sc: CoroutineScope, m: PluginManifest, cfg: JsonObject, read: suspend () -> String): Job = sc.launch {
        val name = (cfg["name"] as JsonPrimitive).content
        val entityId = sensorEntityId(m.id, name)
        val interval = ((cfg["scan_interval"] as? JsonPrimitive)?.intOrNull ?: 300).coerceAtLeast(30)
        val template = (cfg["value_template"] as? JsonPrimitive)?.contentOrNull
        val attrs = buildJsonObject {
            put("friendly_name", name)
            (cfg["unit_of_measurement"] as? JsonPrimitive)?.contentOrNull?.let { put("unit_of_measurement", it) }
            (cfg["device_class"] as? JsonPrimitive)?.contentOrNull?.let { put("device_class", it) }
            put("plugin", m.id)
        }
        while (isActive) {
            val value = try {
                val raw = read()
                val vars = mapOf("value" to raw, "value_json" to runCatching { jsonToValue(Json.parseToJsonElement(raw)) }.getOrNull())
                (if (template != null) automation.env.renderString(template, vars) else raw).trim().take(255)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Plugin ${m.id} sensor $name: ${e.message?.take(120)}")
                "unavailable"
            }
            // A poller cancelled while it was reading must not write its sensor back after uninstall.
            if (!isActive) break
            automation.runtime.states.set(entityId, value, attrs)
            delay(interval * 1000L)
        }
    }

    // ------------------------------------------------------------------ catalog and updates

    fun catalogUrl(): String? = state.catalogUrl

    suspend fun setCatalogUrl(url: String?) = mutex.withLock {
        if (url != null && (!url.startsWith("https://") || url.length > 500)) throw PluginException("invalid_format", "The catalog URL must be https://")
        state = state.copy(catalogUrl = url?.takeIf { it.isNotBlank() }); save()
        if (url == null) catalog = emptyList()
    }

    /** Fetches the catalog index (`{"plugins":[{id,name,version,author,description,manifest_url,signature}]}`). */
    suspend fun refreshCatalog(): List<JsonObject> {
        val url = state.catalogUrl ?: throw PluginException("not_configured", "No catalog is configured")
        val doc = runCatching { Json.parseToJsonElement(fetch(url, MAX_CATALOG_BYTES).decodeToString()).jsonObject }.getOrNull()
            ?: throw PluginException("invalid_format", "The catalog is not valid JSON")
        catalog = (doc["plugins"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.filter { (it["id"] as? JsonPrimitive)?.contentOrNull != null }?.take(500).orEmpty()
        mutex.withLock { state.plugins.forEach { refreshUpdateEntity(it) } }
        return catalog
    }

    fun catalog(): List<JsonObject> = catalog

    /** Installs or updates [id] from the catalog; catalog plugins must be signed by a trusted key. */
    suspend fun installFromCatalog(id: String, accepted: Set<String>): InstalledPlugin {
        val (sig, text) = fetchCatalogManifest(id)
        return install(text, sig, allowUnsigned = false, accepted = accepted)
    }

    /** What a manifest asks for, without installing it: the admin's consent step. */
    fun inspect(text: String): JsonObject {
        val m = PluginManifest.parse(text).also { it.validate() }
        return buildJsonObject {
            put("id", m.id); put("name", m.name); put("version", m.version)
            put("permissions", JsonArray(m.permissions.map(::JsonPrimitive)))
        }
    }

    /** The same for a catalog plugin (its manifest is fetched and checked against the catalog entry). */
    suspend fun inspectCatalog(id: String): JsonObject = inspect(fetchCatalogManifest(id).second)

    /**
     * The signature and manifest text of catalog plugin [id]. The manifest must be the plugin the catalog listed: same
     * id and the same version, not a different one.
     */
    private suspend fun fetchCatalogManifest(id: String): Pair<String, String> {
        val entry = catalog.firstOrNull { (it["id"] as? JsonPrimitive)?.contentOrNull == id } ?: throw PluginException("not_found", "'$id' is not in the catalog")
        val url = (entry["manifest_url"] as? JsonPrimitive)?.contentOrNull ?: throw PluginException("invalid_format", "The catalog entry has no manifest_url")
        if (!url.startsWith("https://")) throw PluginException("invalid_format", "manifest_url must be https://")
        val sig = (entry["signature"] as? JsonPrimitive)?.contentOrNull ?: throw PluginException("unsigned", "Catalog plugins must be signed")
        val version = (entry["version"] as? JsonPrimitive)?.contentOrNull ?: throw PluginException("invalid_format", "The catalog entry has no version")
        val text = fetch(url, PluginManifest.MAX_TEXT).decodeToString()
        val manifest = PluginManifest.parse(text)
        if (manifest.id != id || manifest.version != version) throw PluginException("mismatch", "The downloaded plugin does not match its catalog entry")
        return sig to text
    }

    private fun updateEntityId(id: String) = "update.plugin_$id"

    private fun refreshUpdateEntity(p: InstalledPlugin) {
        val m = runCatching { PluginManifest.parse(p.manifest) }.getOrNull() ?: return
        val latest = catalog.firstOrNull { (it["id"] as? JsonPrimitive)?.contentOrNull == p.id }?.let { (it["version"] as? JsonPrimitive)?.contentOrNull } ?: p.version
        val newer = PluginManifest.older(p.version, latest)
        automation.runtime.states.set(updateEntityId(p.id), if (newer) "on" else "off", buildJsonObject {
            put("friendly_name", m.name); put("installed_version", p.version); put("latest_version", latest)
            put("title", m.name); put("release_summary", null as String?); put("supported_features", 0); put("plugin", p.id)
        })
    }

    fun toJson(p: InstalledPlugin): JsonObject {
        val m = runCatching { PluginManifest.parse(p.manifest) }.getOrNull()
        val latest = catalog.firstOrNull { (it["id"] as? JsonPrimitive)?.contentOrNull == p.id }?.let { (it["version"] as? JsonPrimitive)?.contentOrNull }
        return buildJsonObject {
            m?.summary()?.forEach { (k, v) -> put(k, v) }
            put("id", p.id); put("version", p.version); put("enabled", p.enabled); put("signed_by", p.signedBy); put("installed_at", p.installedAt)
            put("latest_version", latest)
            put("cards", JsonArray(m?.section("cards").orEmpty()))
            put("wyoming", JsonArray(m?.section("wyoming").orEmpty()))
            put("entities", JsonArray((p.applied.virtualEntities + p.applied.sensors).map(::JsonPrimitive)))
            put("permissions", JsonArray((m?.permissions.orEmpty()).map(::JsonPrimitive)))
        }
    }

    companion object {
        const val KEY = "server.plugins"
        const val MAX_PLUGINS = 100
        const val MAX_REST_BYTES = 64 * 1024
        const val MAX_CATALOG_BYTES = 1024 * 1024
        private val TEMPLATE_KEYS = setOf("name", "state", "template_type", "unit_of_measurement", "device_class", "state_class", "availability", "icon")

        fun slug(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(40).ifEmpty { "item" }

        /** `sensor.plugin_<id>__<slug>`: the id never contains `__` and the slug never does, so two sensors cannot share an id. */
        fun sensorEntityId(pluginId: String, name: String) = "sensor.plugin_${pluginId}__${slug(name)}"

        private val INTENT_NAME = Regex("^[A-Za-z][A-Za-z0-9_]{0,62}$")
        private val logger = org.slf4j.LoggerFactory.getLogger("homecore.server.plugins")

        /** The address check of [httpsGet]: only https to public addresses. Throws [PluginException] otherwise. */
        internal fun checkPublicHttps(url: String) {
            if (!url.startsWith("https://")) throw PluginException("invalid_format", "Only https:// URLs are fetched")
            val host = runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: throw PluginException("invalid_format", "The URL has no host")
            val addresses = try {
                java.net.InetAddress.getAllByName(host)
            } catch (e: Exception) {
                throw PluginException("fetch_failed", "The host could not be resolved")
            }
            if (addresses.any { it.isPrivateOrLocal() }) {
                logger.warn("Plugin fetch to a private or local address refused")
                throw PluginException("blocked", "Plugins may not fetch private or local addresses")
            }
        }

        private fun java.net.InetAddress.isPrivateOrLocal(): Boolean =
            isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress || isSiteLocalAddress || isMulticastAddress ||
                (this is java.net.Inet6Address && (address[0].toInt() and 0xFE) == 0xFC)   // unique local fc00::/7

        /** An Ed25519 public key from base64 of the raw 32 bytes or of an X.509 SubjectPublicKeyInfo. */
        fun publicKey(b64: String): PublicKey? {
            val bytes = runCatching { Base64.getDecoder().decode(b64.trim()) }.getOrNull() ?: return null
            val der = if (bytes.size == 32) ED25519_PREFIX + bytes else bytes
            return runCatching { KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(der)) }.getOrNull()
        }

        private val ED25519_PREFIX = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

        /**
         * GET over https only, to public addresses, no redirects, at most [maxBytes], within 30 seconds in all. Failures
         * are generic to the caller; the status is logged.
         */
        suspend fun httpsGet(url: String, maxBytes: Int): ByteArray {
            checkPublicHttps(url)
            return withTimeout(30_000) {
                withContext(Dispatchers.IO) {
                    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
                    val res = client.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
                    if (res.statusCode() !in 200..299) {
                        res.body().close()
                        logger.warn("Plugin fetch answered HTTP {}", res.statusCode())
                        throw PluginException("fetch_failed", "The download failed.")
                    }
                    res.body().use { s -> s.readNBytes(maxBytes + 1) }.also { if (it.size > maxBytes) throw PluginException("too_large", "The response is too large") }
                }
            }
        }
    }
}
