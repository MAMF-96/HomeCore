package com.homecore.smarthome.integration.sonos

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.EntityServiceHandler
import com.homecore.smarthome.entity.LegacyKeys
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.integration.entity.DeviceSpec
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.entity.stripUrlQuery
import com.homecore.smarthome.integration.entity.EntitySpec
import com.homecore.smarthome.integration.entity.MediaFeatures
import com.homecore.smarthome.integration.entity.MediaPlayerControl
import com.homecore.smarthome.integration.entity.isPlayableUrl
import com.homecore.smarthome.integration.entity.mediaPlayerServices
import com.homecore.smarthome.integration.net.NetHttp
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

@OptIn(ExperimentalAtomicApi::class)
private val speakerHosts = AtomicReference<Map<String, String>>(emptyMap())

@OptIn(ExperimentalAtomicApi::class)
private fun registerSpeaker(id: String, host: String) {
    while (true) { val cur = speakerHosts.load(); if (speakerHosts.compareAndSet(cur, cur + (id to host))) return }
}

@OptIn(ExperimentalAtomicApi::class)
private fun unregisterSpeaker(id: String) {
    while (true) { val cur = speakerHosts.load(); if (speakerHosts.compareAndSet(cur, cur - id)) return }
}

/**
 * A Sonos speaker as one `media_player`: AVTransport / RenderingControl over UPnP SOAP on port 1400, state by polling
 * (every [pollMs]; GENA event subscriptions would need an inbound HTTP callback, which the hub does not offer). Playback commands
 * go to the group coordinator, volume to this speaker. `media_player.join` / `unjoin` change the group.
 */
@OptIn(ExperimentalAtomicApi::class)
class SonosIntegration(
    config: IntegrationConfig,
    logger: DebugLogger,
    private val http: NetHttp,
    private val clock: Clock = Clock.System,
    private val pollMs: Long = 3_000,
) : EntityIntegration(config, logger) {

    private val client = SonosClient(http, config.host, config.port)
    private var coordinator: SonosClient = client
    private var uuid: String? = null
    private val poke = MutableStateFlow(0)
    private var description: SonosProtocol.Description? = null

    override fun registerServices() {
        registerSpeaker(config.id, config.host)
        publisher.mediaPlayerServices { id -> if (publisher.owns(id)) control else null }
        publisher.service("media_player", "join", EntityServiceHandler { call ->
            val ids = ((call.data["group_members"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty())
            if (ids.isEmpty()) throw IllegalArgumentException("group_members is required")
            // `call.entityIds` is the coordinator (the speaker the others join); `group_members` join it.
            val myUuid = uuid ?: throw CommandFailedException("Speaker not ready")
            for (m in ids) {
                // Only entities of a running Sonos integration qualify; the host is the one configured for it (never an attribute).
                val platform = publisher.runtime.registries.entity(m)?.platform
                val other = platform?.let { speakerHosts.load()[it] } ?: throw CommandFailedException("$m is not a Sonos speaker")
                if (!SonosProtocol.isValidHost(other)) throw CommandFailedException("$m has an invalid address")
                SonosClient(http, other).joinGroup(myUuid)
            }
            poke.value++
            null
        })
        publisher.service("media_player", "unjoin", EntityServiceHandler { _ -> client.leaveGroup(); poke.value++; null })
    }

    override suspend fun onStop() { unregisterSpeaker(config.id) }

    private val control = object : MediaPlayerControl {
        override suspend fun play() { coordinator.play(); poke.value++ }
        override suspend fun pause() { coordinator.pause(); poke.value++ }
        override suspend fun stop() { coordinator.stop(); poke.value++ }
        override suspend fun next() { coordinator.next(); poke.value++ }
        override suspend fun previous() { coordinator.previous(); poke.value++ }
        override suspend fun setVolume(level: Double) { client.setVolume((level * 100).toInt()); poke.value++ }
        override suspend fun setMuted(muted: Boolean) { client.setMute(muted); poke.value++ }
        override suspend fun seek(seconds: Double) { coordinator.seek(seconds.toInt()); poke.value++ }
        override suspend fun playMedia(url: String, mediaType: String?, extra: JsonObject) {
            if (!isPlayableUrl(url)) throw CommandFailedException("Only http(s) media URLs can be played")
            val title = ((extra["metadata"] as? JsonObject)?.get("title") as? JsonPrimitive)?.content ?: (extra["title"] as? JsonPrimitive)?.content
            coordinator.setUri(url, SonosProtocol.didl(title))
            coordinator.play()
            poke.value++
        }
    }

    override suspend fun CoroutineScope.run() {
        var failures = 0
        while (isActive) {
            try {
                if (description == null) {
                    description = client.description()
                    uuid = description?.uuid
                }
                poll()
                _health.value = IntegrationHealth.Online
                failures = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failures++
                _health.value = IntegrationHealth.Failed(safeMessage(e))
                publisher.markUnavailable()
            }
            val wait = if (failures == 0) pollMs else (pollMs shl failures.coerceAtMost(4)).coerceAtMost(60_000)
            val seen = poke.value
            var waited = 0L
            while (waited < wait && poke.value == seen) { delay(100); waited += 100 }
        }
    }

    private suspend fun poll() {
        val groups = runCatching { client.zoneGroups() }.getOrDefault(emptyList())
        val mine = groups.firstOrNull { g -> g.members.any { it.uuid == uuid } }
        val coordMember = mine?.members?.firstOrNull { it.uuid == mine.coordinatorUuid }
        coordinator = coordMember?.host?.takeIf { it != client.host }?.let { SonosClient(http, it, config.port) } ?: client
        val transport = coordinator.transportInfo()["CurrentTransportState"]
        val pos = coordinator.positionInfo()
        val track = SonosProtocol.parseDidl(pos["TrackMetaData"], pos["TrackURI"])
        val volume = client.volume()
        val muted = client.muted()
        val state = SonosProtocol.playerState(transport)
        val visible = mine?.members?.filter { !it.invisible }.orEmpty()
        val isCoordinator = coordMember == null || coordMember.uuid == uuid
        val d = description
        val attrs = buildJsonObject {
            volume?.let { put("volume_level", it / 100.0) }
            muted?.let { put("is_volume_muted", it) }
            (track.title ?: track.streamContent)?.let { put("media_title", it) }
            track.artist?.let { put("media_artist", it) }
            track.album?.let { put("media_album_name", it) }
            track.uri?.let { put("media_content_id", stripUrlQuery(it)) }
            (SonosProtocol.parseTime(pos["TrackDuration"]) ?: track.durationSeconds)?.takeIf { it > 0 }?.let { put("media_duration", it) }
            SonosProtocol.parseTime(pos["RelTime"])?.let { if (state != States.IDLE) { put("media_position", it); put("media_position_updated_at", clock.now().toString()) } }
            track.albumArtUri?.let { art -> put("entity_picture", stripUrlQuery(if (art.startsWith("/")) "http://${config.host}:${config.port}$art" else art)) }
            putJsonArray("group_members") { visible.forEach { add(it.name) } }
            put("sonos_coordinator", isCoordinator)
            uuid?.let { put("sonos_uuid", it) }
            put("sonos_host", config.host)
            put("supported_features", FEATURES)
            put("device_class", "speaker")
        }
        publisher.sync(listOf(DeviceSpec(
            localId = "player", name = d?.roomName ?: config.name, manufacturer = "Sonos", model = d?.modelName, swVersion = d?.softwareVersion, address = config.host,
            entities = listOf(EntitySpec(LegacyKeys.MAIN, "media_player", state, attrs)),
        )))
    }

    companion object {
        const val FEATURES = MediaFeatures.PAUSE or MediaFeatures.SEEK or MediaFeatures.VOLUME_SET or MediaFeatures.VOLUME_MUTE or
            MediaFeatures.PREVIOUS_TRACK or MediaFeatures.NEXT_TRACK or MediaFeatures.PLAY_MEDIA or MediaFeatures.VOLUME_STEP or
            MediaFeatures.STOP or MediaFeatures.PLAY or 524288 /* GROUPING */
    }
}
