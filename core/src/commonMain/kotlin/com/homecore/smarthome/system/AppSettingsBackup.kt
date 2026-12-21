package com.homecore.smarthome.system

import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.storage.KeyValueStore
import com.homecore.smarthome.storage.PreferencesStorage
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json

/** The server addresses an app can use (home Wi-Fi and from outside), kept as a blob in the app's preferences. */
class EndpointStore(private val store: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun load(): List<ServerEndpoint> = store.read(KEY)?.let { runCatching { json.decodeFromString<List<ServerEndpoint>>(it) }.getOrNull() }.orEmpty()

    fun save(list: List<ServerEndpoint>) {
        require(list.size <= MAX) { "At most $MAX addresses" }
        store.write(KEY, json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ServerEndpoint.serializer()), list))
    }

    companion object { const val KEY = "app.endpoints"; const val MAX = 8 }
}

/**
 * The app's own settings as a JSON document the user can keep and restore ("local app export/import"). Secrets are never
 * included: not the access token, and not the notification webhook address (it often carries its own secret). An import is
 * validated field by field and refused as a whole if anything is off, so a hand-edited file cannot half-apply.
 *
 * A settings file can point the app at another server, and the app sends its token to the server it is pointed at. So an
 * import that changes the server address, or adds addresses to the list, signs the app out (the token is dropped, and the
 * stored server identity with it) unless the caller has proved that the new addresses belong to the server this app is
 * paired with ([import]'s `identityMatches`). [preview] tells the UI beforehand so it can ask for confirmation.
 */
object AppSettingsBackup {
    private const val FORMAT = 1
    private const val MAX_BYTES = 64 * 1024
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val HOST = Regex("[A-Za-z0-9._\\-:\\[\\]]{1,253}")

    @Serializable
    private data class Hub(
        val backend: String, val host: String, @SerialName("http_port") val httpPort: Int, @SerialName("mqtt_port") val mqttPort: Int,
        @SerialName("topic_prefix") val topicPrefix: String, @SerialName("use_tls") val useTls: Boolean,
    )

    @Serializable
    private data class Doc(
        val format: Int = FORMAT, val app: String = "homecore-app", val language: String, val dark: Boolean, val hub: Hub,
        val endpoints: List<ServerEndpoint> = emptyList(),
    )

    class ImportException(message: String) : Exception(message)

    /** What an import would do to the connection, for a confirmation dialog. [addresses] are the server addresses the file introduces. */
    data class Preview(val signsOut: Boolean, val addresses: List<ServerEndpoint>)

    /** Result of an import: [signedOut] is true when the access token was dropped. */
    data class ImportResult(val signedOut: Boolean)

    fun export(prefs: PreferencesStorage, endpoints: List<ServerEndpoint>): String {
        val h = prefs.hubConfig.value
        return json.encodeToString(Doc.serializer(), Doc(
            language = prefs.languageCode.value, dark = prefs.isDarkTheme.value,
            hub = Hub(h.backend.name, h.host, h.httpPort, h.mqttPort, h.topicPrefix, h.useTls), endpoints = endpoints,
        ))
    }

    private fun parse(text: String): Pair<Doc, BackendType> {
        if (text.length > MAX_BYTES) throw ImportException("The file is too large")
        val doc = try { json.decodeFromString(Doc.serializer(), text) } catch (e: Exception) { throw ImportException("Not a HomeCore settings file") }
        if (doc.app != "homecore-app") throw ImportException("Not a HomeCore settings file")
        if (doc.format != FORMAT) throw ImportException("Unsupported settings file version")
        val backend = BackendType.entries.firstOrNull { it.name == doc.hub.backend } ?: throw ImportException("Unknown backend")
        if (!HOST.matches(doc.hub.host)) throw ImportException("Invalid host")
        if (doc.hub.httpPort !in 1..65535 || doc.hub.mqttPort !in 1..65535) throw ImportException("Invalid port")
        if (doc.hub.topicPrefix.length > 100 || doc.language.length > 8) throw ImportException("Invalid value")
        if (doc.endpoints.size > EndpointStore.MAX || doc.endpoints.any {
                !HOST.matches(it.host) || it.port !in 1..65535 || it.ssids.size > 16 || it.ssids.any { s -> s.length > 64 } ||
                    (it.kind != ServerEndpoint.KIND_INTERNAL && it.kind != ServerEndpoint.KIND_EXTERNAL) ||
                    (it.kind == ServerEndpoint.KIND_EXTERNAL && !it.useTls)
            }) throw ImportException("Invalid address list")
        return doc to backend
    }

    private fun sameAddress(a: ServerEndpoint, b: ServerEndpoint) = a.host.equals(b.host, ignoreCase = true) && a.port == b.port && a.useTls == b.useTls

    /** Validates [text] (throws [ImportException]) and says whether importing it would drop the access token and which addresses are new. */
    fun preview(text: String, prefs: PreferencesStorage, endpointStore: EndpointStore): Preview {
        val (doc, backend) = parse(text)
        val current = prefs.hubConfig.value
        val known = endpointStore.load()
        val hubChanged = backend != current.backend || !doc.hub.host.equals(current.host, ignoreCase = true) || doc.hub.httpPort != current.httpPort || doc.hub.useTls != current.useTls
        val newAddresses = doc.endpoints.filter { e -> known.none { sameAddress(it, e) } }
        val hubAddress = ServerEndpoint(doc.hub.host, doc.hub.httpPort, doc.hub.useTls, ServerEndpoint.KIND_INTERNAL)
        val addresses = (if (hubChanged && backend == BackendType.HOMECORE_SERVER) listOf(hubAddress) else emptyList()) + newAddresses
        return Preview(signsOut = (hubChanged || newAddresses.isNotEmpty()) && current.apiToken.isNotEmpty(), addresses = addresses)
    }

    /**
     * Applies [text] to [prefs] and [endpointStore]. Throws [ImportException] without changing anything on a bad file.
     * The access token is kept only when the connection target does not change, or [identityMatches] says every new address
     * proved to be this app's server; otherwise it is dropped (and [identityStore]'s identity with it).
     */
    fun import(
        text: String, prefs: PreferencesStorage, endpointStore: EndpointStore,
        identityMatches: Boolean = false, identityStore: ServerIdentityStore? = null,
    ): ImportResult {
        val (doc, backend) = parse(text)
        val signOut = preview(text, prefs, endpointStore).signsOut && !identityMatches
        val current = prefs.hubConfig.value
        prefs.setHubConfig(HubConfig(backend, doc.hub.host, doc.hub.httpPort, doc.hub.mqttPort, doc.hub.topicPrefix, doc.hub.useTls, if (signOut) "" else current.apiToken))
        prefs.setLanguageCode(doc.language)
        prefs.setDarkTheme(doc.dark)
        endpointStore.save(doc.endpoints)
        if (signOut) identityStore?.clear()
        return ImportResult(signOut)
    }
}
