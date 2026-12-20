package com.homecore.smarthome.integration.sonos

import com.homecore.smarthome.integration.net.MiniXml
import com.homecore.smarthome.integration.net.XmlException
import com.homecore.smarthome.integration.net.XmlNode

class SonosException(message: String, val code: Int? = null) : Exception(message)

/** UPnP / SOAP encoding and parsing for Sonos (AVTransport, RenderingControl, ZoneGroupTopology, DeviceProperties). */
object SonosProtocol {
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val RENDERING = "urn:schemas-upnp-org:service:RenderingControl:1"
    const val ZONE_TOPOLOGY = "urn:schemas-upnp-org:service:ZoneGroupTopology:1"
    const val DEVICE_PROPERTIES = "urn:schemas-upnp-org:service:DeviceProperties:1"

    const val PATH_AV_TRANSPORT = "/MediaRenderer/AVTransport/Control"
    const val PATH_RENDERING = "/MediaRenderer/RenderingControl/Control"
    const val PATH_ZONE_TOPOLOGY = "/ZoneGroupTopology/Control"
    const val PATH_DEVICE_PROPERTIES = "/DeviceProperties/Control"
    const val PATH_DESCRIPTION = "/xml/device_description.xml"
    const val SSDP_ST = "urn:schemas-upnp-org:device:ZonePlayer:1"

    /** SOAP envelope for [action] of [service]; argument values are XML-escaped. */
    fun envelope(service: String, action: String, args: List<Pair<String, String>>): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>""")
        append("<u:").append(action).append(" xmlns:u=\"").append(service).append("\">")
        for ((k, v) in args) append('<').append(k).append('>').append(MiniXml.escape(v)).append("</").append(k).append('>')
        append("</u:").append(action).append("></s:Body></s:Envelope>")
    }

    fun soapAction(service: String, action: String) = "\"$service#$action\""

    /** The `<u:ActionResponse>` children as a name → text map. A SOAP fault raises [SonosException] with the UPnP error code. */
    fun parseResponse(xml: String): Map<String, String> {
        val root = try { MiniXml.parse(xml, maxBytes = 2_000_000) } catch (e: XmlException) { throw SonosException("Bad SOAP answer: ${e.message}") }
        root.find("Fault")?.let { f ->
            val code = f.find("errorCode")?.text?.trim()?.toIntOrNull()
            throw SonosException(f.find("errorDescription")?.text?.trim() ?: f.find("faultstring")?.text?.trim() ?: "SOAP fault", code)
        }
        val body = root.child("Body") ?: throw SonosException("No SOAP body")
        val resp = body.children.firstOrNull() ?: return emptyMap()
        return resp.children.associate { it.name to it.text }
    }

    // ------------------------------------------------------------------ values

    /** `H:MM:SS(.fff)` or `NOT_IMPLEMENTED` → seconds. */
    fun parseTime(s: String?): Int? {
        if (s.isNullOrBlank() || s == "NOT_IMPLEMENTED") return null
        val p = s.substringBefore('.').split(':').mapNotNull { it.trim().toIntOrNull() }
        return if (p.size == 3) p[0] * 3600 + p[1] * 60 + p[2] else null
    }

    fun formatTime(seconds: Int): String {
        val s = seconds.coerceAtLeast(0)
        return "${s / 3600}:${(s / 60 % 60).toString().padStart(2, '0')}:${(s % 60).toString().padStart(2, '0')}"
    }

    /** Sonos transport state → HA media player state. */
    fun playerState(transport: String?): String = when (transport) {
        "PLAYING" -> "playing"
        "PAUSED_PLAYBACK", "PAUSED_RECORDING" -> "paused"
        "TRANSITIONING" -> "buffering"
        else -> "idle"
    }

    class Track(
        val title: String?, val artist: String?, val album: String?, val albumArtUri: String?, val streamContent: String?,
        val uri: String?, val durationSeconds: Int?,
    )

    /** Parses the DIDL-Lite of `TrackMetaData` / `CurrentURIMetaData`. Empty or `NOT_IMPLEMENTED` gives an empty track. */
    fun parseDidl(didl: String?, trackUri: String? = null): Track {
        val empty = Track(null, null, null, null, null, trackUri, null)
        if (didl.isNullOrBlank() || didl == "NOT_IMPLEMENTED") return empty
        val root = MiniXml.parseOrNull(didl, 200_000) ?: return empty
        val item = root.child("item") ?: root.find("item") ?: return empty
        val res = item.child("res")
        return Track(
            title = item.childText("title")?.ifBlank { null }, artist = item.childText("creator")?.ifBlank { null },
            album = item.childText("album")?.ifBlank { null }, albumArtUri = item.childText("albumArtURI")?.ifBlank { null },
            streamContent = item.childText("streamContent")?.ifBlank { null },
            uri = res?.text?.ifBlank { null } ?: trackUri, durationSeconds = parseTime(res?.attrs?.get("duration")),
        )
    }

    /** Minimal DIDL-Lite for `SetAVTransportURI` so the Sonos app shows a title. */
    fun didl(title: String?, mediaClass: String = "object.item.audioItem.musicTrack"): String =
        """<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">""" +
            """<item id="-1" parentID="-1" restricted="true"><dc:title>${MiniXml.escape(title ?: "HomeCore")}</dc:title><upnp:class>$mediaClass</upnp:class>""" +
            """<desc id="cdudn" nameSpace="urn:schemas-rinconnetworks-com:metadata-1-0/">RINCON_AssociatedZPUDN</desc></item></DIDL-Lite>"""

    // ------------------------------------------------------------------ zone groups

    class Member(val uuid: String, val name: String, val host: String?, val invisible: Boolean)
    class ZoneGroup(val id: String, val coordinatorUuid: String, val members: List<Member>)

    /** `ZoneGroupState` (itself an escaped XML document) → groups. */
    fun parseZoneGroups(state: String): List<ZoneGroup> {
        val root = MiniXml.parseOrNull(state, 1_000_000) ?: return emptyList()
        return root.findAll("ZoneGroup").map { g ->
            ZoneGroup(
                id = g.attrs["ID"] ?: "", coordinatorUuid = g.attrs["Coordinator"] ?: "",
                members = g.childrenNamed("ZoneGroupMember").map { m ->
                    Member(
                        uuid = m.attrs["UUID"] ?: "", name = m.attrs["ZoneName"] ?: "",
                        host = m.attrs["Location"]?.let { hostOfLocation(it) }, invisible = m.attrs["Invisible"] == "1",
                    )
                },
            )
        }
    }

    private val HOST_NAME = Regex("^(?=.{1,253}$)[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$")
    private val IPV4 = Regex("^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$")

    /** An IPv4 address or a plain host name: nothing that could smuggle a path, port, credentials or markup into a URL. */
    fun isValidHost(host: String): Boolean = host.length in 1..253 && (IPV4.matches(host) || HOST_NAME.matches(host))

    /** The host of a `Location` URL (`http://10.0.0.5:1400/xml/...`): userinfo, query and fragment are cut, an invalid host is null. */
    fun hostOfLocation(location: String): String? {
        val authority = location.trim().substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
        if ('@' in authority) return null
        return authority.substringBefore(':').takeIf { isValidHost(it) }
    }

    class Description(val uuid: String?, val friendlyName: String?, val roomName: String?, val modelName: String?, val modelNumber: String?, val softwareVersion: String?)

    fun parseDescription(xml: String): Description {
        val root = MiniXml.parse(xml, 200_000)
        val dev = root.find("device") ?: throw SonosException("Not a UPnP device")
        return Description(
            uuid = dev.childText("UDN")?.removePrefix("uuid:")?.trim(), friendlyName = dev.childText("friendlyName"),
            roomName = dev.childText("roomName"), modelName = dev.childText("modelName"), modelNumber = dev.childText("modelNumber"),
            softwareVersion = dev.childText("softwareVersion"),
        )
    }

    /** One SSDP reply (`LOCATION`, `USN`, `SERVER`) of a Sonos player. */
    class SsdpHit(val host: String, val location: String, val uuid: String?)

    fun parseSsdp(reply: String): SsdpHit? {
        val lines = reply.lineSequence().map { it.trim() }.toList()
        if (lines.firstOrNull()?.startsWith("HTTP/1.1 200") != true && lines.firstOrNull()?.startsWith("NOTIFY") != true) return null
        fun header(name: String) = lines.firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()
        val location = header("LOCATION") ?: return null
        val server = header("SERVER") ?: ""
        val st = header("ST") ?: header("NT") ?: ""
        if (!server.contains("Sonos", ignoreCase = true) && !st.contains("ZonePlayer")) return null
        val host = hostOfLocation(location) ?: return null
        val uuid = header("USN")?.substringAfter("uuid:", "")?.substringBefore("::")?.ifBlank { null }
        return SsdpHit(host, location, uuid)
    }

    fun msearch(st: String = SSDP_ST, mx: Int = 2): String =
        "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: $mx\r\nST: $st\r\n\r\n"
}
