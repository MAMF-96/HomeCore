package com.homecore.smarthome.integration.cast

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.integration.entity.DeviceSpec
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.entity.stripUrlQuery
import com.homecore.smarthome.integration.entity.EntitySpec
import com.homecore.smarthome.integration.entity.MediaFeatures
import com.homecore.smarthome.integration.entity.MediaPlayerControl
import com.homecore.smarthome.integration.entity.isPlayableUrl
import com.homecore.smarthome.integration.entity.mediaPlayerServices
import com.homecore.smarthome.integration.net.openUnverifiedTls
import com.homecore.smarthome.integration.str
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.entity.LegacyKeys
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * A Google Cast device (Chromecast, Nest speaker, Android TV) as one `media_player` entity: volume, mute, play / pause / stop /
 * seek, `play_media` (Default Media Receiver) and status from the RECEIVER and MEDIA namespaces. A heartbeat detects a dead link and
 * the integration reconnects with back-off. Best effort: the TLS certificate of the device is not verified (the device uses
 * a private CA); never expose the Cast port beyond the LAN.
 */
class CastIntegration(
    config: IntegrationConfig,
    logger: DebugLogger,
    private val channelFactory: suspend (host: String, port: Int) -> CastChannel = { h, p -> TlsCastChannel(openUnverifiedTls(h, p, 8_000)) },
    private val clock: Clock = Clock.System,
    private val heartbeatMs: Long = 5_000,
) : EntityIntegration(config, logger) {

    private var client: CastClient? = null

    override fun registerServices() {
        publisher.mediaPlayerServices { id -> if (publisher.owns(id)) control else null }
    }

    private val control = object : MediaPlayerControl {
        private fun c() = client ?: throw CommandFailedException("${config.name} is not connected")
        override suspend fun turnOff() = c().quitApp()
        override suspend fun play() = c().play()
        override suspend fun pause() = c().pause()
        override suspend fun stop() = c().stop()
        override suspend fun next() = c().next()
        override suspend fun previous() = c().previous()
        override suspend fun setVolume(level: Double) = c().setVolume(level)
        override suspend fun setMuted(muted: Boolean) = c().setMuted(muted)
        override suspend fun seek(seconds: Double) = c().seek(seconds)
        override suspend fun playMedia(url: String, mediaType: String?, extra: JsonObject) {
            if (!isPlayableUrl(url)) throw CommandFailedException("Only http(s) media URLs can be played")
            val meta = extra.obj("metadata")
            c().playMedia(url, CastProtocol.guessContentType(url, mediaType), meta.str("title") ?: extra.str("title"), meta.str("thumb") ?: meta.str("imageUrl"))
        }
    }

    override suspend fun CoroutineScope.run() {
        var failures = 0
        while (isActive) {
            try {
                val channel = channelFactory(config.host, config.port)
                val c = CastClient(channel).also { client = it }
                try {
                    coroutineScope {
                        val reader = launch { c.readLoop(); throw CastProtocolException("The Cast device closed the connection") }
                        launch { c.state.collect { publish(it) } }
                        c.open()
                        _health.value = IntegrationHealth.Online
                        failures = 0
                        log("${config.name} connected")
                        launch { c.heartbeat(heartbeatMs) }
                        reader.join()
                    }
                } finally {
                    c.close(); client = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failures++
                _health.value = IntegrationHealth.Failed(safeMessage(e))
                publisher.markUnavailable()
                delay((2_000L shl failures.coerceAtMost(4)).coerceAtMost(30_000))
            }
        }
    }

    private fun publish(s: CastState) {
        val name = config.name
        val state = when {
            s.standby -> States.OFF
            s.playerState == "PLAYING" -> "playing"
            s.playerState == "PAUSED" -> "paused"
            s.playerState == "BUFFERING" -> "buffering"
            else -> States.IDLE
        }
        val attrs = buildJsonObject {
            s.volumeLevel?.let { put("volume_level", it) }
            s.muted?.let { put("is_volume_muted", it) }
            s.title?.let { put("media_title", it) }
            s.artist?.let { put("media_artist", it) }
            s.album?.let { put("media_album_name", it) }
            s.duration?.let { put("media_duration", it.toInt()) }
            s.contentId?.let { put("media_content_id", stripUrlQuery(it)) }
            s.contentType?.let { put("media_content_type", it.substringBefore('/').let { t -> if (t == "audio") "music" else t }) }
            s.imageUrl?.let { put("entity_picture", stripUrlQuery(it)) }
            if (s.currentTime != null && state != States.IDLE) { put("media_position", s.currentTime.toInt()); put("media_position_updated_at", clock.now().toString()) }
            s.appName?.let { put("app_name", it) }
            s.appId?.let { put("app_id", it) }
            s.statusText?.let { put("status_text", it) }
            put("supported_features", FEATURES)
            put("device_class", "speaker")
        }
        publisher.sync(listOf(DeviceSpec(
            localId = "player", name = name, manufacturer = "Google", model = config.options["model"], address = config.host,
            entities = listOf(EntitySpec(LegacyKeys.MAIN, "media_player", state, attrs)),
        )))
    }

    companion object {
        const val FEATURES = MediaFeatures.PAUSE or MediaFeatures.SEEK or MediaFeatures.VOLUME_SET or MediaFeatures.VOLUME_MUTE or
            MediaFeatures.PREVIOUS_TRACK or MediaFeatures.NEXT_TRACK or MediaFeatures.TURN_OFF or MediaFeatures.PLAY_MEDIA or
            MediaFeatures.VOLUME_STEP or MediaFeatures.STOP or MediaFeatures.PLAY
    }
}
