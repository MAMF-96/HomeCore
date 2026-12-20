package com.homecore.smarthome.yaml

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

class YamlException(message: String, val line: Int) : Exception("Line $line: $message")

/**
 * The YAML subset Home Assistant configs use, parsed to JSON: block mappings and sequences, flow `[..]`/`{..}`,
 * plain/quoted scalars, `|`/`>` block scalars, comments, `---`. Tags `!input x` and `!secret x` become
 * `{"!input": "x"}` / `{"!secret": "x"}`. Scalars follow YAML 1.2 (`on`/`off`/`yes`/`no` stay strings, unlike
 * PyYAML) so `to: on` means the state "on". Anchors and aliases are not supported.
 */
object Yaml {
    const val INPUT_TAG = "!input"
    const val SECRET_TAG = "!secret"
    private const val MAX_DEPTH = 100

    /** Largest document accepted, in characters. */
    const val MAX_DOCUMENT_CHARS = 1024 * 1024

    /** Lines a single flow value or plain scalar may continue over. */
    private const val MAX_CONTINUATION_LINES = 1_000

    private fun checkDocument(text: String) {
        if (text.length > MAX_DOCUMENT_CHARS) throw YamlException("Document larger than $MAX_DOCUMENT_CHARS characters", 1)
    }

    fun parse(text: String): JsonElement {
        checkDocument(text)
        val p = Parser(text.replace("\r\n", "\n").replace('\t', ' ').split('\n').toMutableList())
        return p.document()
    }

    /** Parses either JSON or YAML (JSON is valid flow YAML, but this keeps JSON exact). */
    fun parseAny(text: String): JsonElement {
        checkDocument(text)
        val t = text.trim()
        if (t.startsWith("{") || t.startsWith("[")) runCatching { return kotlinx.serialization.json.Json.parseToJsonElement(t) }
        return parse(text)
    }

    private class Parser(val lines: MutableList<String>) {
        var i = 0
        var depth = 0

        fun indentOf(s: String) = s.length - s.trimStart(' ').length
        fun isBlank(s: String): Boolean { val t = s.trim(); return t.isEmpty() || t.startsWith("#") }
        fun skipBlank() { while (i < lines.size && (isBlank(lines[i]) || lines[i].trim() == "---" || lines[i].trim() == "...")) i++ }
        fun err(msg: String): Nothing = throw YamlException(msg, i + 1)

        fun document(): JsonElement {
            skipBlank()
            if (i >= lines.size) return JsonNull
            val node = node(indentOf(lines[i]))
            skipBlank()
            if (i < lines.size) err("Unexpected content '${lines[i].trim().take(40)}'")
            return node
        }

        fun node(indent: Int): JsonElement {
            if (++depth > MAX_DEPTH) err("Nesting too deep")
            try {
                skipBlank()
                if (i >= lines.size) return JsonNull
                val line = lines[i]
                val content = line.trimStart(' ')
                return when {
                    content == "-" || content.startsWith("- ") -> sequence(indentOf(line))
                    keyOf(content) != null -> mapping(indentOf(line))
                    else -> {
                        val (v, _) = inlineValue(stripComment(content), indent - 1)
                        i++
                        v
                    }
                }
            } finally { depth-- }
        }

        fun sequence(indent: Int): JsonElement {
            val items = ArrayList<JsonElement>()
            while (true) {
                skipBlank()
                if (i >= lines.size) break
                val line = lines[i]
                if (indentOf(line) != indent) { if (indentOf(line) > indent) err("Bad indentation"); break }
                val content = line.trimStart(' ')
                if (!(content == "-" || content.startsWith("- "))) break
                val after = content.drop(1)
                val rest = after.trimStart(' ')
                if (rest.isEmpty() || rest.startsWith("#")) {
                    i++
                    skipBlank()
                    items += if (i < lines.size && indentOf(lines[i]) > indent) node(indentOf(lines[i])) else JsonNull
                } else {
                    // Re-read the item's content as if it started at its own column.
                    val col = indent + 1 + (after.length - rest.length)
                    lines[i] = " ".repeat(col) + rest
                    items += node(col)
                }
            }
            return JsonArray(items)
        }

        fun mapping(indent: Int): JsonElement {
            val map = LinkedHashMap<String, JsonElement>()
            while (true) {
                skipBlank()
                if (i >= lines.size) break
                val line = lines[i]
                val ind = indentOf(line)
                if (ind != indent) { if (ind > indent) err("Bad indentation"); break }
                val content = line.trimStart(' ')
                val (key, restRaw) = keyOf(content) ?: break
                if (content.startsWith("- ")) break
                val rest = stripComment(restRaw).trim()
                if (key in map) err("Duplicate key '$key'")
                map[key] = when {
                    rest.isEmpty() -> {
                        i++
                        skipBlank()
                        when {
                            i >= lines.size -> JsonNull
                            indentOf(lines[i]) > indent -> node(indentOf(lines[i]))
                            indentOf(lines[i]) == indent && lines[i].trimStart().let { it == "-" || it.startsWith("- ") } -> sequence(indent)
                            else -> JsonNull
                        }
                    }
                    rest.startsWith("|") || rest.startsWith(">") -> { i++; blockScalar(rest, indent) }
                    else -> {
                        val (v, consumedExtra) = inlineValue(rest, indent)
                        i++
                        if (!consumedExtra && v is JsonPrimitive && v.isString && !rest.startsWith("\"") && !rest.startsWith("'")) {
                            // Folded continuation lines of a plain scalar.
                            val parts = arrayListOf(v.content)
                            var continuation = 0
                            while (i < lines.size && !isBlank(lines[i]) && indentOf(lines[i]) > indent && keyOf(lines[i].trimStart()) == null) {
                                if (++continuation > MAX_CONTINUATION_LINES) err("Scalar continues for more than $MAX_CONTINUATION_LINES lines")
                                parts += stripComment(lines[i].trim()); i++
                            }
                            if (parts.size > 1) JsonPrimitive(parts.joinToString(" ")) else v
                        } else v
                    }
                }
            }
            return JsonObject(map)
        }

        /** `|`, `|-`, `|+`, `>`, `>-` with the lines indented deeper than [parentIndent]. */
        fun blockScalar(header: String, parentIndent: Int): JsonElement {
            val folded = header.startsWith(">")
            val chomp = header.drop(1).firstOrNull { it == '-' || it == '+' }
            val raw = ArrayList<String>()
            var blockIndent = -1
            while (i < lines.size) {
                val l = lines[i]
                if (l.isBlank()) { raw += ""; i++; continue }
                val ind = indentOf(l)
                if (ind <= parentIndent) break
                if (blockIndent < 0) blockIndent = ind
                if (ind < blockIndent) break
                raw += l.substring(blockIndent)
                i++
            }
            // Trailing blank lines are not content (chomping decides the final newline).
            var trailing = 0
            while (raw.isNotEmpty() && raw.last().isEmpty()) { raw.removeAt(raw.lastIndex); trailing++ }
            val body = if (folded) {
                val sb = StringBuilder()
                raw.forEachIndexed { idx, l ->
                    if (idx > 0) sb.append(if (l.isEmpty() || raw[idx - 1].isEmpty() || l.startsWith(" ")) "\n" else " ")
                    sb.append(l)
                }
                sb.toString().replace(Regex(" \n"), "\n")
            } else raw.joinToString("\n")
            val text = when (chomp) {
                '-' -> body
                '+' -> body + "\n" + "\n".repeat(trailing)
                else -> if (body.isEmpty()) "" else body + "\n"
            }
            return JsonPrimitive(text)
        }

        /** Key of a `key: value` line (quoted keys allowed) and the text after the colon, or null. */
        fun keyOf(content: String): Pair<String, String>? {
            if (content.startsWith("- ") || content == "-") return null
            if (content.startsWith("\"") || content.startsWith("'")) {
                val q = content[0]
                var j = 1
                val sb = StringBuilder()
                while (j < content.length && content[j] != q) {
                    if (q == '"' && content[j] == '\\' && j + 1 < content.length) { sb.append(content[j + 1]); j += 2; continue }
                    sb.append(content[j]); j++
                }
                if (j >= content.length) return null
                val after = content.substring(j + 1).trimStart()
                return if (after.startsWith(":") && (after.length == 1 || after[1] == ' ')) sb.toString() to after.drop(1) else null
            }
            if (content.startsWith("[") || content.startsWith("{") || content.startsWith("#")) return null
            var j = 0
            while (j < content.length) {
                val c = content[j]
                if (c == '#' && j > 0 && content[j - 1] == ' ') return null
                if (c == ':' && (j + 1 == content.length || content[j + 1] == ' ')) {
                    val key = content.substring(0, j).trim()
                    return if (key.isEmpty()) null else key to content.substring(j + 1)
                }
                j++
            }
            return null
        }

        fun stripComment(s: String): String {
            var quote: Char? = null
            for (j in s.indices) {
                val c = s[j]
                if (quote != null) { if (c == quote) quote = null; else if (c == '\\' && quote == '"') continue }
                else if (c == '"' || c == '\'') { if (j == 0 || s[j - 1] == ' ' || s[j - 1] in "[{,:") quote = c }
                else if (c == '#' && (j == 0 || s[j - 1] == ' ')) return s.substring(0, j).trimEnd()
            }
            return s.trimEnd()
        }

        /** An inline value; flow collections / quoted strings may continue on following lines. Returns (value, used extra lines). */
        fun inlineValue(text: String, indent: Int): Pair<JsonElement, Boolean> {
            var t = text.trim()
            var extra = false
            if (t.startsWith("!")) {
                val tag = t.substringBefore(' ')
                val arg = t.substringAfter(' ', "").trim()
                if (tag != INPUT_TAG && tag != SECRET_TAG) err("Unsupported tag '$tag'")
                return JsonObject(mapOf(tag to JsonPrimitive(unquote(arg)))) to false
            }
            if (t.startsWith("&") || t.startsWith("*")) err("Anchors and aliases are not supported")
            if (t.startsWith("[") || t.startsWith("{") || t.startsWith("\"") || t.startsWith("'")) {
                // Bracket/quote state is carried from line to line, so a long value is scanned once, not once per line.
                val scan = BracketScan().also { it.feed(t) }
                val text = StringBuilder(t)
                var continuation = 0
                while (!scan.closed && i + 1 < lines.size) {
                    if (++continuation > MAX_CONTINUATION_LINES) err("Flow value continues for more than $MAX_CONTINUATION_LINES lines")
                    i++
                    val piece = " " + stripComment(lines[i].trim())
                    text.append(piece)
                    scan.feed(piece)
                    extra = true
                }
                t = text.toString()
                if (t.startsWith("[") || t.startsWith("{")) {
                    val fp = Flow(t) { m -> err(m) }
                    val v = fp.value()
                    fp.end()
                    return v to extra
                }
            }
            return scalar(t) to extra
        }


        fun scalar(t: String): JsonElement {
            if (t.startsWith("\"") || t.startsWith("'")) return JsonPrimitive(unquote(t))
            return plain(t)
        }
    }

    /**
     * Tracks brackets and quotes over text fed in pieces: [closed] once every `[`/`{` is matched and no quote is open.
     * Inside `"…"` a backslash escapes the next character; inside `'…'` a doubled quote is a literal quote.
     */
    private class BracketScan {
        private var depth = 0
        private var quote: Char? = null
        private var escaped = false
        private var closingQuote = false

        /** True when a single quote was just seen inside `'…'`: it closes the string unless another quote follows. */
        val closed: Boolean get() = depth <= 0 && (quote == null || (quote == '\'' && closingQuote))

        fun feed(text: String) { for (c in text) step(c) }

        private fun step(c: Char) {
            when (quote) {
                null -> unquoted(c)
                '"' -> when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> quote = null
                }
                else -> {
                    if (closingQuote) {
                        closingQuote = false
                        if (c == '\'') return
                        quote = null
                        unquoted(c)
                    } else if (c == '\'') closingQuote = true
                }
            }
        }

        private fun unquoted(c: Char) {
            when (c) {
                '"', '\'' -> quote = c
                '[', '{' -> depth++
                ']', '}' -> depth--
            }
        }
    }

    private class Flow(val s: String, val fail: (String) -> Nothing) {
        var p = 0
        private var depth = 0
        fun ws() { while (p < s.length && s[p] == ' ') p++ }
        fun end() { ws(); if (p < s.length) fail("Unexpected '${s.substring(p).take(20)}' after flow value") }

        /** One flow value; nesting is capped at [MAX_DEPTH] so a `[[[[…` line cannot overflow the stack. */
        fun value(): JsonElement {
            if (++depth > MAX_DEPTH) fail("Nesting too deep")
            try { return valueBody() } finally { depth-- }
        }

        private fun valueBody(): JsonElement {
            ws()
            if (p >= s.length) return JsonNull
            return when (s[p]) {
                '[' -> {
                    p++
                    val items = ArrayList<JsonElement>()
                    while (true) {
                        ws()
                        if (p >= s.length) fail("Unclosed '['")
                        if (s[p] == ']') { p++; break }
                        items += value()
                        ws()
                        if (p < s.length && s[p] == ',') p++ else if (p < s.length && s[p] == ']') { p++; break } else fail("Expected ',' or ']'")
                    }
                    JsonArray(items)
                }
                '{' -> {
                    p++
                    val map = LinkedHashMap<String, JsonElement>()
                    while (true) {
                        ws()
                        if (p >= s.length) fail("Unclosed '{'")
                        if (s[p] == '}') { p++; break }
                        val k = token(":,}").let { unquote(it.trim()) }
                        ws()
                        val v = if (p < s.length && s[p] == ':') { p++; value() } else JsonNull
                        map[k] = v
                        ws()
                        if (p < s.length && s[p] == ',') p++ else if (p < s.length && s[p] == '}') { p++; break } else fail("Expected ',' or '}'")
                    }
                    JsonObject(map)
                }
                '"', '\'' -> JsonPrimitive(unquote(token(",]}")))
                '!' -> {
                    val tag = token(" ").trim()
                    ws()
                    val arg = token(",]}").trim()
                    if (tag != INPUT_TAG && tag != SECRET_TAG) fail("Unsupported tag '$tag'")
                    JsonObject(mapOf(tag to JsonPrimitive(unquote(arg))))
                }
                else -> plain(token(",]}").trim())
            }
        }

        /** Raw text up to one of [stops] (outside quotes); for keys, ':' only counts when followed by a space or a stop. */
        fun token(stops: String): String {
            val start = p
            var quote: Char? = null
            while (p < s.length) {
                val c = s[p]
                if (quote != null) {
                    if (quote == '"' && c == '\\') p++
                    else if (c == quote) { if (quote == '\'' && p + 1 < s.length && s[p + 1] == '\'') p++ else quote = null }
                } else if ((c == '"' || c == '\'') && p == start) quote = c
                else if (c in stops) {
                    if (c != ':' || p + 1 >= s.length || s[p + 1] == ' ' || s[p + 1] in ",}]") break
                }
                p++
            }
            return s.substring(start, p)
        }
    }

    private val INT = Regex("^[-+]?(0|[1-9][0-9]*)$")
    private val HEX = Regex("^0x[0-9a-fA-F]+$")
    private val FLOAT = Regex("^[-+]?(\\.[0-9]+|[0-9]+(\\.[0-9]*)?)([eE][-+]?[0-9]+)?$")

    private fun plain(t: String): JsonElement = when {
        t.isEmpty() || t == "~" || t == "null" || t == "Null" || t == "NULL" -> JsonNull
        t == "true" || t == "True" || t == "TRUE" -> JsonPrimitive(true)
        t == "false" || t == "False" || t == "FALSE" -> JsonPrimitive(false)
        INT.matches(t) -> t.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(t)
        HEX.matches(t) -> t.drop(2).toLongOrNull(16)?.let { JsonPrimitive(it) } ?: JsonPrimitive(t)
        FLOAT.matches(t) && t.any { it.isDigit() } -> t.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(t)
        t == ".inf" || t == "+.inf" -> JsonPrimitive(Double.POSITIVE_INFINITY)
        t == "-.inf" -> JsonPrimitive(Double.NEGATIVE_INFINITY)
        else -> JsonPrimitive(t)
    }

    private fun unquote(t: String): String {
        if (t.length >= 2 && t.startsWith("'") && t.endsWith("'")) return t.substring(1, t.length - 1).replace("''", "'")
        if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            val sb = StringBuilder()
            var j = 1
            while (j < t.length - 1) {
                val c = t[j]
                if (c == '\\' && j + 1 < t.length - 1) {
                    val n = t[j + 1]
                    when (n) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); '0' -> sb.append('\u0000')
                        '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/'); ' ' -> sb.append(' ')
                        'u' -> { t.substring(j + 2, minOf(j + 6, t.length - 1)).toIntOrNull(16)?.let { sb.append(it.toChar()) }; j += 4 }
                        else -> { sb.append('\\'); sb.append(n) }
                    }
                    j += 2
                } else { sb.append(c); j++ }
            }
            return sb.toString()
        }
        return t
    }

    // ------------------------------------------------------------------------------------------ emitter

    /** Block-style YAML for [e] (round-trips through [parse]). */
    fun encode(e: JsonElement): String = StringBuilder().also { emit(it, e, 0, topLevel = true) }.toString().trimEnd() + "\n"

    private fun emit(sb: StringBuilder, e: JsonElement, indent: Int, topLevel: Boolean = false) {
        val pad = " ".repeat(indent)
        when {
            e is JsonObject && tagOf(e) != null -> sb.append(tagOf(e))
            e is JsonObject && e.isNotEmpty() -> {
                var first = true
                for ((k, v) in e) {
                    if (!first || !topLevel) sb.append('\n').append(pad)
                    first = false
                    sb.append(key(k)).append(':')
                    when {
                        v is JsonObject && v.isNotEmpty() && tagOf(v) == null -> emit(sb, v, indent + 2)
                        v is JsonArray && v.isNotEmpty() -> emit(sb, v, indent)
                        else -> { sb.append(' '); emit(sb, v, indent + 2) }
                    }
                }
            }
            e is JsonArray && e.isNotEmpty() -> {
                var first = true
                for (v in e) {
                    if (!first || !topLevel) sb.append('\n').append(pad)
                    first = false
                    sb.append("- ")
                    if (v is JsonObject && v.isNotEmpty() && tagOf(v) == null) {
                        val inner = StringBuilder()
                        emit(inner, v, indent + 2, topLevel = true)
                        sb.append(inner)
                    } else if (v is JsonArray && v.isNotEmpty()) {
                        val inner = StringBuilder()
                        emit(inner, v, indent + 2, topLevel = true)
                        sb.append(inner)
                    } else emit(sb, v, indent + 2)
                }
            }
            e is JsonObject -> sb.append("{}")
            e is JsonArray -> sb.append("[]")
            e is JsonNull -> sb.append("null")
            e is JsonPrimitive && !e.isString -> sb.append(e.content)
            e is JsonPrimitive -> sb.append(string(e.content, indent))
        }
    }

    private fun tagOf(o: JsonObject): String? {
        if (o.size != 1) return null
        val (k, v) = o.entries.first()
        return if ((k == INPUT_TAG || k == SECRET_TAG) && v is JsonPrimitive && v.isString) "$k ${v.content}" else null
    }

    private fun key(k: String) = if (needsQuotes(k)) quote(k) else k

    private fun string(s: String, indent: Int): String {
        if ('\n' in s && s.trimEnd('\n').isNotEmpty() && !s.startsWith(" ") && s.lines().none { it.endsWith(" ") }) {
            val pad = " ".repeat(indent)
            val body = s.trimEnd('\n')
            val header = if (s.endsWith("\n")) "|" else "|-"
            if (s.endsWith("\n\n")) return quote(s)
            return header + body.lines().joinToString("") { "\n" + (if (it.isEmpty()) "" else pad + it) }
        }
        return if (needsQuotes(s)) quote(s) else s
    }

    private fun needsQuotes(s: String): Boolean =
        s.isEmpty() || s != s.trim() || plain(s).let { it !is JsonPrimitive || !it.isString } ||
            s.first() in "-?:,[]{}#&*!|>'\"%@`" || ": " in s || " #" in s || s.endsWith(":") || s.any { it < ' ' }

    private fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\t' -> append("\\t"); '\r' -> append("\\r")
            else -> if (c < ' ') append("\\u" + c.code.toString(16).padStart(4, '0')) else append(c)
        }
        append('"')
    }

    @Suppress("unused")
    private fun JsonPrimitive.isBool() = !isString && booleanOrNull != null
}
