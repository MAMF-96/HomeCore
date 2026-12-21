package com.homecore.server.media

import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class MediaException(val code: String, message: String) : Exception(message)

/**
 * Short-lived signed tokens for `/api/media/<token>`: `base64url(payload).base64url(HMAC-SHA256)`, the payload holding
 * the kind, the expiry (epoch seconds) and the item. The key is random per process, so a restart invalidates every URL.
 */
class UrlSigner(
    private val key: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) },
    private val now: () -> Long = { Clock.System.now().epochSeconds },
) {
    private val enc = Base64.getUrlEncoder().withoutPadding()
    private val dec = Base64.getUrlDecoder()

    fun sign(kind: String, item: String, ttlSeconds: Long): String {
        require(kind.none { it == '|' })
        val payload = "$kind|${now() + ttlSeconds}|$item".toByteArray()
        return enc.encodeToString(payload) + "." + enc.encodeToString(mac(payload))
    }

    /** `(kind, item)` of a valid, unexpired token; null otherwise. */
    fun verify(token: String): Pair<String, String>? {
        if (token.length > 4096) return null
        val dot = token.indexOf('.')
        if (dot <= 0) return null
        val payload = runCatching { dec.decode(token.substring(0, dot)) }.getOrNull() ?: return null
        val sig = runCatching { dec.decode(token.substring(dot + 1)) }.getOrNull() ?: return null
        if (!MessageDigest.isEqual(sig, mac(payload))) return null
        val parts = String(payload).split('|', limit = 3)
        if (parts.size != 3) return null
        val exp = parts[1].toLongOrNull() ?: return null
        if (now() >= exp) return null
        return parts[0] to parts[2]
    }

    private fun mac(data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }
}

/** What `/api/media/<token>` serves. */
sealed class MediaContent(val mime: String) {
    class File(val path: Path, mime: String) : MediaContent(mime)
    class Bytes(val bytes: ByteArray, mime: String) : MediaContent(mime)
}

/**
 * The media source: a local folder on the server (`HOMECORE_MEDIA_DIR`) and synthesized speech. Ids follow HA
 * (`media-source://media_source/local/<path>`, `media-source://tts/<id>`).
 *
 * Path safety: ids are relative paths of plain segments (no `..`, no hidden names, no backslashes or control
 * characters); the resolved path must stay inside the folder both lexically and after following links, so a symlink
 * cannot point a URL outside it. Only files whose first bytes look like audio, video or an image are listed or served;
 * the type comes from those bytes, never from the extension.
 */
class MediaService(
    root: Path?,
    val signer: UrlSigner = UrlSigner(),
    private val urlTtlSeconds: Long = 300,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val realRoot: Path? = root?.let { r -> runCatching { Files.createDirectories(r); r.toRealPath() }.getOrNull() }
    private val tts = ConcurrentHashMap<String, Pair<Long, ByteArray>>()
    private val random = SecureRandom()

    val hasLocal: Boolean get() = realRoot != null

    // ------------------------------------------------------------------ browse

    fun browse(id: String?): JsonObject {
        val contentId = id?.takeIf { it.isNotBlank() } ?: ROOT
        if (contentId == ROOT || contentId == "$ROOT/") {
            return node("Media", ROOT, "directory", canPlay = false, children = listOfNotNull(
                if (hasLocal) node("Local media", "$LOCAL/", "directory", canPlay = false) else null,
            ))
        }
        val rel = localPath(contentId) ?: throw MediaException("not_found", "Unknown media item")
        val dir = resolveSafe(rel) ?: throw MediaException("not_found", "Unknown media item")
        if (!Files.isDirectory(dir)) throw MediaException("not_found", "Not a folder")
        val children = Files.list(dir).use { s ->
            s.filter { !it.fileName.toString().startsWith(".") }.sorted().limit(MAX_CHILDREN).toList()
        }.mapNotNull { p ->
            val childRel = (if (rel.isEmpty()) "" else "$rel/") + p.fileName.toString()
            if (resolveSafe(childRel) == null) return@mapNotNull null
            when {
                Files.isDirectory(p) -> node(p.fileName.toString(), "$LOCAL/$childRel", "directory", canPlay = false)
                Files.isRegularFile(p) -> sniff(p)?.let { mime -> node(p.fileName.toString(), "$LOCAL/$childRel", mediaClass(mime), canPlay = true, mime = mime) }
                else -> null
            }
        }
        return node(if (rel.isEmpty()) "Local media" else rel.substringAfterLast('/'), contentId, "directory", canPlay = false, children = children)
    }

    /** A signed path (`/api/media/<token>`) and the type of a playable item. */
    fun resolve(id: String): Pair<String, String> {
        if (id.startsWith("$TTS_PREFIX/")) {
            val key = id.removePrefix("$TTS_PREFIX/")
            if (tts[key] == null) throw MediaException("not_found", "Unknown speech item")
            return "/api/media/" + signer.sign("t", key, urlTtlSeconds) to "audio/wav"
        }
        val rel = localPath(id) ?: throw MediaException("not_found", "Unknown media item")
        val file = resolveSafe(rel)?.takeIf { Files.isRegularFile(it) } ?: throw MediaException("not_found", "Unknown media item")
        val mime = sniff(file) ?: throw MediaException("not_supported", "Not a media file")
        return "/api/media/" + signer.sign("f", rel, urlTtlSeconds) to mime
    }

    /** The content behind a token from [resolve]; null when the token is invalid, expired or the item is gone. */
    fun serve(token: String): MediaContent? {
        val (kind, item) = signer.verify(token) ?: return null
        return when (kind) {
            "f" -> resolveSafe(item)?.takeIf { Files.isRegularFile(it) }?.let { f -> sniff(f)?.let { MediaContent.File(f, it) } }
            "t" -> tts[item]?.let { MediaContent.Bytes(it.second, "audio/wav") }
            else -> null
        }
    }

    // ------------------------------------------------------------------ speech

    /** Keeps synthesized speech for a few minutes; returns its media-source id. */
    fun putSpeech(wav: ByteArray): String {
        val cutoff = nowMs() - SPEECH_KEEP_MS
        tts.entries.removeIf { it.value.first < cutoff }
        while (tts.size >= MAX_SPEECH) tts.entries.minByOrNull { it.value.first }?.let { tts.remove(it.key) } ?: break
        val id = ByteArray(12).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        tts[id] = nowMs() to wav
        return "$TTS_PREFIX/$id"
    }

    // ------------------------------------------------------------------ path safety

    private fun localPath(id: String): String? = when {
        id == LOCAL || id == "$LOCAL/" -> ""
        id.startsWith("$LOCAL/") -> id.removePrefix("$LOCAL/").trimEnd('/')
        else -> null
    }

    /** The real path of [rel] inside the media folder, or null when it is not a safe, existing path there. */
    internal fun resolveSafe(rel: String): Path? {
        val root = realRoot ?: return null
        if (rel.length > 1024) return null
        if (rel.isNotEmpty()) {
            if (rel.startsWith("/") || '\\' in rel || rel.any { it < ' ' || it == '\u007f' }) return null
            val segs = rel.split('/')
            if (segs.any { it.isEmpty() || it == "." || it == ".." || it.startsWith(".") || ':' in it }) return null
        }
        val lexical = root.resolve(rel).normalize()
        if (!lexical.startsWith(root)) return null
        if (!Files.exists(lexical, LinkOption.NOFOLLOW_LINKS)) return null
        val real = runCatching { lexical.toRealPath() }.getOrNull() ?: return null
        return real.takeIf { it.startsWith(root) }
    }

    companion object {
        const val ROOT = "media-source://media_source"
        const val LOCAL = "media-source://media_source/local"
        const val TTS_PREFIX = "media-source://tts"
        const val MAX_CHILDREN = 500L
        const val MAX_SPEECH = 32
        const val SPEECH_KEEP_MS = 10 * 60 * 1000L

        /** The MIME type of a media file from its first bytes; null for anything else. */
        fun sniff(file: Path): String? {
            val head = runCatching { Files.newInputStream(file).use { it.readNBytes(16) } }.getOrNull() ?: return null
            return sniff(head)
        }

        fun sniff(h: ByteArray): String? {
            fun at(i: Int, vararg b: Int) = h.size >= i + b.size && b.indices.all { h[i + it].toInt() and 0xFF == b[it] }
            fun ascii(i: Int, s: String) = at(i, *s.map { it.code }.toIntArray())
            return when {
                ascii(0, "RIFF") && ascii(8, "WAVE") -> "audio/wav"
                ascii(0, "RIFF") && ascii(8, "WEBP") -> "image/webp"
                ascii(0, "ID3") -> "audio/mpeg"
                h.size >= 2 && (h[0].toInt() and 0xFF) == 0xFF && (h[1].toInt() and 0xE0) == 0xE0 && (h[1].toInt() and 0x06) != 0 -> "audio/mpeg"
                ascii(0, "fLaC") -> "audio/flac"
                ascii(0, "OggS") -> "audio/ogg"
                ascii(4, "ftypM4A") -> "audio/mp4"
                ascii(4, "ftyp") -> "video/mp4"
                at(0, 0x1A, 0x45, 0xDF, 0xA3) -> "video/webm"
                at(0, 0xFF, 0xD8, 0xFF) -> "image/jpeg"
                at(0, 0x89, 0x50, 0x4E, 0x47) -> "image/png"
                ascii(0, "GIF8") -> "image/gif"
                else -> null
            }
        }

        private fun mediaClass(mime: String) = when (mime.substringBefore('/')) { "audio" -> "music"; "video" -> "video"; "image" -> "image"; else -> "app" }

        private fun node(title: String, id: String, cls: String, canPlay: Boolean, mime: String? = null, children: List<JsonObject>? = null) = buildJsonObject {
            put("title", title.take(200))
            put("media_class", cls)
            put("media_content_type", mime ?: if (cls == "directory") "directory" else "")
            put("media_content_id", id)
            put("can_play", canPlay)
            put("can_expand", cls == "directory")
            put("thumbnail", null as String?)
            put("children_media_class", null as String?)
            children?.let { put("children", JsonArray(it)) }
        }
    }
}
