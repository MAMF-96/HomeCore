package com.homecore.smarthome.integration.calendar

import com.homecore.smarthome.integration.camera.DigestAuth
import com.homecore.smarthome.integration.camera.toHex
import com.homecore.smarthome.integration.net.HttpReply
import com.homecore.smarthome.integration.net.MiniXml
import com.homecore.smarthome.integration.net.NetHttp
import com.homecore.smarthome.integration.net.XmlException
import com.homecore.smarthome.integration.net.XmlNode
import com.homecore.smarthome.platform.secureRandomBytes
import io.ktor.http.Url
import io.ktor.http.fullPath
import kotlinx.datetime.Instant
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class CalDavException(message: String, val status: Int? = null) : Exception(message)

/** One `<response>` of a WebDAV multistatus: its href and the properties the server answered with `200`. */
class DavResponse(val href: String, val props: Map<String, XmlNode>) {
    fun text(name: String): String? = props[name]?.text?.trim()?.ifBlank { null }
    fun hrefIn(name: String): String? = props[name]?.child("href")?.text?.trim()?.ifBlank { null }
    val isCalendar: Boolean get() = props["resourcetype"]?.children?.any { it.name == "calendar" } == true
}

/** CalDAV (RFC 4791) over [NetHttp]: PROPFIND discovery, REPORT time-range queries and event creation. Basic or Digest auth. */
class CalDavClient(
    private val http: NetHttp,
    baseUrl: String,
    private val username: String = "",
    private val password: String = "",
) {
    private val base = baseUrl.trim().let { if (it.startsWith("caldav://")) "http://" + it.removePrefix("caldav://") else if (it.startsWith("caldavs://")) "https://" + it.removePrefix("caldavs://") else it }
    private val origin: String = originOf(base)
    private var basicHeader: String? = null

    companion object {
        const val NS = """xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav""""
        const val MAX_REPORT_BYTES = 8_000_000

        fun originOf(url: String): String {
            val u = Url(url)
            val default = (u.protocol.name == "https" && u.port == 443) || (u.protocol.name == "http" && u.port == 80)
            return "${u.protocol.name}://${u.host}" + if (default) "" else ":${u.port}"
        }

        /** Resolves a server-supplied [href] against [origin]; hrefs on another host are refused (credentials stay on one host). */
        fun resolve(origin: String, href: String): String = when {
            href.startsWith("http://") || href.startsWith("https://") -> if (originOf(href) == origin) href else throw CalDavException("The server pointed to another host")
            href.startsWith("/") -> origin + href
            else -> "$origin/$href"
        }

        fun parseMultistatus(xml: String): List<DavResponse> {
            val root = try { MiniXml.parse(xml, MAX_REPORT_BYTES) } catch (e: XmlException) { throw CalDavException("Bad CalDAV answer: ${e.message}") }
            if (root.name != "multistatus") throw CalDavException("Not a CalDAV multistatus answer")
            return root.childrenNamed("response").map { r ->
                val props = LinkedHashMap<String, XmlNode>()
                for (ps in r.childrenNamed("propstat")) {
                    if (ps.childText("status")?.contains(" 200") != true) continue
                    ps.child("prop")?.children?.forEach { props[it.name] = it }
                }
                DavResponse(r.childText("href")?.trim().orEmpty(), props)
            }
        }

        fun timeRangeBody(from: Instant, to: Instant): String =
            """<?xml version="1.0" encoding="utf-8"?><c:calendar-query $NS><d:prop><d:getetag/><c:calendar-data/></d:prop>""" +
                """<c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="VEVENT"><c:time-range start="${ICal.utc(from)}" end="${ICal.utc(to)}"/></c:comp-filter></c:comp-filter></c:filter></c:calendar-query>"""
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun send(method: String, url: String, body: String?, headers: Map<String, String>, maxBytes: Int): HttpReply {
        var auth: String? = basicHeader
        repeat(2) { attempt ->
            val h = LinkedHashMap(headers)
            auth?.let { h["Authorization"] = it }
            val r = http.request(method, url, h, body, timeoutMs = 20_000, maxBytes = maxBytes)
            if (r.status != 401 || username.isBlank() || attempt == 1) return r
            val challenges = r.headers("www-authenticate")
            val digest = challenges.firstNotNullOfOrNull(DigestAuth::parseChallenge)
            auth = if (digest != null) {
                val uri = runCatching { Url(url).fullPath }.getOrDefault("/")
                DigestAuth.authorization(digest, username, password, method, uri, secureRandomBytes(8).toHex())
            } else if (challenges.any { it.startsWith("Basic", true) }) {
                "Basic " + Base64.encode("$username:$password".encodeToByteArray()).also { basicHeader = "Basic $it" }
            } else return r
        }
        error("unreachable")
    }

    private suspend fun dav(method: String, url: String, body: String?, depth: Int?, maxBytes: Int = 2_000_000): HttpReply {
        val h = mutableMapOf("Content-Type" to "application/xml; charset=utf-8")
        depth?.let { h["Depth"] = it.toString() }
        val r = send(method, url, body, h, maxBytes)
        if (r.status == 401) throw CalDavException("Wrong username or password", 401)
        if (r.status == 403) throw CalDavException("Access denied (HTTP 403)", 403)
        if (r.status == 404) throw CalDavException("Calendar not found (HTTP 404)", 404)
        if (r.status != 207 && !r.ok) throw CalDavException("The CalDAV server answered HTTP ${r.status}", r.status)
        return r
    }

    private suspend fun propfind(url: String, depth: Int, props: String): List<DavResponse> =
        parseMultistatus(dav("PROPFIND", url, """<?xml version="1.0" encoding="utf-8"?><d:propfind $NS><d:prop>$props</d:prop></d:propfind>""", depth).body)

    class CalendarInfo(val url: String, val name: String?)

    /**
     * Finds the calendar collection to use: the base URL itself when it is a calendar, else the calendars of the user's
     * calendar home (principal → calendar-home-set); [wanted] (a display name) picks one of several.
     */
    suspend fun findCalendar(wanted: String? = null): CalendarInfo {
        val self = propfind(base, 0, "<d:resourcetype/><d:displayname/><d:current-user-principal/><c:calendar-home-set/>").firstOrNull()
            ?: throw CalDavException("Empty CalDAV answer")
        if (self.isCalendar) return CalendarInfo(base, self.text("displayname"))
        val homeUrl = self.hrefIn("calendar-home-set")?.let { resolve(origin, it) } ?: run {
            val principal = self.hrefIn("current-user-principal")?.let { resolve(origin, it) } ?: throw CalDavException("No calendars found at this address")
            val p = propfind(principal, 0, "<c:calendar-home-set/>").firstOrNull()
            p?.hrefIn("calendar-home-set")?.let { resolve(origin, it) } ?: throw CalDavException("The account has no calendar home")
        }
        val calendars = propfind(homeUrl, 1, "<d:resourcetype/><d:displayname/>").filter { it.isCalendar }
        if (calendars.isEmpty()) throw CalDavException("The account has no calendars")
        val pick = (if (!wanted.isNullOrBlank()) calendars.firstOrNull { it.text("displayname").equals(wanted, true) } else null)
            ?: if (!wanted.isNullOrBlank()) throw CalDavException("No calendar named '$wanted'") else calendars.first()
        return CalendarInfo(resolve(origin, pick.href), pick.text("displayname"))
    }

    /** All VEVENTs of [calendarUrl] that overlap `[from, to)`, as raw iCalendar text blocks. */
    suspend fun events(calendarUrl: String, from: Instant, to: Instant): List<String> {
        val r = dav("REPORT", calendarUrl, timeRangeBody(from, to), 1, MAX_REPORT_BYTES)
        return parseMultistatus(r.body).mapNotNull { it.props["calendar-data"]?.text?.takeIf { t -> t.isNotBlank() } }
    }

    /** `PUT`s a new event; fails when the UID already exists. Returns the event URL. */
    suspend fun createEvent(calendarUrl: String, uid: String, ics: String): String {
        val safe = uid.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        val url = calendarUrl.trimEnd('/') + "/$safe.ics"
        val r = send("PUT", url, ics, mapOf("Content-Type" to "text/calendar; charset=utf-8", "If-None-Match" to "*"), 64_000)
        if (r.status == 401) throw CalDavException("Wrong username or password", 401)
        if (r.status !in listOf(200, 201, 204)) throw CalDavException("The server refused the event (HTTP ${r.status})", r.status)
        return url
    }
}
