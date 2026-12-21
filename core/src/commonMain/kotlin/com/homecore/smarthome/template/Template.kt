package com.homecore.smarthome.template

import com.homecore.smarthome.entity.EntityState
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** What a template can read: entity states, the clock and the home's time zone. */
interface TemplateHost {
    fun state(entityId: String): EntityState?
    fun allStates(): Collection<EntityState>
    fun now(): Instant
    val timeZone: TimeZone
}

/** Sandbox limits. A render that exceeds one fails with [TemplateException]. */
data class TemplateLimits(
    /** Evaluation steps (expression nodes + loop iterations). */
    val maxSteps: Int = 200_000,
    /** Characters of output (and of any string built while rendering). */
    val maxOutput: Int = 256 * 1024,
    /** Items a `range()` or list may produce. */
    val maxItems: Int = 10_000,
    /** Wall-clock budget of one render. */
    val timeout: Duration = 1000.milliseconds,
)

/** What a render read, so callers re-render only when it may change. */
data class RenderInfo(
    val value: Any?,
    val entities: Set<String>,
    val domains: Set<String>,
    val allStates: Boolean,
    val usesNow: Boolean,
) {
    /** True when a change of [entityId] may change the result. */
    fun dependsOn(entityId: String): Boolean = allStates || entityId in entities || entityId.substringBefore('.') in domains
}

/**
 * A Jinja-like template (documented subset, docs/AUTOMATIONS.md): `{{ expr }}`, `{% if/elif/else %}`, `{% for %}`,
 * `{% set %}`, `{# #}`, whitespace control, Home Assistant's state functions, filters and tests. Interpreted over a
 * closed set of values: no reflection, no attribute access to host objects, loops and output bounded by [limits].
 * Parsed once (lazily); thread-safe.
 */
class Template(val source: String, private val limits: TemplateLimits = TemplateLimits()) {
    /** True when there is nothing to evaluate (no `{{`/`{%`/`{#`). */
    val isStatic: Boolean = !isTemplate(source)

    private val parsed: List<Node> by lazy { if (isStatic) listOf(Node.Text(source)) else guarded { parseTemplate(source) } }

    /** Fails with [TemplateException] when the source does not parse (or is too deeply nested to parse). */
    fun ensureValid(): Template { parsed; return this }

    /** Renders to a string. */
    fun render(host: TemplateHost, variables: Map<String, Any?> = emptyMap()): String =
        if (isStatic) source else renderWithInfo(host, variables, native = false).value as String

    /**
     * Renders and converts the result like Home Assistant (`parse_result`): a template that is a single `{{ expr }}`
     * gives the expression's value (lists, numbers, booleans); otherwise numeric and literal strings are converted.
     */
    fun renderNative(host: TemplateHost, variables: Map<String, Any?> = emptyMap()): Any? =
        if (isStatic) source else renderWithInfo(host, variables, native = true).value

    /**
     * Renders and reports what was read. Every failure comes out as a [TemplateException] (a bug, a stack overflow
     * on a deeply nested expression, or anything else thrown while evaluating); cancellation passes through.
     */
    fun renderWithInfo(host: TemplateHost, variables: Map<String, Any?> = emptyMap(), native: Boolean = true): RenderInfo {
        if (isStatic) return RenderInfo(source, emptySet(), emptySet(), false, false)
        return guarded {
            val ev = Evaluator(host, limits)
            val nodes = parsed
            val single = nodes.singleOrNull() as? Node.Output
            val value: Any? = if (native && single != null) {
                when (val v = ev.eval(single.expr, Scope(variables))) {
                    is String -> parseResult(v)
                    Undefined -> ""
                    is TemplateState, is TemplateDateTime, is TimeDelta, is AttributesView, is Namespace -> pyStr(v)
                    else -> v
                }
            } else {
                val out = StringBuilder()
                ev.run(nodes, Scope(variables), out)
                if (native) parseResult(out.toString()) else out.toString()
            }
            RenderInfo(value, ev.entities, ev.domains, ev.allStates, ev.usesNow)
        }
    }

    override fun toString() = source

    companion object {
        fun isTemplate(s: String): Boolean = "{{" in s || "{%" in s || "{#" in s

        /** Runs [block]; any throwable other than a cancellation becomes a [TemplateException]. */
        private inline fun <R> guarded(block: () -> R): R = try {
            block()
        } catch (e: TemplateException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw TemplateException("Template error: ${e.message ?: e::class.simpleName ?: "failed"}")
        }

        private val INT = Regex("^-?(0|[1-9][0-9]*)$")
        private val FLOAT = Regex("^-?([0-9]+\\.[0-9]*|\\.[0-9]+)([eE][-+]?[0-9]+)?$")

        /** HA's literal parsing of a rendered string: ints, floats, True/False/None, lists/dicts in Python syntax. */
        fun parseResult(s: String): Any? {
            val t = s.trim()
            if (t != s && t.isNotEmpty() && (INT.matches(t) || FLOAT.matches(t))) return s // HA keeps padded numbers as strings
            return when {
                INT.matches(t) -> t.toLongOrNull() ?: s
                FLOAT.matches(t) -> t.toDoubleOrNull() ?: s
                t == "True" -> true
                t == "False" -> false
                t == "None" -> null
                (t.startsWith("[") && t.endsWith("]")) || (t.startsWith("{") && t.endsWith("}")) ->
                    runCatching { literal(parseExpression(t)) }.getOrNull() ?: s
                else -> s
            }
        }

        private fun literal(e: Expr): Any? = when (e) {
            is Expr.Literal -> e.value
            is Expr.ListLit -> e.items.map(::literal)
            is Expr.DictLit -> e.entries.associate { (k, v) -> pyStr(literal(k)) to literal(v) }
            is Expr.Unary -> if (e.op == "-") when (val v = literal(e.operand)) { is Long -> -v; is Double -> -v; else -> throw TemplateException("not literal") } else literal(e.operand)
            else -> throw TemplateException("not literal")
        }

        /** HA `result_as_boolean`. */
        fun resultAsBoolean(v: Any?): Boolean = when (v) {
            is Boolean -> v
            is Long -> v != 0L
            is Double -> v != 0.0
            is String -> v.trim().lowercase() in setOf("1", "true", "yes", "on", "enable")
            else -> false
        }
    }
}

/** Variable scope chain. */
internal class Scope(private val vars: Map<String, Any?>, private val parent: Scope? = null) {
    private val local = LinkedHashMap<String, Any?>()
    fun lookup(name: String): Any? = when {
        name in local -> local[name]
        name in vars -> vars[name]
        parent != null -> parent.lookup(name)
        else -> NOT_FOUND
    }
    fun set(name: String, v: Any?) { local[name] = v }
    fun child() = Scope(emptyMap(), this)

    companion object { val NOT_FOUND = Any() }
}

/** One render: tracks the budget and what was read. */
internal class Evaluator(val host: TemplateHost, val limits: TemplateLimits) {
    private var steps = 0
    private val started = TimeSource.Monotonic.markNow()
    val entities = LinkedHashSet<String>()
    val domains = LinkedHashSet<String>()
    var allStates = false
    var usesNow = false

    fun tick() {
        if (++steps > limits.maxSteps) throw TemplateException("Template too complex (more than ${limits.maxSteps} steps)")
        if (steps and 255 == 0 && started.elapsedNow() > limits.timeout) throw TemplateException("Template render timed out after ${limits.timeout}")
    }

    fun checkSize(len: Int) = checkLength(len.toLong())

    /** Fails when a string of [len] characters would exceed the output limit (checked before it is built). */
    fun checkLength(len: Long) { if (len > limits.maxOutput) throw TemplateException("Template output too long (more than ${limits.maxOutput} characters)") }

    fun run(nodes: List<Node>, scope: Scope, out: StringBuilder) {
        for (n in nodes) {
            tick()
            when (n) {
                is Node.Text -> out.append(n.text)
                is Node.Output -> out.append(pyStr(eval(n.expr, scope)))
                is Node.If -> {
                    val branch = n.branches.firstOrNull { truthy(eval(it.first, scope)) }
                    run(branch?.second ?: n.otherwise, scope, out)
                }
                is Node.For -> runFor(n, scope, out)
                is Node.Set -> {
                    val v = eval(n.expr, scope)
                    if (n.attr == null) scope.set(n.name, v)
                    else {
                        val ns = scope.lookup(n.name) as? Namespace ?: throw TemplateException("Can only set attributes of a namespace()")
                        // A namespace holding itself would never print or serialise: refused.
                        if (v === ns) throw TemplateException("A namespace cannot contain itself")
                        ns.values[n.attr] = v
                    }
                }
            }
            checkSize(out.length)
        }
    }

    private fun runFor(n: Node.For, scope: Scope, out: StringBuilder) {
        val items = iterate(eval(n.iterable, scope)).let { all ->
            if (n.filter == null) all else all.filter { item -> truthy(eval(n.filter, bind(n.targets, item, scope.child()))) }
        }
        if (items.isEmpty()) { run(n.otherwise, scope, out); return }
        // Jinja: assignments inside the loop body do not leak out (namespaces do).
        items.forEachIndexed { i, item ->
            tick()
            val s = bind(n.targets, item, scope.child())
            s.set("loop", mapOf(
                "index" to (i + 1).toLong(), "index0" to i.toLong(), "first" to (i == 0), "last" to (i == items.lastIndex),
                "length" to items.size.toLong(), "revindex" to (items.size - i).toLong(), "revindex0" to (items.size - i - 1).toLong(),
                "previtem" to (if (i > 0) items[i - 1] else Undefined), "nextitem" to (if (i < items.lastIndex) items[i + 1] else Undefined),
            ))
            run(n.body, s, out)
        }
    }

    private fun bind(targets: List<String>, item: Any?, s: Scope): Scope {
        if (targets.size == 1) s.set(targets[0], item)
        else {
            val parts = iterate(item)
            if (parts.size != targets.size) throw TemplateException("Cannot unpack ${parts.size} values into ${targets.size}")
            targets.forEachIndexed { i, t -> s.set(t, parts[i]) }
        }
        return s
    }

    fun iterate(v: Any?): List<Any?> = when (v) {
        is List<*> -> v
        is Map<*, *> -> v.keys.toList()
        is String -> v.map { it.toString() }
        is AttributesView -> v.attributes.keys.toList()
        is StatesObject -> v.all()
        is DomainStates -> v.all()
        is Namespace -> v.values.keys.toList()
        null, Undefined -> emptyList()
        else -> throw TemplateException("${typeName(v)} is not iterable")
    }.also { if (it.size > limits.maxItems) throw TemplateException("Too many items (more than ${limits.maxItems})") }

    fun eval(e: Expr, scope: Scope): Any? {
        tick()
        return when (e) {
            is Expr.Literal -> e.value
            is Expr.Name -> lookup(e.name, scope)
            is Expr.ListLit -> e.items.map { eval(it, scope) }
            is Expr.DictLit -> e.entries.associate { (k, v) -> pyStr(eval(k, scope)) to eval(v, scope) }
            is Expr.Attr -> getAttr(eval(e.target, scope), e.name)
            is Expr.Index -> getItem(eval(e.target, scope), eval(e.index, scope))
            is Expr.Slice -> slice(eval(e.target, scope), e.start?.let { eval(it, scope) }, e.end?.let { eval(it, scope) })
            is Expr.Call -> {
                val fn = eval(e.target, scope)
                val args = e.args.map { eval(it, scope) }
                val kwargs = e.kwargs.associate { (k, v) -> k to eval(v, scope) }
                // A function may return None (null): that is a result, not "not callable".
                when (fn) {
                    is TemplateFunction -> fn.call(args, kwargs)
                    is StatesObject -> fn.call(args, kwargs)
                    else -> throw TemplateException("${describe(e.target)} is not callable")
                }
            }
            is Expr.Filter -> Builtins.filter(this, e.name, eval(e.target, scope), e.args.map { eval(it, scope) }, e.kwargs.associate { (k, v) -> k to eval(v, scope) })
            is Expr.Test -> Builtins.test(this, e.name, eval(e.target, scope), e.args.map { eval(it, scope) }) != e.negated
            is Expr.Unary -> when (val v = eval(e.operand, scope)) {
                is Long -> if (e.op == "-") -v else v
                is Double -> if (e.op == "-") -v else v
                is Boolean -> (if (v) 1L else 0L).let { if (e.op == "-") -it else it }
                is TimeDelta -> if (e.op == "-") TimeDelta(-v.duration) else v
                else -> throw TemplateException("Bad operand for unary ${e.op}: ${typeName(v)}")
            }
            is Expr.Not -> !truthy(eval(e.operand, scope))
            is Expr.And -> eval(e.left, scope).let { if (!truthy(it)) it else eval(e.right, scope) }
            is Expr.Or -> eval(e.left, scope).let { if (truthy(it)) it else eval(e.right, scope) }
            is Expr.Cond -> if (truthy(eval(e.test, scope))) eval(e.then, scope) else e.otherwise?.let { eval(it, scope) } ?: Undefined
            is Expr.Binary -> Ops.binary(this, e.op, eval(e.left, scope), eval(e.right, scope))
            is Expr.Compare -> {
                var left = eval(e.first, scope)
                for ((op, re) in e.rest) {
                    val right = eval(re, scope)
                    if (!Ops.compare(op, left, right)) return false
                    left = right
                }
                true
            }
        }
    }

    private fun lookup(name: String, scope: Scope): Any? {
        val v = scope.lookup(name)
        if (v !== Scope.NOT_FOUND) return v
        return Builtins.global(this, name) ?: Undefined
    }

    fun getAttr(target: Any?, name: String): Any? = when (target) {
        null -> Undefined
        Undefined -> throw TemplateException("'$name' of an undefined value")
        is TemplateObject -> target.attr(name)
        is StatesObject -> target.domain(name)
        is Map<*, *> -> if (target.containsKey(name)) target[name] else Builtins.mapMethod(target, name) ?: Undefined
        is String -> Builtins.stringMethod(this, target, name) ?: Undefined
        is List<*> -> Builtins.listMethod(target, name) ?: Undefined
        else -> Undefined
    }

    fun getItem(target: Any?, key: Any?): Any? = when (target) {
        // The index is range-checked as a Long: `toInt()` first would wrap 2^32 to 0.
        is List<*> -> toLongOrNull(key)?.let { i -> val idx = if (i < 0) target.size + i else i; if (idx in 0 until target.size) target[idx.toInt()] else Undefined } ?: Undefined
        is String -> toLongOrNull(key)?.let { i -> val idx = if (i < 0) target.length + i else i; if (idx in 0 until target.length) target[idx.toInt()].toString() else Undefined } ?: Undefined
        is Map<*, *> -> if (target.containsKey(pyStr(key))) target[pyStr(key)] else if (target.containsKey(key)) target[key] else Undefined
        is TemplateObject -> target.attr(pyStr(key))
        is StatesObject -> target.domain(pyStr(key))
        null, Undefined -> Undefined
        else -> throw TemplateException("${typeName(target)} is not subscriptable")
    }

    private fun slice(target: Any?, start: Any?, end: Any?): Any? {
        fun bound(v: Any?, size: Int, d: Int): Int = toLongOrNull(v)?.let { if (it < 0) (size + it).coerceAtLeast(0).toInt() else it.coerceAtMost(size.toLong()).toInt() } ?: d
        return when (target) {
            is List<*> -> { val s = bound(start, target.size, 0); val en = bound(end, target.size, target.size); if (s >= en) emptyList() else target.subList(s, en) }
            is String -> { val s = bound(start, target.length, 0); val en = bound(end, target.length, target.length); if (s >= en) "" else target.substring(s, en) }
            else -> throw TemplateException("${typeName(target)} cannot be sliced")
        }
    }

    private fun describe(e: Expr): String = when (e) {
        is Expr.Name -> "'${e.name}'"
        is Expr.Attr -> "'${e.name}'"
        else -> "value"
    }

    // --------------------------------------------------------------------- state access with tracking

    fun stateOf(entityId: String): EntityState? {
        entities += entityId
        return host.state(entityId)
    }

    fun templateState(s: EntityState) = TemplateState(s, host.timeZone)

    fun now(): TemplateDateTime {
        usesNow = true
        return TemplateDateTime(host.now(), host.timeZone)
    }
}

internal fun typeName(v: Any?): String = when (v) {
    null -> "NoneType"
    Undefined -> "Undefined"
    is Boolean -> "bool"
    is Long, is Int -> "int"
    is Double -> "float"
    is String -> "str"
    is List<*> -> "list"
    is Map<*, *> -> "dict"
    is TemplateDateTime -> "datetime"
    is TimeDelta -> "timedelta"
    is TemplateState -> "TemplateState"
    else -> "object"
}

/** `states`: callable (`states('x')`), domain access (`states.light`) and iterable (every state). */
internal class StatesObject(private val ev: Evaluator) {
    fun call(args: List<Any?>, kwargs: Map<String, Any?>): Any? {
        val id = pyStr(args.firstOrNull() ?: throw TemplateException("states() needs an entity id"))
        val s = ev.stateOf(id) ?: return "unknown"
        val rounded = truthy(kwargs["rounded"] ?: args.getOrNull(1))
        val withUnit = truthy(kwargs["with_unit"] ?: args.getOrNull(2))
        var value = s.state
        if (rounded) {
            val precision = (s.attributes["display_precision"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()
            val d = value.toDoubleOrNull()
            if (d != null && precision != null) value = pyStr(Builtins.round(d, precision.toLong(), "common"))
        }
        if (withUnit) (s.attributes["unit_of_measurement"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { value += " $it" }
        return value
    }

    fun domain(name: String): Any? = DomainStates(ev, name)

    fun all(): List<Any?> {
        ev.allStates = true
        return ev.host.allStates().sortedBy { it.entityId }.map { ev.templateState(it) }
    }
}

/** `states.light`: attribute access gives `states.light.kitchen`; iterable over the domain. */
internal class DomainStates(private val ev: Evaluator, private val domain: String) : TemplateObject {
    override fun attr(name: String): Any? = ev.stateOf("$domain.$name")?.let { ev.templateState(it) }
    fun all(): List<Any?> {
        ev.domains += domain
        return ev.host.allStates().filter { it.domain == domain }.sortedBy { it.entityId }.map { ev.templateState(it) }
    }
    override fun toString() = "<template DomainStates('$domain')>"
}
