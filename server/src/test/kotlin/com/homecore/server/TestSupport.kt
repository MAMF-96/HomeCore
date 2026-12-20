package com.homecore.server

import com.homecore.server.api.HomeCoreJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Helpers shared by the hardening tests (the REST and WebSocket shapes of the server, as the app sees them). */

internal fun parseJson(text: String): JsonObject = HomeCoreJson.parseToJsonElement(text).jsonObject

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.success(): Boolean = this["success"]?.jsonPrimitive?.content == "true"

internal fun JsonObject.errorCode(): String? = this["error"]?.jsonObject?.str("code")

internal suspend fun HttpClient.postJson(
    path: String,
    body: JsonObject,
    token: String? = null,
    configure: HttpRequestBuilder.() -> Unit = {},
): HttpResponse = post(path) {
    token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
    contentType(ContentType.Application.Json)
    setBody(HomeCoreJson.encodeToString(JsonElement.serializer(), body))
    configure()
}

internal suspend fun HttpClient.onboard(setupCode: String?, username: String = "alice", password: String = "correct horse"): HttpResponse =
    postJson("/api/onboarding/users", buildJsonObject {
        put("name", "Alice")
        put("username", username)
        put("password", password)
        put("client_id", "http://app/")
        setupCode?.let { put("setup_code", it) }
    })

internal suspend fun HttpClient.passwordLogin(username: String, password: String): JsonObject {
    val response = submitForm("/auth/token", parameters {
        append("grant_type", "password"); append("username", username); append("password", password); append("client_id", "http://app/")
    })
    check(response.status.value == 200) { "login failed: ${response.bodyAsText()}" }
    return parseJson(response.bodyAsText())
}

internal suspend fun DefaultClientWebSocketSession.receiveJson(): JsonObject =
    parseJson(withTimeout(5_000) { (incoming.receive() as Frame.Text).readText() })

internal suspend fun DefaultClientWebSocketSession.sendJson(message: JsonObject) =
    send(Frame.Text(HomeCoreJson.encodeToString(JsonElement.serializer(), message)))

internal suspend fun DefaultClientWebSocketSession.authenticate(token: String): Boolean {
    check(receiveJson().str("type") == "auth_required")
    sendJson(buildJsonObject { put("type", "auth"); put("access_token", token) })
    return receiveJson().str("type") == "auth_ok"
}

/** Sends one command and returns its `result` or `error` message. */
internal suspend fun DefaultClientWebSocketSession.ask(id: Long, type: String, block: JsonObjectBuilder.() -> Unit = {}): JsonObject {
    sendJson(buildJsonObject { put("id", id); put("type", type); block() })
    repeat(100) {
        val m = receiveJson()
        if (m.str("type") == "result" && m["id"]?.jsonPrimitive?.content == id.toString()) return m
    }
    error("no result for $id")
}
