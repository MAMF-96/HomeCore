package com.homecore.smarthome.integration.sonos

import com.homecore.smarthome.integration.net.NetHttp

/** One Sonos speaker's UPnP services (port 1400, plain HTTP on the LAN). */
class SonosClient(private val http: NetHttp, val host: String, private val port: Int = 1400) {
    private fun url(path: String): String {
        if (!SonosProtocol.isValidHost(host)) throw SonosException("Invalid Sonos host")
        return "http://$host:$port$path"
    }

    suspend fun soap(path: String, service: String, action: String, args: List<Pair<String, String>> = emptyList()): Map<String, String> {
        val r = http.request(
            "POST", url(path),
            mapOf("SOAPACTION" to SonosProtocol.soapAction(service, action), "Content-Type" to "text/xml; charset=\"utf-8\""),
            SonosProtocol.envelope(service, action, args), timeoutMs = 6_000, maxBytes = 2_000_000,
        )
        // UPnP faults come with HTTP 500 and a SOAP body.
        if (!r.ok && r.status != 500) throw SonosException("The speaker answered HTTP ${r.status}")
        return SonosProtocol.parseResponse(r.body)
    }

    private suspend fun av(action: String, vararg args: Pair<String, String>) = soap(SonosProtocol.PATH_AV_TRANSPORT, SonosProtocol.AV_TRANSPORT, action, listOf("InstanceID" to "0") + args)
    private suspend fun rc(action: String, vararg args: Pair<String, String>) = soap(SonosProtocol.PATH_RENDERING, SonosProtocol.RENDERING, action, listOf("InstanceID" to "0") + args)

    suspend fun description(): SonosProtocol.Description {
        val r = http.request("GET", url(SonosProtocol.PATH_DESCRIPTION), timeoutMs = 5_000, maxBytes = 200_000)
        if (!r.ok) throw SonosException("Not a Sonos speaker (HTTP ${r.status})")
        return SonosProtocol.parseDescription(r.body)
    }

    suspend fun transportInfo() = av("GetTransportInfo")
    suspend fun positionInfo() = av("GetPositionInfo")
    suspend fun mediaInfo() = av("GetMediaInfo")
    suspend fun volume(): Int? = rc("GetVolume", "Channel" to "Master")["CurrentVolume"]?.toIntOrNull()
    suspend fun muted(): Boolean? = rc("GetMute", "Channel" to "Master")["CurrentMute"]?.let { it == "1" || it.equals("true", true) }
    suspend fun zoneGroups(): List<SonosProtocol.ZoneGroup> =
        SonosProtocol.parseZoneGroups(soap(SonosProtocol.PATH_ZONE_TOPOLOGY, SonosProtocol.ZONE_TOPOLOGY, "GetZoneGroupState")["ZoneGroupState"].orEmpty())

    suspend fun play() { av("Play", "Speed" to "1") }
    suspend fun pause() { av("Pause") }
    suspend fun stop() { av("Stop") }
    suspend fun next() { av("Next") }
    suspend fun previous() { av("Previous") }
    suspend fun seek(seconds: Int) { av("Seek", "Unit" to "REL_TIME", "Target" to SonosProtocol.formatTime(seconds)) }
    suspend fun setVolume(level: Int) { rc("SetVolume", "Channel" to "Master", "DesiredVolume" to level.coerceIn(0, 100).toString()) }
    suspend fun setMute(muted: Boolean) { rc("SetMute", "Channel" to "Master", "DesiredMute" to if (muted) "1" else "0") }
    suspend fun setUri(uri: String, metadata: String = "") { av("SetAVTransportURI", "CurrentURI" to uri, "CurrentURIMetaData" to metadata) }
    suspend fun joinGroup(coordinatorUuid: String) = setUri("x-rincon:$coordinatorUuid")
    suspend fun leaveGroup() { av("BecomeCoordinatorOfStandaloneGroup") }
}
