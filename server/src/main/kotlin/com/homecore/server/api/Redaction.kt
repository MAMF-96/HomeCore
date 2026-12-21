package com.homecore.server.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Removes credentials before anything leaves the server (REST, WebSocket, logs):
 * - keys that look like secrets are dropped, at any depth. A key is normalised (lower case, `-` and `_` removed)
 *   and dropped when it contains `password`, `passwd`, `secret`, `token`, `apikey`, `privatekey`, `credential` or
 *   `authorization`, or equals `pass` or `pwd`;
 * - `scheme://userinfo@host` in any string becomes `scheme://host`. Userinfo is matched greedily up to the LAST `@`
 *   before whitespace, so passwords containing `@`, `?` or even `/` are removed too. The price (fail closed): in a
 *   string like `http://cam/x?mail=a@b.c` everything between `://` and the `@` is dropped as well;
 * - keys that are exactly `code`, `pin`, `passcode` or `alarm_code` (alarm, lock and PIN codes) are dropped;
 * - well-known credential query parameters (`?pwd=…`, `&token=…`, `;user=…`) have their value replaced by
 *   `REDACTED`.
 */
object Redaction {
    /** What a redacted value looks like on the wire; a write that sends it back means "keep what is stored". */
    const val REDACTED = "REDACTED"

    private val SECRET_KEY_PARTS = listOf(
        "password", "passwd", "secret", "token", "apikey", "privatekey", "credential", "authorization",
    )
    private val SECRET_KEY_EXACT = setOf("pass", "pwd")

    /**
     * Keys that carry an alarm, lock or PIN code (`code`, `pin`, `passcode`, `alarm_code`). Matched exactly, so keys such
     * as `code_format` or `codes_count` are kept.
     */
    val CODE_KEYS = setOf("code", "pin", "passcode", "alarm_code")

    private val URL_USERINFO = Regex("""([A-Za-z][A-Za-z0-9+.\-]*://)[^\s]*@""")

    private val QUERY_SECRET = Regex(
        """(?i)([?&;](?:pwd|pass|passwd|password|psw|token|access_token|id_token|refresh_token|key|apikey|api_key|auth|authsig|sig|signature|secret|x-amz-signature|x-amz-credential|x-amz-security-token|x-goog-signature|x-goog-credential|user|usr|username|loginuse|loginpas)=)[^&#\s]*""",
    )

    /** Google private iCal feeds keep their secret in the path (`/private-<token>/basic.ics`). */
    private val PRIVATE_PATH = Regex("""(?i)/private-[^/\s?#]+""")

    fun string(value: String): String {
        val noUserinfo = URL_USERINFO.replace(value) { it.groupValues[1] }
        return PRIVATE_PATH.replace(QUERY_SECRET.replace(noUserinfo) { it.groupValues[1] + REDACTED }, "/private-$REDACTED")
    }

    fun isSecretKey(key: String): Boolean {
        val normalised = key.lowercase().filter { it != '-' && it != '_' }
        return normalised in SECRET_KEY_EXACT || SECRET_KEY_PARTS.any { normalised.contains(it) } || key.lowercase() in CODE_KEYS
    }

    fun element(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(
            value.entries
                .filter { (key, _) -> !isSecretKey(key) }
                .associate { (key, v) -> key to element(v) },
        )
        is JsonArray -> JsonArray(value.map { element(it) })
        is JsonPrimitive -> if (value.isString) JsonPrimitive(string(value.content)) else value
    }
}
