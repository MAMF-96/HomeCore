package com.homecore.smarthome.integration.entity

import com.homecore.smarthome.entity.EntityServiceHandler
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.model.CommandFailedException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** HA `MediaPlayerEntityFeature` bits. */
object MediaFeatures {
    const val PAUSE = 1; const val SEEK = 2; const val VOLUME_SET = 4; const val VOLUME_MUTE = 8
    const val PREVIOUS_TRACK = 16; const val NEXT_TRACK = 32; const val TURN_ON = 128; const val TURN_OFF = 256
    const val PLAY_MEDIA = 512; const val VOLUME_STEP = 1024; const val STOP = 4096; const val PLAY = 16384
}

/** What the `media_player.*` services call on one player. Unsupported actions throw. */
interface MediaPlayerControl {
    suspend fun turnOn(): Unit = unsupported("turn_on")
    suspend fun turnOff(): Unit = unsupported("turn_off")
    suspend fun play()
    suspend fun pause()
    suspend fun stop()
    suspend fun next()
    suspend fun previous()
    suspend fun setVolume(level: Double)
    suspend fun setMuted(muted: Boolean)
    suspend fun seek(seconds: Double): Unit = unsupported("seek")
    suspend fun playMedia(url: String, mediaType: String?, extra: JsonObject)

    fun unsupported(what: String): Nothing = throw CommandFailedException("This player does not support $what")
}

/** Registers the standard `media_player.*` services for the players [controlOf] resolves. */
fun EntityPublisher.mediaPlayerServices(controlOf: (entityId: String) -> MediaPlayerControl?) {
    fun reg(service: String, block: suspend (MediaPlayerControl, String, ServiceCall) -> Unit) =
        service("media_player", service, EntityServiceHandler { call ->
            var first: Throwable? = null
            for (id in call.entityIds) {
                val c = controlOf(id) ?: continue
                try { block(c, id, call) } catch (e: CancellationException) { throw e } catch (e: Throwable) { if (first == null) first = e }
            }
            first?.let { throw it }
            null
        })
    fun volume(id: String) = (runtime.states[id]?.attributes?.get("volume_level") as? JsonPrimitive)?.doubleOrNull ?: 0.0
    fun num(call: ServiceCall, key: String) = (call.data[key] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() }
    reg("turn_on") { c, _, _ -> c.turnOn() }
    reg("turn_off") { c, _, _ -> c.turnOff() }
    reg("media_play") { c, _, _ -> c.play() }
    reg("media_pause") { c, _, _ -> c.pause() }
    reg("media_stop") { c, _, _ -> c.stop() }
    reg("media_play_pause") { c, id, _ -> if (runtime.states[id]?.state == "playing") c.pause() else c.play() }
    reg("media_next_track") { c, _, _ -> c.next() }
    reg("media_previous_track") { c, _, _ -> c.previous() }
    reg("volume_set") { c, _, call -> c.setVolume((num(call, "volume_level") ?: throw IllegalArgumentException("volume_level is required")).coerceIn(0.0, 1.0)) }
    reg("volume_up") { c, id, _ -> c.setVolume((volume(id) + 0.1).coerceAtMost(1.0)) }
    reg("volume_down") { c, id, _ -> c.setVolume((volume(id) - 0.1).coerceAtLeast(0.0)) }
    reg("volume_mute") { c, _, call -> c.setMuted((call.data["is_volume_muted"] as? JsonPrimitive)?.booleanOrNull ?: throw IllegalArgumentException("is_volume_muted is required")) }
    reg("media_seek") { c, _, call -> c.seek(num(call, "seek_position") ?: throw IllegalArgumentException("seek_position is required")) }
    reg("play_media") { c, _, call ->
        val raw = (call.data["media_content_id"] as? JsonPrimitive)?.content ?: throw IllegalArgumentException("media_content_id is required")
        val url = if (raw.startsWith("media-source://")) {
            runtime.mediaSourceResolver?.invoke(raw) ?: throw IllegalArgumentException("Unknown media source item")
        } else raw
        c.playMedia(url, (call.data["media_content_type"] as? JsonPrimitive)?.content, (call.data["extra"] as? JsonObject) ?: JsonObject(emptyMap()))
    }
}

/** True for a URL a speaker may be told to fetch: `http` / `https` only (no `file:`, `javascript:`, `data:`). */
fun isPlayableUrl(url: String): Boolean = url.length <= 2048 && (url.startsWith("http://", true) || url.startsWith("https://", true)) && url.none { it < ' ' }

/** Entity state for a player that is reachable but not playing. */
const val PLAYER_IDLE = States.IDLE
