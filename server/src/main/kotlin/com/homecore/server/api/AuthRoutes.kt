package com.homecore.server.api

import com.homecore.server.ServerContext
import com.homecore.server.auth.AuthException
import com.homecore.server.auth.Role
import com.homecore.server.auth.TokenGrant
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Unauthenticated auth endpoints:
 * - `GET /api/onboarding`, `POST /api/onboarding/users` (creates the owner; only while no user exists, and only with
 *   the one-time `setup_code` or the legacy owner token as Bearer);
 * - `POST /auth/token` (form: `grant_type=password|authorization_code|refresh_token`);
 * - `POST /auth/revoke` (form: `token`);
 * - `POST /api/pairing/claim` (`{code, device_name, role?}` → long-lived token).
 * All are rate limited per client address (see [clientAddress] for how that address is found).
 */
fun Routing.authRoutes(ctx: ServerContext) {
    get("/api/onboarding") {
        call.respondJson(HttpStatusCode.OK, JsonArray(listOf(buildJsonObject {
            put("step", "user")
            put("done", ctx.auth.hasUsers())
        })))
    }

    post("/api/onboarding/users") {
        if (!ctx.loginLimiter.tryAcquire(call.clientKey(ctx))) return@post call.tooManyRequests()
        if (ctx.auth.hasUsers()) {
            call.respondJson(HttpStatusCode.Forbidden, buildJsonObject { put("message", "User step already done") })
            return@post
        }
        val body = call.jsonBody() ?: return@post call.respondJson(HttpStatusCode.BadRequest, message("Body must be a JSON object."))
        val username = body.str("username")
        val password = body.str("password")
        if (username.isNullOrBlank() || password == null) {
            call.respondJson(HttpStatusCode.BadRequest, message("username and password are required"))
            return@post
        }
        // Proof that the operator is at the server: the setup code printed at start-up (or the legacy owner token).
        val proven = ctx.setupCode?.matches(body.str("setup_code")) == true
        val legacyOwner = call.bearerToken()?.let { ctx.auth.authenticate(it) }?.legacyOwner == true
        if (!proven && !legacyOwner) {
            call.respondJson(HttpStatusCode.Forbidden, message("A valid setup_code is required"))
            return@post
        }
        try {
            val code = withContext(Dispatchers.Default) {
                ctx.auth.onboard(body.str("name") ?: username, username, password, body.str("client_id"))
            }
            ctx.setupCode?.discard()
            call.respondJson(HttpStatusCode.OK, buildJsonObject { put("auth_code", code) })
        } catch (e: AuthException) {
            val status = if (e.code == "onboarding_done") HttpStatusCode.Forbidden else HttpStatusCode.BadRequest
            call.respondJson(status, message(e.message ?: "Onboarding failed"))
        }
    }

    post("/auth/token") {
        if (!ctx.loginLimiter.tryAcquire(call.clientKey(ctx))) return@post call.tooManyRequests()
        val form = call.formOrJson() ?: return@post call.oauthError("invalid_request", "Unreadable body")
        val clientId = form["client_id"]
        try {
            val grant: TokenGrant = withContext(Dispatchers.Default) {
                when (form["grant_type"]) {
                    "password" -> ctx.auth.passwordGrant(form["username"].orEmpty(), form["password"].orEmpty(), clientId)
                    "authorization_code" -> ctx.auth.codeGrant(form["code"].orEmpty(), clientId)
                    "refresh_token" -> ctx.auth.refreshGrant(form["refresh_token"].orEmpty(), clientId)
                    else -> throw AuthException("unsupported_grant_type", "Unsupported grant type")
                }
            }
            call.respondJson(HttpStatusCode.OK, buildJsonObject {
                put("access_token", grant.accessToken)
                put("token_type", "Bearer")
                put("expires_in", grant.expiresIn)
                grant.refreshToken?.let { put("refresh_token", it) }
            })
        } catch (e: AuthException) {
            if (e.code == "too_many_attempts") return@post call.tooManyRequests()
            call.oauthError(e.code, e.message ?: "Invalid grant")
        }
    }

    post("/auth/revoke") {
        if (!ctx.loginLimiter.tryAcquire(call.clientKey(ctx))) return@post call.tooManyRequests()
        val form = call.formOrJson()
        form?.get("token")?.let { ctx.auth.revoke(it) }
        // Like OAuth 2 (RFC 7009): 200 whether or not the token existed.
        call.respondJson(HttpStatusCode.OK, JsonObject(emptyMap()))
    }

    // Identity proof for the app's endpoint switching: the answer is an HMAC under the per-installation secret, so only a
    // server that holds the master key (and knows the key id) can give it. Unauthenticated, rate limited, no token involved.
    post("/api/identity/challenge") {
        if (!ctx.loginLimiter.tryAcquire(call.clientKey(ctx))) return@post call.tooManyRequests()
        val body = call.jsonBody() ?: return@post call.respondJson(HttpStatusCode.BadRequest, message("Body must be a JSON object."))
        val nonce = body.str("nonce")?.takeIf { com.homecore.server.auth.ServerIdentity.NONCE.matches(it) }
        val keyId = body.str("key_id")?.takeIf { com.homecore.server.auth.ServerIdentity.KEY_ID.matches(it) }
        if (nonce == null || keyId == null) return@post call.respondJson(HttpStatusCode.BadRequest, message("nonce and key_id are required"))
        call.respondJson(HttpStatusCode.OK, buildJsonObject {
            put("instance_id", ctx.identity.instanceId)
            put("signature", ctx.identity.respond(keyId, nonce))
        })
    }

    post("/api/pairing/claim") {
        // Per address every attempt counts; globally only failed claims do, so a successful pairing never locks others out.
        if (!ctx.pairingLimiter.tryAcquire(call.clientKey(ctx)) || !ctx.pairingGlobalLimiter.allows(GLOBAL_PAIRING_KEY)) {
            return@post call.tooManyRequests()
        }
        val body = call.jsonBody() ?: return@post call.respondJson(HttpStatusCode.BadRequest, message("Body must be a JSON object."))
        val code = body.str("code")
        if (code.isNullOrBlank() || code.length > 64) {
            call.respondJson(HttpStatusCode.BadRequest, message("code is required"))
            return@post
        }
        val role = when (val raw = body["role"]) {
            null, JsonNull -> Role.USER
            else -> Role.parse((raw as? JsonPrimitive)?.takeIf { it.isString }?.content)
                ?: return@post call.respondJson(HttpStatusCode.BadRequest, message("role must be owner, admin or user"))
        }
        try {
            val token = ctx.pairing.claim(code, body.str("device_name").orEmpty(), role)
            call.respondJson(HttpStatusCode.OK, buildJsonObject {
                put("access_token", token)
                put("token_type", "Bearer")
                put("location_name", ctx.locationName)
                put("version", ctx.version)
                val keyId = ctx.identity.newKeyId()
                put("instance_id", ctx.identity.instanceId)
                put("identity_key_id", keyId)
                put("identity_secret", ctx.identity.secretFor(keyId))
            })
        } catch (e: AuthException) {
            ctx.pairingGlobalLimiter.hit(GLOBAL_PAIRING_KEY)
            call.respondJson(HttpStatusCode.Forbidden, message(e.message ?: "Invalid pairing code"))
        }
    }
}

private const val GLOBAL_PAIRING_KEY = "all"

private fun message(text: String) = buildJsonObject { put("message", text) }

private fun ApplicationCall.clientKey(ctx: ServerContext): String = clientAddress(ctx.trustedProxies)

/** The token of an `Authorization: Bearer …` header, or null. */
private fun ApplicationCall.bearerToken(): String? =
    request.headers[HttpHeaders.Authorization]
        ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
        ?.substring(7)?.trim()?.takeIf { it.isNotEmpty() }

private suspend fun ApplicationCall.tooManyRequests() =
    respondJson(HttpStatusCode.TooManyRequests, message("Too many attempts, try again later."))

private suspend fun ApplicationCall.oauthError(code: String, description: String) =
    respondJson(HttpStatusCode.BadRequest, buildJsonObject {
        put("error", code)
        put("error_description", description)
    })

private suspend fun ApplicationCall.jsonBody(): JsonObject? {
    val text = receiveLimitedText() ?: return null
    return runCatching { HomeCoreJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
}

/** `/auth/token` takes `application/x-www-form-urlencoded` (OAuth 2); a JSON object is accepted too. */
private suspend fun ApplicationCall.formOrJson(): Parameters? {
    val text = receiveLimitedText() ?: return null
    return if (request.contentType().match(ContentType.Application.Json)) {
        val obj = runCatching { HomeCoreJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        Parameters.build {
            obj.forEach { (k, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.let { append(k, it.content) } }
        }
    } else {
        // URLDecoder: `+` is a space, as `application/x-www-form-urlencoded` requires.
        runCatching {
            Parameters.build {
                text.split('&').filter { it.isNotEmpty() }.forEach { pair ->
                    val name = URLDecoder.decode(pair.substringBefore('='), StandardCharsets.UTF_8)
                    val value = URLDecoder.decode(pair.substringAfter('=', ""), StandardCharsets.UTF_8)
                    append(name, value)
                }
            }
        }.getOrNull()
    }
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
