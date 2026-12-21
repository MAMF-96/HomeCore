package com.homecore.smarthome.assist

/**
 * A Home Assistant style sentence template: words, `(a|b c)` alternatives, `[optional words]`, `{slot}` captures and
 * `<rule>` expansions (resolved from a rule table before parsing). Words are normalised like the input
 * ([TextNormalizer]), so templates are written in plain English or Arabic. A slot captures one to [MAX_SLOT_WORDS] words;
 * which captures are acceptable is decided by the caller's slot check, so `{name}` only matches known names.
 *
 * ```
 * (turn|switch) on [the] {name}
 * (شغل|ولع) {domain} [في] {area}
 * ```
 */
class SentenceTemplate private constructor(val source: String, private val root: Node.Seq) {

    sealed interface Node {
        data class Word(val text: String) : Node
        data class Slot(val name: String) : Node
        data class Seq(val items: List<Node>) : Node
        data class Alt(val options: List<Seq>) : Node
    }

    /** Slot names this template can capture. */
    val slotNames: Set<String> by lazy { buildSet { collectSlots(root, this) } }

    /** A literal word count, used to prefer more specific templates. */
    val literalWords: Int by lazy { countWords(root) }

    /**
     * All ways [tokens] match the whole template, as slot name → captured words. [slotOk] prunes captures as they are
     * made. At most [limit] matches are returned.
     */
    fun match(tokens: List<String>, limit: Int = 32, slotOk: (String, List<String>) -> Boolean = { _, _ -> true }): List<Map<String, List<String>>> {
        val out = ArrayList<Map<String, List<String>>>()
        var steps = 0
        fun go(nodes: List<Node>, i: Int, pos: Int, slots: Map<String, List<String>>, k: (Int, Map<String, List<String>>) -> Unit) {
            if (out.size >= limit || ++steps > MAX_STEPS) return
            if (i == nodes.size) { k(pos, slots); return }
            when (val n = nodes[i]) {
                is Node.Word -> if (pos < tokens.size && wordMatches(n.text, tokens[pos])) go(nodes, i + 1, pos + 1, slots, k)
                is Node.Slot -> {
                    val max = minOf(if (n.name in WILDCARD_SLOTS) MAX_WILDCARD_WORDS else MAX_SLOT_WORDS, tokens.size - pos)
                    for (len in 1..max) {
                        val words = tokens.subList(pos, pos + len)
                        if (slotOk(n.name, words)) go(nodes, i + 1, pos + len, slots + (n.name to words), k)
                    }
                }
                is Node.Seq -> go(n.items, 0, pos, slots) { p, s -> go(nodes, i + 1, p, s, k) }
                is Node.Alt -> for (opt in n.options) go(opt.items, 0, pos, slots) { p, s -> go(nodes, i + 1, p, s, k) }
            }
        }
        go(root.items, 0, 0, emptyMap()) { pos, slots -> if (pos == tokens.size) out += slots }
        return out
    }

    companion object {
        const val MAX_SLOT_WORDS = 8
        const val MAX_WILDCARD_WORDS = 40
        /** Free-text slots (shopping items, automation descriptions). */
        val WILDCARD_SLOTS = setOf("text", "item")
        private const val MAX_STEPS = 20_000
        private const val MAX_TEMPLATE_LENGTH = 1_000

        /** Parses [source], expanding `<rule>` references from [rules] (themselves templates, up to 8 levels). */
        fun parse(source: String, rules: Map<String, String> = emptyMap()): SentenceTemplate {
            require(source.length <= MAX_TEMPLATE_LENGTH) { "Sentence template too long" }
            var text = source
            repeat(8) {
                val expanded = RULE.replace(text) { m -> rules[m.groupValues[1]]?.let { "($it)" } ?: throw IllegalArgumentException("Unknown rule <${m.groupValues[1]}>") }
                if (expanded == text) return@repeat
                text = expanded
            }
            require(!RULE.containsMatchIn(text)) { "Rule expansion too deep in '$source'" }
            val p = Parser(text)
            val seq = p.sequence(stopAt = null)
            require(p.atEnd()) { "Unexpected '${text.getOrNull(p.pos)}' in '$source'" }
            return SentenceTemplate(source, seq)
        }

        private val RULE = Regex("<([a-z0-9_]+)>")

        /** A template word matches a token as is, or the token with an Arabic clitic prefix (`بالمطبخ` for `مطبخ`). */
        fun wordMatches(word: String, token: String): Boolean = word == token || TextNormalizer.variants(token).any { it == word }

        private fun collectSlots(n: Node, into: MutableSet<String>) {
            when (n) {
                is Node.Slot -> into += n.name
                is Node.Seq -> n.items.forEach { collectSlots(it, into) }
                is Node.Alt -> n.options.forEach { collectSlots(it, into) }
                is Node.Word -> {}
            }
        }

        private fun countWords(n: Node): Int = when (n) {
            is Node.Word -> 1
            is Node.Slot -> 0
            is Node.Seq -> n.items.sumOf { countWords(it) }
            is Node.Alt -> n.options.minOf { countWords(it) }
        }
    }

    private class Parser(val s: String) {
        var pos = 0
        fun atEnd() = pos >= s.length

        fun sequence(stopAt: Set<Char>?): Node.Seq {
            val items = ArrayList<Node>()
            val word = StringBuilder()
            fun flush() {
                if (word.isEmpty()) return
                TextNormalizer.tokens(word.toString()).forEach { items += Node.Word(it) }
                word.clear()
            }
            while (pos < s.length) {
                val c = s[pos]
                if (stopAt != null && c in stopAt) break
                when (c) {
                    '(' -> { flush(); pos++; items += alternatives(')', optional = false) }
                    '[' -> { flush(); pos++; items += alternatives(']', optional = true) }
                    '{' -> {
                        flush()
                        val end = s.indexOf('}', pos)
                        require(end > pos) { "Unclosed { in template" }
                        val name = s.substring(pos + 1, end).substringBefore(':').trim()
                        require(name.matches(Regex("[a-z_][a-z0-9_]*"))) { "Bad slot name '$name'" }
                        items += Node.Slot(name)
                        pos = end + 1
                    }
                    ')', ']', '|' -> throw IllegalArgumentException("Unexpected '$c' in template")
                    else -> { word.append(c); pos++ }
                }
            }
            flush()
            return Node.Seq(items)
        }

        private fun alternatives(close: Char, optional: Boolean): Node {
            val options = ArrayList<Node.Seq>()
            while (true) {
                options += sequence(setOf('|', close))
                require(pos < s.length) { "Unclosed group in template" }
                val c = s[pos++]
                if (c == close) break
            }
            if (optional) options += Node.Seq(emptyList())
            return Node.Alt(options)
        }
    }
}
