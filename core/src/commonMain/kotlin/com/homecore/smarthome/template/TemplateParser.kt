package com.homecore.smarthome.template

/** A template that cannot be parsed or rendered (syntax error, unknown function, sandbox limit, bad input). */
class TemplateException(message: String) : Exception(message)

// ---------------------------------------------------------------------------------------------- AST

internal sealed interface Expr {
    data class Literal(val value: Any?) : Expr
    data class Name(val name: String) : Expr
    data class ListLit(val items: List<Expr>) : Expr
    data class DictLit(val entries: List<Pair<Expr, Expr>>) : Expr
    data class Attr(val target: Expr, val name: String) : Expr
    data class Index(val target: Expr, val index: Expr) : Expr
    data class Slice(val target: Expr, val start: Expr?, val end: Expr?) : Expr
    data class Call(val target: Expr, val args: List<Expr>, val kwargs: List<Pair<String, Expr>>) : Expr
    data class Filter(val target: Expr, val name: String, val args: List<Expr>, val kwargs: List<Pair<String, Expr>>) : Expr
    data class Test(val target: Expr, val name: String, val args: List<Expr>, val negated: Boolean) : Expr
    data class Unary(val op: String, val operand: Expr) : Expr
    data class Binary(val op: String, val left: Expr, val right: Expr) : Expr
    data class Compare(val first: Expr, val rest: List<Pair<String, Expr>>) : Expr
    data class And(val left: Expr, val right: Expr) : Expr
    data class Or(val left: Expr, val right: Expr) : Expr
    data class Not(val operand: Expr) : Expr
    data class Cond(val test: Expr, val then: Expr, val otherwise: Expr?) : Expr
}

internal sealed interface Node {
    data class Text(val text: String) : Node
    data class Output(val expr: Expr) : Node
    data class If(val branches: List<Pair<Expr, List<Node>>>, val otherwise: List<Node>) : Node
    data class For(val targets: List<String>, val iterable: Expr, val filter: Expr?, val body: List<Node>, val otherwise: List<Node>) : Node
    data class Set(val name: String, val attr: String?, val expr: Expr) : Node
}

// ---------------------------------------------------------------------------------------------- template-level lexing

private sealed interface Chunk {
    data class Text(val text: String) : Chunk
    data class Out(val code: String) : Chunk
    data class Tag(val code: String) : Chunk
}

/** Splits the source into text, `{{ }}` and `{% %}` chunks; drops `{# #}`; honours `-` whitespace control. */
private fun chunk(source: String): List<Chunk> {
    val out = ArrayList<Chunk>()
    var i = 0
    var trimNextLeading = false
    val text = StringBuilder()
    fun flushText(trimTrailing: Boolean) {
        var t = text.toString()
        if (trimNextLeading) t = t.trimStart()
        if (trimTrailing) t = t.trimEnd()
        if (t.isNotEmpty()) out += Chunk.Text(t)
        text.clear()
        trimNextLeading = false
    }
    while (i < source.length) {
        val c = source[i]
        if (c == '{' && i + 1 < source.length && source[i + 1] in "{%#") {
            val kind = source[i + 1]
            val close = when (kind) { '{' -> "}}"; '%' -> "%}"; else -> "#}" }
            var start = i + 2
            val trimBefore = start < source.length && source[start] == '-'
            if (trimBefore) start++
            val end = findClose(source, start, close, kind != '#') ?: throw TemplateException("Unclosed '{$kind' at offset $i")
            var codeEnd = end
            val trimAfter = codeEnd > start && source[codeEnd - 1] == '-'
            if (trimAfter) codeEnd--
            flushText(trimBefore)
            val code = source.substring(start, codeEnd)
            when (kind) {
                '{' -> out += Chunk.Out(code)
                '%' -> out += Chunk.Tag(code.trim())
            }
            trimNextLeading = trimAfter
            i = end + 2
        } else {
            text.append(c)
            i++
        }
    }
    flushText(false)
    return out
}

/** Index of [close] at or after [from], skipping quoted strings when [code] is true. */
private fun findClose(s: String, from: Int, close: String, code: Boolean): Int? {
    var i = from
    var quote: Char? = null
    while (i < s.length) {
        val c = s[i]
        if (quote != null) {
            if (c == '\\') i++ else if (c == quote) quote = null
        } else if (code && (c == '\'' || c == '"')) {
            quote = c
        } else if (s.startsWith(close, i)) {
            return i
        }
        i++
    }
    return null
}

// ---------------------------------------------------------------------------------------------- expression tokens

private enum class T { NAME, NUMBER, STRING, OP, END }

private data class Tok(val type: T, val text: String, val value: Any? = null)

private val TWO_CHAR_OPS = setOf("==", "!=", "<=", ">=", "//", "**")
private const val ONE_CHAR_OPS = "+-*/%~<>()[]{},:.|="

private fun tokenize(code: String): List<Tok> {
    val out = ArrayList<Tok>()
    var i = 0
    while (i < code.length) {
        val c = code[i]
        when {
            c.isWhitespace() -> i++
            c.isLetter() || c == '_' -> {
                val s = i
                while (i < code.length && (code[i].isLetterOrDigit() || code[i] == '_')) i++
                out += Tok(T.NAME, code.substring(s, i))
            }
            c.isDigit() -> {
                val s = i
                while (i < code.length && (code[i].isDigit() || code[i] == '_')) i++
                var isFloat = false
                if (i + 1 < code.length && code[i] == '.' && code[i + 1].isDigit()) {
                    isFloat = true
                    i++
                    while (i < code.length && code[i].isDigit()) i++
                }
                if (i < code.length && (code[i] == 'e' || code[i] == 'E')) {
                    var j = i + 1
                    if (j < code.length && (code[j] == '+' || code[j] == '-')) j++
                    if (j < code.length && code[j].isDigit()) {
                        isFloat = true
                        i = j
                        while (i < code.length && code[i].isDigit()) i++
                    }
                }
                val raw = code.substring(s, i).replace("_", "")
                val v: Any = if (isFloat) raw.toDouble() else raw.toLongOrNull() ?: raw.toDouble()
                out += Tok(T.NUMBER, raw, v)
            }
            c == '\'' || c == '"' -> {
                val sb = StringBuilder()
                i++
                while (true) {
                    if (i >= code.length) throw TemplateException("Unterminated string")
                    val ch = code[i]
                    if (ch == c) { i++; break }
                    if (ch == '\\' && i + 1 < code.length) {
                        val n = code[i + 1]
                        sb.append(when (n) { 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; '\\' -> '\\'; '\'' -> '\''; '"' -> '"'; else -> { sb.append('\\'); n } })
                        i += 2
                    } else {
                        sb.append(ch); i++
                    }
                }
                out += Tok(T.STRING, sb.toString(), sb.toString())
            }
            else -> {
                val two = if (i + 1 < code.length) code.substring(i, i + 2) else ""
                if (two in TWO_CHAR_OPS) { out += Tok(T.OP, two); i += 2 }
                else if (c in ONE_CHAR_OPS) { out += Tok(T.OP, c.toString()); i++ }
                else throw TemplateException("Unexpected character '$c'")
            }
        }
    }
    out += Tok(T.END, "")
    return out
}

// ---------------------------------------------------------------------------------------------- parser

/** Nesting limit for parenthesis, operator chains, filter chains and blocks. */
private const val MAX_DEPTH = 64

/** Longest template source accepted, in characters. */
internal const val MAX_SOURCE_CHARS = 64 * 1024

private fun checkSource(source: String) {
    if (source.length > MAX_SOURCE_CHARS) throw TemplateException("Template too long (more than $MAX_SOURCE_CHARS characters)")
}

/** A left-associative chain (`a + b + c…`) builds a tree as deep as the chain: each step counts against [MAX_DEPTH]. */
private fun chainStep(n: Int) {
    if (n > MAX_DEPTH) throw TemplateException("Expression too deeply nested")
}

private class ExprParser(code: String) {
    private val toks = tokenize(code)
    private var p = 0
    private var depth = 0

    val atEnd: Boolean get() = toks[p].type == T.END
    private fun peek(o: Int = 0) = toks[minOf(p + o, toks.lastIndex)]
    private fun next() = toks[p].also { if (p < toks.lastIndex) p++ }
    private fun isOp(s: String, o: Int = 0) = peek(o).let { it.type == T.OP && it.text == s }
    private fun isName(s: String, o: Int = 0) = peek(o).let { it.type == T.NAME && it.text == s }
    fun accept(s: String): Boolean = if (isOp(s) || isName(s)) { p++; true } else false
    fun expect(s: String) { if (!accept(s)) throw TemplateException("Expected '$s' but found '${peek().text}'") }
    fun name(): String { val t = next(); if (t.type != T.NAME) throw TemplateException("Expected a name, found '${t.text}'"); return t.text }
    fun peekName(): String? = peek().takeIf { it.type == T.NAME }?.text
    fun expectEnd() { if (!atEnd) throw TemplateException("Unexpected '${peek().text}'") }

    private inline fun <R> nested(f: () -> R): R {
        if (++depth > MAX_DEPTH) throw TemplateException("Template nesting too deep")
        try { return f() } finally { depth-- }
    }

    fun expression(allowCond: Boolean = true): Expr = nested {
        val e = or()
        if (allowCond && isName("if")) {
            p++
            val test = or()
            val otherwise = if (accept("else")) expression() else null
            Expr.Cond(test, e, otherwise)
        } else e
    }

    private fun or(): Expr { var l = and(); var n = 0; while (accept("or")) { chainStep(++n); l = Expr.Or(l, and()) }; return l }
    private fun and(): Expr { var l = not(); var n = 0; while (accept("and")) { chainStep(++n); l = Expr.And(l, not()) }; return l }
    private fun not(): Expr = if (isName("not") && !isName("in", 1)) { p++; Expr.Not(nested { not() }) } else compare()

    private fun compare(): Expr {
        val first = math1()
        val rest = ArrayList<Pair<String, Expr>>()
        var result: Expr? = null
        var n = 0
        while (true) {
            chainStep(++n)
            val t = peek()
            when {
                t.type == T.OP && t.text in setOf("==", "!=", "<", ">", "<=", ">=") -> { p++; rest += t.text to math1() }
                isName("in") -> { p++; rest += "in" to math1() }
                isName("not") && isName("in", 1) -> { p += 2; rest += "not in" to math1() }
                isName("is") -> {
                    p++
                    val negated = accept("not")
                    val testName = when {
                        peek().type == T.NAME -> name()
                        isOp("==") || isOp("!=") || isOp("<") || isOp(">") || isOp("<=") || isOp(">=") -> next().text
                        else -> throw TemplateException("Expected a test name after 'is'")
                    }
                    val args = ArrayList<Expr>()
                    if (isOp("(")) { p++; if (!isOp(")")) { do args += expression() while (accept(",")) }; expect(")") }
                    else if (peek().type in setOf(T.NUMBER, T.STRING) || (peek().type == T.NAME && peek().text !in KEYWORDS)) args += math1()
                    val base = if (rest.isEmpty()) result ?: first else Expr.Compare(first, rest.toList()).also { rest.clear() }
                    result = Expr.Test(base, testName, args, negated)
                }
                else -> break
            }
        }
        val base = result ?: first
        return if (rest.isEmpty()) base else Expr.Compare(base, rest)
    }

    private fun math1(): Expr {
        var l = concat()
        var n = 0
        while (isOp("+") || isOp("-")) { chainStep(++n); val op = next().text; l = Expr.Binary(op, l, concat()) }
        return l
    }

    private fun concat(): Expr {
        var l = math2()
        var n = 0
        while (isOp("~")) { chainStep(++n); p++; l = Expr.Binary("~", l, math2()) }
        return l
    }

    private fun math2(): Expr {
        var l = pow()
        var n = 0
        while (isOp("*") || isOp("/") || isOp("//") || isOp("%")) { chainStep(++n); val op = next().text; l = Expr.Binary(op, l, pow()) }
        return l
    }

    private fun pow(): Expr {
        var l = unary(true)
        var n = 0
        while (isOp("**")) { chainStep(++n); p++; l = Expr.Binary("**", l, unary(true)) }
        return l
    }

    private fun unary(withFilter: Boolean): Expr = nested {
        var e = when {
            isOp("-") -> { p++; Expr.Unary("-", unary(false)) }
            isOp("+") -> { p++; Expr.Unary("+", unary(false)) }
            else -> postfix(primary())
        }
        if (withFilter) e = filters(e)
        e
    }

    private fun filters(base: Expr): Expr {
        var e = base
        var n = 0
        while (isOp("|")) {
            chainStep(++n)
            p++
            val n = name()
            val (args, kwargs) = if (isOp("(")) { p++; callArgs() } else emptyList<Expr>() to emptyList()
            e = postfix(Expr.Filter(e, n, args, kwargs))
        }
        return e
    }

    private fun postfix(base: Expr): Expr {
        var e = base
        var n = 0
        while (true) {
            chainStep(++n)
            e = when {
                isOp(".") -> { p++; val t = next(); if (t.type != T.NAME && t.type != T.NUMBER) throw TemplateException("Expected attribute name"); Expr.Attr(e, t.text) }
                isOp("[") -> {
                    p++
                    if (isOp(":")) { p++; val end = if (isOp("]")) null else expression(); expect("]"); Expr.Slice(e, null, end) }
                    else {
                        val idx = expression()
                        if (accept(":")) { val end = if (isOp("]")) null else expression(); expect("]"); Expr.Slice(e, idx, end) }
                        else { expect("]"); Expr.Index(e, idx) }
                    }
                }
                isOp("(") -> { p++; val (a, k) = callArgs(); Expr.Call(e, a, k) }
                else -> return e
            }
        }
    }

    /** After '(' : positional and keyword arguments up to ')'. */
    private fun callArgs(): Pair<List<Expr>, List<Pair<String, Expr>>> {
        val args = ArrayList<Expr>()
        val kwargs = ArrayList<Pair<String, Expr>>()
        if (!isOp(")")) {
            do {
                if (isOp(")")) break
                if (peek().type == T.NAME && isOp("=", 1)) { val k = name(); p++; kwargs += k to expression() }
                else args += expression()
            } while (accept(","))
        }
        expect(")")
        return args to kwargs
    }

    private fun primary(): Expr = nested {
        val t = next()
        when (t.type) {
            T.NUMBER, T.STRING -> {
                if (t.type == T.STRING) {
                    // Adjacent string literals concatenate, as in Python.
                    var s = t.value as String
                    while (peek().type == T.STRING) s += next().value as String
                    Expr.Literal(s)
                } else Expr.Literal(t.value)
            }
            T.NAME -> when (t.text) {
                "true", "True" -> Expr.Literal(true)
                "false", "False" -> Expr.Literal(false)
                "none", "None" -> Expr.Literal(null)
                else -> Expr.Name(t.text)
            }
            T.OP -> when (t.text) {
                "(" -> {
                    if (isOp(")")) { p++; Expr.ListLit(emptyList()) }
                    else {
                        val e = expression()
                        if (isOp(",")) {
                            val items = arrayListOf(e)
                            while (accept(",")) { if (isOp(")")) break; items += expression() }
                            expect(")"); Expr.ListLit(items)
                        } else { expect(")"); e }
                    }
                }
                "[" -> {
                    val items = ArrayList<Expr>()
                    if (!isOp("]")) { do { if (isOp("]")) break; items += expression() } while (accept(",")) }
                    expect("]"); Expr.ListLit(items)
                }
                "{" -> {
                    val entries = ArrayList<Pair<Expr, Expr>>()
                    if (!isOp("}")) {
                        do { if (isOp("}")) break; val k = expression(); expect(":"); entries += k to expression() } while (accept(","))
                    }
                    expect("}"); Expr.DictLit(entries)
                }
                else -> throw TemplateException("Unexpected '${t.text}'")
            }
            T.END -> throw TemplateException("Unexpected end of expression")
        }
    }

    companion object {
        val KEYWORDS = setOf("and", "or", "not", "in", "is", "if", "else")
    }
}

/** Parses a whole template into nodes. */
internal fun parseTemplate(source: String): List<Node> {
    checkSource(source)
    val chunks = chunk(source)
    var i = 0
    var blockDepth = 0

    fun parseBlock(stopAt: Set<String>): Pair<List<Node>, String?> {
        if (++blockDepth > MAX_DEPTH) throw TemplateException("Blocks nested too deeply")
        try {
            val nodes = ArrayList<Node>()
            while (i < chunks.size) {
                when (val c = chunks[i]) {
                    is Chunk.Text -> { nodes += Node.Text(c.text); i++ }
                    is Chunk.Out -> {
                        val ep = ExprParser(c.code)
                        val e = ep.expression()
                        ep.expectEnd()
                        nodes += Node.Output(e); i++
                    }
                    is Chunk.Tag -> {
                        val keyword = c.code.substringBefore(' ').substringBefore('(').trim()
                        if (keyword in stopAt) return nodes to keyword
                        i++
                        when (keyword) {
                            "if" -> {
                                val branches = ArrayList<Pair<Expr, List<Node>>>()
                                var cond = ExprParser(c.code.removePrefix("if")).let { val e = it.expression(); it.expectEnd(); e }
                                var otherwise: List<Node> = emptyList()
                                while (true) {
                                    val (body, stop) = parseBlock(setOf("elif", "else", "endif"))
                                    branches += cond to body
                                    val tag = (chunks.getOrNull(i) as? Chunk.Tag) ?: throw TemplateException("Missing {% endif %}")
                                    i++
                                    when (stop) {
                                        "elif" -> cond = ExprParser(tag.code.removePrefix("elif")).let { val e = it.expression(); it.expectEnd(); e }
                                        "else" -> {
                                            val (b, s2) = parseBlock(setOf("endif"))
                                            if (s2 != "endif") throw TemplateException("Missing {% endif %}")
                                            i++
                                            otherwise = b
                                            break
                                        }
                                        else -> break
                                    }
                                }
                                nodes += Node.If(branches, otherwise)
                            }
                            "for" -> {
                                val ep = ExprParser(c.code.removePrefix("for"))
                                val targets = arrayListOf(ep.name())
                                while (ep.accept(",")) targets += ep.name()
                                ep.expect("in")
                                val iterable = ep.expression(allowCond = false)
                                val filter = if (ep.accept("if")) ep.expression(allowCond = false) else null
                                ep.expectEnd()
                                val (body, stop) = parseBlock(setOf("else", "endfor"))
                                var otherwise: List<Node> = emptyList()
                                if (stop == null) throw TemplateException("Missing {% endfor %}")
                                i++
                                if (stop == "else") {
                                    val (b, s2) = parseBlock(setOf("endfor"))
                                    if (s2 != "endfor") throw TemplateException("Missing {% endfor %}")
                                    i++
                                    otherwise = b
                                }
                                nodes += Node.For(targets, iterable, filter, body, otherwise)
                            }
                            "set" -> {
                                val ep = ExprParser(c.code.removePrefix("set"))
                                val n = ep.name()
                                val attr = if (ep.accept(".")) ep.name() else null
                                ep.expect("=")
                                val e = ep.expression()
                                ep.expectEnd()
                                nodes += Node.Set(n, attr, e)
                            }
                            else -> throw TemplateException("Unsupported tag '{% $keyword %}'")
                        }
                    }
                }
            }
            return nodes to null
        } finally {
            blockDepth--
        }
    }

    val (nodes, stop) = parseBlock(emptySet())
    if (stop != null) throw TemplateException("Unexpected {% $stop %}")
    return nodes
}

/** Parses one bare expression (`states('x') | float > 3`). */
internal fun parseExpression(code: String): Expr {
    checkSource(code)
    val ep = ExprParser(code)
    val e = ep.expression()
    ep.expectEnd()
    return e
}
