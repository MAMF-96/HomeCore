package com.homecore.smarthome.integration.discovery

import com.homecore.smarthome.integration.net.UdpReply
import com.homecore.smarthome.integration.net.udpExchange

/** A service found over mDNS. [txt] holds the TXT key/value pairs, [host] the best IPv4 address. */
data class MdnsService(val instance: String, val type: String, val host: String?, val port: Int?, val txt: Map<String, String>)

/** Minimal multicast-DNS (RFC 6762) client: one PTR query, bounded parsing. Replies are asked for by unicast (QU bit). */
object Mdns {
    const val ADDRESS = "224.0.0.251"
    const val PORT = 5353
    private const val MAX_RECORDS = 400
    private const val MAX_NAME = 255

    const val TYPE_A = 1; const val TYPE_PTR = 12; const val TYPE_TXT = 16; const val TYPE_SRV = 33

    class Record(val name: String, val type: Int, val ttl: Long, val data: ByteArray, val packet: ByteArray, val dataOffset: Int)

    /** A query for the PTR records of each service type (`_hue._tcp.local`), asking for unicast replies. */
    fun query(types: List<String>): ByteArray {
        val out = ArrayList<Byte>()
        fun u16(v: Int) { out += (v ushr 8).toByte(); out += v.toByte() }
        u16(0); u16(0); u16(types.size); u16(0); u16(0); u16(0)
        for (t in types) {
            for (label in t.trimEnd('.').split('.')) {
                val b = label.encodeToByteArray()
                require(b.size in 1..63) { "Bad DNS label" }
                out += b.size.toByte(); b.forEach { out += it }
            }
            out += 0
            u16(TYPE_PTR); u16(0x8001)
        }
        return out.toByteArray()
    }

    /** Records of all sections of a DNS message; malformed input yields what was readable (never throws). */
    fun parse(packet: ByteArray): List<Record> {
        val records = ArrayList<Record>()
        try {
            if (packet.size < 12) return records
            fun u16(o: Int): Int {
                if (o < 0 || o + 1 >= packet.size) throw IllegalArgumentException("Short packet")
                return ((packet[o].toInt() and 0xFF) shl 8) or (packet[o + 1].toInt() and 0xFF)
            }
            val qd = u16(4)
            val total = u16(6) + u16(8) + u16(10)
            var o = 12
            repeat(qd) { o = skipName(packet, o) + 4 }
            repeat(minOf(total, MAX_RECORDS)) {
                val (name, after) = readName(packet, o)
                if (after + 10 > packet.size) return records
                val type = u16(after)
                val ttl = (u16(after + 4).toLong() shl 16) or u16(after + 6).toLong()
                val len = u16(after + 8)
                val start = after + 10
                if (start + len > packet.size) return records
                records += Record(name, type, ttl, packet.copyOfRange(start, start + len), packet, start)
                o = start + len
            }
        } catch (e: IndexOutOfBoundsException) {
            // keep what was parsed
        } catch (e: IllegalArgumentException) {
        }
        return records
    }

    private fun skipName(p: ByteArray, start: Int): Int {
        var o = start
        var steps = 0
        while (true) {
            if (o < 0 || o >= p.size || ++steps > 130) throw IllegalArgumentException("Bad name")
            val len = p[o].toInt() and 0xFF
            when {
                len == 0 -> return o + 1
                len and 0xC0 == 0xC0 -> return o + 2
                else -> o += len + 1
            }
        }
    }

    /** Reads a (possibly compressed) name at [start]; returns it and the offset after it in the original position. */
    fun readName(p: ByteArray, start: Int): Pair<String, Int> {
        val labels = ArrayList<String>()
        var o = start
        var end = -1
        var jumps = 0
        var length = 0
        while (true) {
            // Explicit bounds checks: an out-of-range read traps (uncatchable) on wasm instead of throwing.
            if (o < 0 || o >= p.size) throw IllegalArgumentException("Name outside the packet")
            val len = p[o].toInt() and 0xFF
            when {
                len == 0 -> { if (end < 0) end = o + 1; break }
                len and 0xC0 == 0xC0 -> {
                    if (o + 1 >= p.size) throw IllegalArgumentException("Short pointer")
                    if (end < 0) end = o + 2
                    if (++jumps > 10) throw IllegalArgumentException("Compression loop")
                    o = ((len and 0x3F) shl 8) or (p[o + 1].toInt() and 0xFF)
                }
                else -> {
                    if (len > 63 || o + 1 + len > p.size) throw IllegalArgumentException("Bad label")
                    length += len + 1
                    if (length > MAX_NAME) throw IllegalArgumentException("Name too long")
                    labels += p.copyOfRange(o + 1, o + 1 + len).decodeToString()
                    o += len + 1
                }
            }
        }
        return labels.joinToString(".") to end
    }

    private fun txt(data: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var o = 0
        while (o < data.size) {
            val len = data[o].toInt() and 0xFF
            if (len == 0 || o + 1 + len > data.size) break
            val s = data.copyOfRange(o + 1, o + 1 + len).decodeToString()
            val eq = s.indexOf('=')
            if (eq > 0) out[s.substring(0, eq).lowercase()] = s.substring(eq + 1) else out[s.lowercase()] = ""
            o += 1 + len
        }
        return out
    }

    /** Assembles services of [type] from the records of several replies ([senders] are the datagram sources, used when no A record came). */
    fun services(type: String, replies: List<Pair<String, List<Record>>>): List<MdnsService> {
        val wanted = type.trimEnd('.').lowercase()
        val out = LinkedHashMap<String, MdnsService>()
        val all = replies.flatMap { (sender, recs) -> recs.map { sender to it } }
        val addresses = HashMap<String, String>()
        // One pass builds the lookup tables, so assembling is O(n) (not a scan of all records per PTR).
        val srvByName = HashMap<String, Record>()
        val txtByName = HashMap<String, Record>()
        for ((_, r) in all) when (r.type) {
            TYPE_A -> if (r.data.size == 4) addresses[r.name.lowercase()] = r.data.joinToString(".") { (it.toInt() and 0xFF).toString() }
            TYPE_SRV -> srvByName.getOrPut(r.name.lowercase()) { r }
            TYPE_TXT -> txtByName.getOrPut(r.name.lowercase()) { r }
        }
        for ((sender, r) in all) {
            if (r.type != TYPE_PTR || r.name.lowercase() != wanted) continue
            val instance = try { readName(r.packet, r.dataOffset).first } catch (e: Exception) { continue }
            val srv = srvByName[instance.lowercase()]
            val txtRec = txtByName[instance.lowercase()]
            var port: Int? = null
            var target: String? = null
            if (srv != null && srv.data.size >= 7) {
                port = ((srv.data[4].toInt() and 0xFF) shl 8) or (srv.data[5].toInt() and 0xFF)
                target = try { readName(srv.packet, srv.dataOffset + 6).first } catch (e: Exception) { null }
            }
            val host = target?.let { addresses[it.lowercase()] } ?: sender
            out[instance.lowercase()] = MdnsService(instance.removeSuffix(".$wanted").removeSuffix(".$type"), type, host, port, txtRec?.let { txt(it.data) }.orEmpty())
        }
        return out.values.toList()
    }

    /** Browses [types] for [windowMs]. Empty on platforms without UDP. */
    suspend fun browse(types: List<String>, windowMs: Long = 2_500, exchange: suspend (ByteArray, String, Int, Long) -> List<UdpReply> = { p, h, port, w -> udpExchange(p, h, port, w) }): Map<String, List<MdnsService>> {
        val replies = exchange(query(types), ADDRESS, PORT, windowMs).map { it.host to parse(it.data) }
        return types.associateWith { services(it, replies) }
    }
}
