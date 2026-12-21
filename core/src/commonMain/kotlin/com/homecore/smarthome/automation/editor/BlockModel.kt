package com.homecore.smarthome.automation.editor

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What a block is: a trigger, a condition, an action, a `choose` option, or the root (automation / script). */
enum class BlockKind { ROOT, TRIGGER, CONDITION, ACTION, OPTION }

/**
 * A list of child blocks stored under [key] of the parent (`then`, `conditions`, …). A dotted key is nested in an
 * object of the parent (`repeat.sequence`). [present] = the key was in the config (or something was added);
 * [single] = the config gave one item instead of a list, and it is written back the same way while it stays one.
 */
data class Slot(
    val key: String,
    val kind: BlockKind,
    val blocks: List<Block>,
    val present: Boolean = true,
    val single: Boolean = false,
)

/**
 * One editable block. [fields] is the block's JSON as configured (slot keys included, as placeholders that keep the
 * key order); [toJson] writes the slots back into it. [stringForm] marks a template condition written as a plain
 * string; [shorthand] marks `{and: [...]}`-style conditions without `condition:`.
 */
data class Block(
    val id: Long,
    val kind: BlockKind,
    val type: String,
    val fields: JsonObject,
    val slots: List<Slot> = emptyList(),
    val stringForm: Boolean = false,
    val shorthand: String? = null,
) {
    fun slot(key: String): Slot? = slots.firstOrNull { it.key == key }

    val enabled: Boolean get() = (fields["enabled"] as? JsonPrimitive)?.content != "false"
    val alias: String? get() = (fields["alias"] as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun toJson(): JsonElement {
        if (type == BlockParser.UNKNOWN && stringForm) return fields[BlockParser.RAW_VALUE] ?: JsonNull
        if (stringForm && slots.isEmpty()) {
            val t = fields["value_template"] as? JsonPrimitive
            // Still a bare template (no other keys were added in the form): keep the shorthand.
            if (t != null && t.isString && fields.keys.all { it == "condition" || it == "value_template" }) return t
        }
        val out = LinkedHashMap<String, JsonElement>(fields)
        for (s in slots) {
            val value: JsonElement? = when {
                !s.present && s.blocks.isEmpty() -> null
                s.single && s.blocks.size == 1 -> s.blocks[0].toJson()
                else -> JsonArray(s.blocks.map { it.toJson() })
            }
            val dot = s.key.indexOf('.')
            if (dot < 0) {
                if (value == null) out.remove(s.key) else out[s.key] = value
            } else {
                val parentKey = s.key.substring(0, dot)
                val child = s.key.substring(dot + 1)
                val parent = LinkedHashMap((out[parentKey] as? JsonObject) ?: JsonObject(emptyMap()))
                if (value == null) parent.remove(child) else parent[child] = value
                out[parentKey] = JsonObject(parent)
            }
        }
        return JsonObject(out)
    }

    /** Short human summary for lists and collapsed blocks ("State of light.hall to on", "Call light.turn_on"). */
    fun summary(): String = BlockSummaries.of(this)
}

/** Hands out block ids; one per editor. */
class BlockIds(private var next: Long = 1) {
    fun next(): Long = next++
}

/**
 * Converts configs to block trees and back. `parse*(json).toJson() == json` for every config the engine accepts
 * (and for unknown shapes, which become `unknown` blocks kept verbatim).
 */
class BlockParser(val ids: BlockIds = BlockIds()) {

    /** An automation: root with `triggers`, `conditions`, `actions` (singular HA keys are kept if used). */
    fun automation(o: JsonObject): Block = Block(
        ids.next(), BlockKind.ROOT, "automation", o,
        listOf(
            slot(o, keyOf(o, "triggers", "trigger"), BlockKind.TRIGGER, alwaysPresent = true),
            slot(o, keyOf(o, "conditions", "condition"), BlockKind.CONDITION),
            slot(o, keyOf(o, "actions", "action"), BlockKind.ACTION, alwaysPresent = true),
        ),
    )

    /** A script: root with `sequence`. */
    fun script(o: JsonObject): Block = Block(ids.next(), BlockKind.ROOT, "script", o, listOf(slot(o, "sequence", BlockKind.ACTION, alwaysPresent = true)))

    private fun keyOf(o: JsonObject, plural: String, singular: String) = if (plural !in o && singular in o) singular else plural

    fun slot(owner: JsonObject, key: String, kind: BlockKind, alwaysPresent: Boolean = false): Slot {
        val dot = key.indexOf('.')
        val raw = if (dot < 0) owner[key] else (owner[key.substring(0, dot)] as? JsonObject)?.get(key.substring(dot + 1))
        return when (raw) {
            null -> Slot(key, kind, emptyList(), present = alwaysPresent)
            JsonNull -> Slot(key, kind, emptyList(), present = true)
            is JsonArray -> Slot(key, kind, raw.map { block(it, kind) })
            else -> Slot(key, kind, listOf(block(raw, kind)), single = true)
        }
    }

    fun block(e: JsonElement, kind: BlockKind): Block = when (kind) {
        BlockKind.TRIGGER -> trigger(e)
        BlockKind.CONDITION -> condition(e)
        BlockKind.ACTION -> action(e)
        BlockKind.OPTION -> option(e)
        BlockKind.ROOT -> automation(e as? JsonObject ?: JsonObject(emptyMap()))
    }

    fun trigger(e: JsonElement): Block {
        val o = e as? JsonObject ?: return unknown(e, BlockKind.TRIGGER)
        val type = o.s("trigger") ?: o.s("platform") ?: return unknown(e, BlockKind.TRIGGER)
        return Block(ids.next(), BlockKind.TRIGGER, type, o)
    }

    fun condition(e: JsonElement): Block {
        if (e is JsonPrimitive && e.isString) {
            return Block(ids.next(), BlockKind.CONDITION, "template", JsonObject(mapOf("condition" to JsonPrimitive("template"), "value_template" to e)), stringForm = true)
        }
        val o = e as? JsonObject ?: return unknown(e, BlockKind.CONDITION)
        val kind = o.s("condition")
        if (kind == null) {
            for (k in GROUPS) if (k in o) return Block(ids.next(), BlockKind.CONDITION, k, o, listOf(slot(o, k, BlockKind.CONDITION)), shorthand = k)
            return unknown(e, BlockKind.CONDITION)
        }
        return if (kind in GROUPS) Block(ids.next(), BlockKind.CONDITION, kind, o, listOf(slot(o, "conditions", BlockKind.CONDITION, alwaysPresent = true)))
        else Block(ids.next(), BlockKind.CONDITION, kind, o)
    }

    fun action(e: JsonElement): Block {
        val o = e as? JsonObject ?: return unknown(e, BlockKind.ACTION)
        fun b(type: String, vararg slots: Slot) = Block(ids.next(), BlockKind.ACTION, type, o, slots.toList())
        return when {
            "action" in o || "service" in o -> b("service")
            "delay" in o -> b("delay")
            "wait_template" in o -> b("wait_template")
            "wait_for_trigger" in o -> b("wait_for_trigger", slot(o, "wait_for_trigger", BlockKind.TRIGGER))
            "choose" in o -> b("choose", slot(o, "choose", BlockKind.OPTION), slot(o, "default", BlockKind.ACTION))
            "if" in o -> b("if", slot(o, "if", BlockKind.CONDITION), slot(o, "then", BlockKind.ACTION, alwaysPresent = true), slot(o, "else", BlockKind.ACTION))
            "repeat" in o -> {
                val r = o["repeat"] as? JsonObject ?: return unknown(e, BlockKind.ACTION)
                b(
                    "repeat",
                    *listOfNotNull(
                        if ("while" in r) slot(o, "repeat.while", BlockKind.CONDITION) else null,
                        if ("until" in r) slot(o, "repeat.until", BlockKind.CONDITION) else null,
                        slot(o, "repeat.sequence", BlockKind.ACTION, alwaysPresent = true),
                    ).toTypedArray(),
                )
            }
            "parallel" in o -> b("parallel", slot(o, "parallel", BlockKind.ACTION))
            "sequence" in o -> b("sequence", slot(o, "sequence", BlockKind.ACTION))
            "variables" in o -> b("variables")
            "stop" in o -> b("stop")
            "event" in o -> b("event")
            "scene" in o -> b("scene")
            "condition" in o -> {
                val kind = o.s("condition")
                if (kind in GROUPS) b("condition", slot(o, "conditions", BlockKind.CONDITION, alwaysPresent = true)) else b("condition")
            }
            else -> unknown(e, BlockKind.ACTION)
        }
    }

    fun option(e: JsonElement): Block {
        val o = e as? JsonObject ?: return unknown(e, BlockKind.OPTION)
        return Block(ids.next(), BlockKind.OPTION, "option", o, listOf(
            slot(o, "conditions", BlockKind.CONDITION, alwaysPresent = true),
            slot(o, "sequence", BlockKind.ACTION, alwaysPresent = true),
        ))
    }

    /** Kept verbatim; edited as YAML only. A non-object value is wrapped as `{"value": …}` and unwrapped on output. */
    private fun unknown(e: JsonElement, kind: BlockKind): Block =
        if (e is JsonObject) Block(ids.next(), kind, UNKNOWN, e)
        else Block(ids.next(), kind, UNKNOWN, JsonObject(mapOf(RAW_VALUE to e)), stringForm = true)

    companion object {
        const val UNKNOWN = "unknown"
        internal const val RAW_VALUE = "\u0000raw"
        val GROUPS = listOf("and", "or", "not")
    }
}

private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
