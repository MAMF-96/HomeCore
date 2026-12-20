package com.homecore.smarthome.integration.net

/** Thrown for malformed or over-limit XML. */
class XmlException(message: String) : Exception(message)

/**
 * An element: [name] is the local name (namespace prefix dropped), [attrs] likewise, [text] the concatenated character data
 * directly inside the element, [children] the child elements in order.
 */
class XmlNode(val name: String, val attrs: Map<String, String>, val children: List<XmlNode>, val text: String) {
    fun child(name: String): XmlNode? = children.firstOrNull { it.name == name }
    fun childrenNamed(name: String): List<XmlNode> = children.filter { it.name == name }
    fun childText(name: String): String? = child(name)?.text
    /** First descendant (depth first) named [name]. */
    fun find(name: String): XmlNode? {
        for (c in children) { if (c.name == name) return c; c.find(name)?.let { return it } }
        return null
    }
    fun findAll(name: String): List<XmlNode> = buildList { collect(name, this) }
    private fun collect(name: String, out: MutableList<XmlNode>) { for (c in children) { if (c.name == name) out += c; c.collect(name, out) } }
}

/**
 * A small non-validating XML parser for SOAP, DIDL-Lite and WebDAV multistatus bodies. Bounded: at most [maxBytes]
 * characters, depth [maxDepth] and [maxNodes] elements. DOCTYPE / entity declarations are rejected (no entity
 * expansion attacks); only the five predefined and numeric character references are decoded.
 */
object MiniXml {
    fun parse(xml: String, maxBytes: Int = 1_048_576, maxDepth: Int = 64, maxNodes: Int = 50_000): XmlNode {
        if (xml.length > maxBytes) throw XmlException("XML is larger than $maxBytes bytes")
        val p = Parser(xml, maxDepth, maxNodes)
        return p.parseDocument()
    }

    fun parseOrNull(xml: String, maxBytes: Int = 1_048_576): XmlNode? = try { parse(xml, maxBytes) } catch (_: XmlException) { null }

    fun escape(s: String): String = buildString(s.length + 8) {
        for (c in s) when (c) { '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;"); '"' -> append("&quot;"); '\'' -> append("&apos;"); else -> append(c) }
    }

    fun unescape(s: String): String {
        if ('&' !in s) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '&') { sb.append(c); i++; continue }
            // The terminator is searched only in the next few characters: a long run of '&' stays linear, not quadratic.
            var end = -1
            for (k in i + 1 until minOf(i + 11, s.length)) if (s[k] == ';') { end = k; break }
            if (end < 0) { sb.append(c); i++; continue }
            val ref = s.substring(i + 1, end)
            val rep = when {
                ref == "amp" -> "&"; ref == "lt" -> "<"; ref == "gt" -> ">"; ref == "quot" -> "\""; ref == "apos" -> "'"
                ref.startsWith("#x") || ref.startsWith("#X") -> ref.drop(2).toIntOrNull(16)?.let(::codePoint)
                ref.startsWith("#") -> ref.drop(1).toIntOrNull()?.let(::codePoint)
                else -> null
            }
            if (rep == null) { sb.append(c); i++ } else { sb.append(rep); i = end + 1 }
        }
        return sb.toString()
    }

    private fun codePoint(cp: Int): String? = when {
        cp in 0..0xD7FF || cp in 0xE000..0xFFFD -> cp.toChar().toString()
        cp in 0x10000..0x10FFFF -> { val v = cp - 0x10000; "${(0xD800 + (v shr 10)).toChar()}${(0xDC00 + (v and 0x3FF)).toChar()}" }
        else -> null
    }

    private class Parser(val s: String, val maxDepth: Int, val maxNodes: Int) {
        var i = 0
        var nodes = 0

        fun parseDocument(): XmlNode {
            skipMisc()
            val root = parseElement(0)
            skipMisc()
            if (i < s.length) throw XmlException("Content after the root element")
            return root
        }

        private fun skipMisc() {
            while (true) {
                while (i < s.length && s[i].isWhitespace()) i++
                when {
                    s.startsWith("<?", i) -> { val e = s.indexOf("?>", i); if (e < 0) throw XmlException("Unterminated declaration"); i = e + 2 }
                    s.startsWith("<!--", i) -> { val e = s.indexOf("-->", i); if (e < 0) throw XmlException("Unterminated comment"); i = e + 3 }
                    s.startsWith("<!DOCTYPE", i) || s.startsWith("<!ENTITY", i) -> throw XmlException("DOCTYPE is not allowed")
                    else -> return
                }
            }
        }

        private fun parseElement(depth: Int): XmlNode {
            if (depth > maxDepth) throw XmlException("XML nested deeper than $maxDepth")
            if (++nodes > maxNodes) throw XmlException("XML has more than $maxNodes elements")
            if (i >= s.length || s[i] != '<') throw XmlException("Expected an element at $i")
            i++
            val name = readName()
            val attrs = LinkedHashMap<String, String>()
            while (true) {
                while (i < s.length && s[i].isWhitespace()) i++
                if (i >= s.length) throw XmlException("Unterminated tag")
                if (s[i] == '/' ) {
                    if (!s.startsWith("/>", i)) throw XmlException("Bad tag")
                    i += 2
                    return XmlNode(local(name), attrs, emptyList(), "")
                }
                if (s[i] == '>') { i++; break }
                val an = readName()
                while (i < s.length && s[i].isWhitespace()) i++
                if (i >= s.length || s[i] != '=') throw XmlException("Attribute without value")
                i++
                while (i < s.length && s[i].isWhitespace()) i++
                val q = s.getOrNull(i) ?: throw XmlException("Unterminated attribute")
                if (q != '"' && q != '\'') throw XmlException("Unquoted attribute")
                val e = s.indexOf(q, i + 1)
                if (e < 0) throw XmlException("Unterminated attribute")
                attrs[local(an)] = unescape(s.substring(i + 1, e))
                i = e + 1
            }
            val children = ArrayList<XmlNode>()
            val text = StringBuilder()
            while (true) {
                if (i >= s.length) throw XmlException("Unterminated element <$name>")
                if (s[i] == '<') {
                    when {
                        s.startsWith("</", i) -> {
                            i += 2
                            val close = readName()
                            while (i < s.length && s[i].isWhitespace()) i++
                            if (i >= s.length || s[i] != '>' || close != name) throw XmlException("Mismatched </$close> for <$name>")
                            i++
                            return XmlNode(local(name), attrs, children, text.toString())
                        }
                        s.startsWith("<!--", i) -> { val e = s.indexOf("-->", i); if (e < 0) throw XmlException("Unterminated comment"); i = e + 3 }
                        s.startsWith("<![CDATA[", i) -> { val e = s.indexOf("]]>", i); if (e < 0) throw XmlException("Unterminated CDATA"); text.append(s, i + 9, e); i = e + 3 }
                        s.startsWith("<?", i) -> { val e = s.indexOf("?>", i); if (e < 0) throw XmlException("Unterminated PI"); i = e + 2 }
                        s.startsWith("<!", i) -> throw XmlException("Unsupported markup")
                        else -> children += parseElement(depth + 1)
                    }
                } else {
                    val e = s.indexOf('<', i).let { if (it < 0) s.length else it }
                    text.append(unescape(s.substring(i, e)))
                    i = e
                }
            }
        }

        private fun readName(): String {
            val start = i
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == ':' || s[i] == '_' || s[i] == '-' || s[i] == '.')) i++
            if (i == start) throw XmlException("Expected a name at $start")
            return s.substring(start, i)
        }

        private fun local(n: String) = n.substringAfter(':')
    }
}
