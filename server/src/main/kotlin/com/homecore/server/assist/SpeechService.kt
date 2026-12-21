package com.homecore.server.assist

import com.homecore.server.ServerContext
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.ServiceHandler
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.model.CommandFailedException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Text to speech on speakers: `tts.speak` (HA shape: target the `tts.homecore_piper` entity, `media_player_entity_id`,
 * `message`, optional `language`) synthesizes with the admin's Wyoming Piper, keeps the audio for a few minutes and
 * tells the player to fetch it from a signed, short-lived LAN URL. Also resolves `media-source://` ids for
 * `media_player.play_media` the same way.
 */
object SpeechService {
    const val ENTITY = "tts.homecore_piper"

    fun install(ctx: ServerContext) {
        val sys = ctx.automation ?: return
        val media = ctx.media ?: return
        ctx.entities.mediaSourceResolver = { id -> runCatching { ctx.lanUrl(media.resolve(id).first) }.getOrNull() }
        ctx.entities.states.set(ENTITY, "unknown", buildJsonObject { put("friendly_name", "HomeCore Piper"); put("supported_features", 0) })
        // Speaking on the house speakers is for admins: anyone else could make them say anything.
        ctx.entities.services.restrictToAdmins("tts", "speak")
        ctx.entities.services.register("tts", "speak", ServiceHandler { call ->
            val tts = sys.assist.tts ?: throw CommandFailedException("Text-to-speech is not configured")
            val message = (call.data["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("message is required")
            if (message.length > 1000) throw IllegalArgumentException("message is too long")
            val players = when (val p = call.data["media_player_entity_id"]) {
                is JsonPrimitive -> listOf(p.content)
                is kotlinx.serialization.json.JsonArray -> p.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                else -> throw IllegalArgumentException("media_player_entity_id is required")
            }.filter { it.startsWith("media_player.") }
            if (players.isEmpty()) throw IllegalArgumentException("media_player_entity_id is required")
            val language = (call.data["language"] as? JsonPrimitive)?.contentOrNull
            val pcm = tts.synthesize(message, sys.assist.settings.value.tts?.voice, language)
            val url = ctx.lanUrl(media.resolve(media.putSpeech(pcm.toWav())).first)
            ctx.entities.states.set(ENTITY, kotlinx.datetime.Clock.System.now().toString(), ctx.entities.states.get(ENTITY)?.attributes ?: buildJsonObject {})
            ctx.callService(
                "media_player", "play_media",
                buildJsonObject { put("media_content_id", url); put("media_content_type", "music"); put("announce", true) },
                ServiceTarget(entityIds = players.toSet()), Context(parentId = call.context.id),
            ).getOrThrow()
        })
    }
}
