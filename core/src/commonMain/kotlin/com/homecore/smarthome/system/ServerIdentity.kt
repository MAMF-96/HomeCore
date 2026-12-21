package com.homecore.smarthome.system

import com.homecore.smarthome.integration.camera.toHex
import com.homecore.smarthome.integration.net.sha256
import com.homecore.smarthome.platform.secureRandomBytes
import com.homecore.smarthome.storage.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * What an app knows about the server it paired with: the server's [instanceId] plus a per-installation [keyId] and the
 * shared [secret] the server derived for it. The secret never leaves the device; a server that does not hold the matching
 * master key cannot answer a challenge under it.
 */
@Serializable
data class ServerIdentity(val instanceId: String, val keyId: String, val secret: String)

/** Challenge-response maths shared by the app and (as a mirror of the server's) tested against it. */
object IdentityProof {
    private const val BLOCK = 64

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val k = (if (key.size > BLOCK) sha256(key) else key).copyOf(BLOCK)
        val inner = ByteArray(BLOCK) { (k[it].toInt() xor 0x36).toByte() } + message
        val outer = ByteArray(BLOCK) { (k[it].toInt() xor 0x5c).toByte() }
        return sha256(outer + sha256(inner))
    }

    /** A fresh unpredictable nonce (32 hex characters). */
    fun newNonce(): String = secureRandomBytes(16).toHex()

    /** The answer a server holding [identity]'s key gives to [nonce]. */
    fun expected(identity: ServerIdentity, nonce: String): String =
        hmacSha256(identity.secret.encodeToByteArray(), "homecore-identity-v1|${identity.instanceId}|$nonce".encodeToByteArray()).toHex()

    /** True when [instanceId] and [signature] are what [identity]'s server answers to [nonce]. Compared without stopping at the first difference. */
    fun verify(identity: ServerIdentity, nonce: String, instanceId: String?, signature: String?): Boolean {
        if (instanceId == null || signature == null) return false
        val want = expected(identity, nonce)
        var diff = want.length xor signature.length
        for (i in want.indices) diff = diff or (want[i].code xor (signature.getOrNull(i)?.code ?: 0))
        return diff == 0 && instanceId == identity.instanceId
    }
}

/** The server identity kept in the app's preferences (one server per app). */
class ServerIdentityStore(private val store: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): ServerIdentity? = store.read(KEY)?.let { runCatching { json.decodeFromString(ServerIdentity.serializer(), it) }.getOrNull() }
        ?.takeIf { it.instanceId.isNotBlank() && it.keyId.isNotBlank() && it.secret.isNotBlank() }

    fun save(identity: ServerIdentity) { store.write(KEY, json.encodeToString(ServerIdentity.serializer(), identity)) }

    fun clear() { store.write(KEY, "") }

    companion object { const val KEY = "app.server_identity" }
}

/** Outcome of asking an address to prove it is the server. */
enum class IdentityCheck { VERIFIED, WRONG_SERVER, UNREACHABLE }

/** Talks to `/api/identity/...` of a server. Use a plain client: the access token is only ever sent by [enroll], to the address the user configured. */
class ServerIdentityClient(private val http: HttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Sends a fresh nonce to [baseUrl] and checks the answer against [identity]. */
    suspend fun check(baseUrl: String, identity: ServerIdentity, nonce: String = IdentityProof.newNonce()): IdentityCheck {
        val body = try {
            val response = http.post("$baseUrl/api/identity/challenge") {
                setBody(TextContent(buildJsonObject { put("nonce", nonce); put("key_id", identity.keyId) }.toString(), ContentType.Application.Json))
            }
            if (response.status.value != 200) return IdentityCheck.UNREACHABLE
            json.parseToJsonElement(response.bodyAsText()).jsonObject
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return IdentityCheck.UNREACHABLE
        }
        val instance = body.str("instance_id")
        return if (IdentityProof.verify(identity, nonce, instance, body.str("signature"))) IdentityCheck.VERIFIED
        else if (instance != null) IdentityCheck.WRONG_SERVER else IdentityCheck.UNREACHABLE
    }

    /** Asks the server at [baseUrl] (with [token]) for the identity this installation will use from now on; null when it does not answer properly. */
    suspend fun enroll(baseUrl: String, token: String): ServerIdentity? = try {
        val response = http.post("$baseUrl/api/identity/enroll") { header("Authorization", "Bearer $token") }
        if (response.status.value != 200) null else {
            val o = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val id = o.str("instance_id"); val key = o.str("key_id"); val secret = o.str("secret")
            if (id == null || key == null || secret == null) null else ServerIdentity(id, key, secret)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
