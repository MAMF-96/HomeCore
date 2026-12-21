package com.homecore.smarthome.automation.editor

import com.homecore.smarthome.automation.ConfigParser
import com.homecore.smarthome.yaml.Yaml
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BlockModelTest {
    /** One automation with every trigger, condition and action type the engine supports, in their common shapes. */
    private val everything = Yaml.parse("""
        id: everything
        alias: Everything
        description: All block types
        mode: queued
        max: 3
        variables: {base: 1}
        triggers:
          - trigger: state
            entity_id: [binary_sensor.door, binary_sensor.window]
            from: "off"
            to: "on"
            for: "00:00:05"
            id: opened
          - platform: numeric_state
            entity_id: sensor.temp
            above: 25
            below: sensor.limit
            attribute: current
          - trigger: time
            at: ["07:00:00", input_datetime.alarm]
            weekday: [mon, tue]
          - trigger: time_pattern
            minutes: "/5"
          - trigger: sun
            event: sunset
            offset: "-00:30:00"
          - trigger: event
            event_type: my_event
            event_data: {a: 1}
          - trigger: homeassistant
            event: start
          - trigger: template
            value_template: "{{ is_state('sun.sun', 'below_horizon') }}"
            for: {minutes: 1}
          - trigger: calendar
            entity_id: calendar.family
            event: end
            offset: "00:10:00"
          - trigger: webhook
            webhook_id: hook-1
            allowed_methods: [POST]
            local_only: false
          - trigger: device
            entity_id: light.hall
            type: turned_on
            enabled: false
        conditions:
          - condition: state
            entity_id: light.hall
            state: ["on", "off"]
            match: any
          - condition: numeric_state
            entity_id: sensor.temp
            below: 30
          - condition: time
            after: "08:00"
            before: "22:00"
            weekday: [sat, sun]
          - condition: sun
            after: sunrise
            after_offset: "01:00:00"
          - "{{ states('sensor.temp') | float > 0 }}"
          - condition: template
            value_template: "{{ true }}"
          - condition: and
            conditions:
              - condition: or
                conditions:
                  - condition: trigger
                    id: opened
                  - condition: not
                    conditions:
                      - condition: device
                        entity_id: light.hall
                        type: is_off
          - or:
              - "{{ false }}"
              - condition: state
                entity_id: light.hall
                state: "on"
        actions:
          - action: light.turn_on
            target: {entity_id: light.hall}
            data: {brightness_pct: 50}
            response_variable: r
            continue_on_error: true
          - service: light.turn_off
            entity_id: light.hall
          - delay: "00:00:05"
          - delay: {seconds: 3}
          - wait_template: "{{ is_state('light.hall', 'off') }}"
            timeout: 10
            continue_on_timeout: false
          - wait_for_trigger:
              - trigger: state
                entity_id: light.hall
                to: "off"
            timeout: "00:01:00"
          - wait_for_trigger:
              trigger: event
              event_type: single_trigger
          - choose:
              - conditions:
                  - condition: trigger
                    id: opened
                sequence:
                  - action: light.turn_on
                    target: {entity_id: light.hall}
              - alias: Second option
                conditions: "{{ true }}"
                sequence:
                  action: light.toggle
                  target: {entity_id: light.hall}
            default:
              - stop: nothing
          - if:
              - condition: state
                entity_id: light.hall
                state: "on"
            then:
              - action: light.turn_off
                target: {entity_id: light.hall}
            else:
              - delay: 1
          - if: "{{ true }}"
            then:
              action: light.toggle
              target: {entity_id: light.hall}
          - repeat:
              count: 3
              sequence:
                - delay: 1
          - repeat:
              while:
                - condition: state
                  entity_id: light.hall
                  state: "on"
              sequence: [{delay: 1}]
          - repeat:
              until: "{{ repeat.index > 2 }}"
              sequence: [{delay: 1}]
          - repeat:
              for_each: [a, b]
              sequence: [{event: each, event_data: {item: "{{ repeat.item }}"}}]
          - parallel:
              - action: light.turn_on
                target: {entity_id: light.a}
              - sequence:
                  - delay: 1
                  - action: light.turn_on
                    target: {entity_id: light.b}
          - sequence:
              - variables: {x: 2}
          - variables: {y: "{{ x + 1 }}"}
          - event: done
            event_data: {ok: true}
          - scene: scene.evening
          - condition: state
            entity_id: light.hall
            state: "on"
          - condition: or
            conditions:
              - "{{ true }}"
          - stop: Finished
            error: false
            enabled: false
    """.trimIndent()) as JsonObject

    @Test fun everyTypeRoundTripsExactly() {
        val p = BlockParser()
        val root = p.automation(everything)
        assertEquals(everything, root.toJson())
        // The engine accepts the original (sanity) and so the output too.
        ConfigParser.automation(root.toJson() as JsonObject)
        val triggers = root.slot("triggers")!!.blocks
        assertEquals(listOf("state", "numeric_state", "time", "time_pattern", "sun", "event", "homeassistant", "template", "calendar", "webhook", "device"), triggers.map { it.type })
        assertEquals(BlockCatalog.triggers.map { it.type }, triggers.map { it.type })
        val conditions = root.slot("conditions")!!.blocks
        assertEquals(listOf("state", "numeric_state", "time", "sun", "template", "template", "and", "or"), conditions.map { it.type })
        assertTrue(conditions[4].stringForm)
        assertEquals("or", conditions[7].shorthand)
        val actions = root.slot("actions")!!.blocks
        assertEquals(
            listOf("service", "service", "delay", "delay", "wait_template", "wait_for_trigger", "wait_for_trigger", "choose", "if", "if",
                "repeat", "repeat", "repeat", "repeat", "parallel", "sequence", "variables", "event", "scene", "condition", "condition", "stop"),
            actions.map { it.type },
        )
        assertEquals(BlockCatalog.actions.map { it.type }.toSet(), actions.map { it.type }.toSet())
        assertEquals(BlockCatalog.conditions.map { it.type }.toSet(), allConditionTypes(root))
        assertFalse(actions.last().enabled)
        // Nested slots are reachable.
        val choose = actions[7]
        assertEquals(2, choose.slot("choose")!!.blocks.size)
        assertTrue(choose.slot("choose")!!.blocks[1].slot("sequence")!!.single)
        assertEquals(listOf("repeat.while", "repeat.sequence"), actions[11].slots.map { it.key })
        assertEquals("while", BlockCatalog.repeatMode(actions[11]))
    }

    private fun allConditionTypes(b: Block): Set<String> =
        (if (b.kind == BlockKind.CONDITION) setOf(b.type) else emptySet()) + b.slots.flatMap { s -> s.blocks.flatMap { allConditionTypes(it) } }

    @Test fun singularKeysAndScriptsRoundTrip() {
        val legacy = Yaml.parse("alias: Old\ntrigger:\n  platform: state\n  entity_id: light.a\ncondition: []\naction:\n  service: light.toggle\n  entity_id: light.a\n") as JsonObject
        val root = BlockParser().automation(legacy)
        assertEquals(listOf("trigger", "condition", "action"), root.slots.map { it.key })
        assertEquals(legacy, root.toJson())

        val script = Yaml.parse("alias: Wake\nmode: parallel\nfields: {who: {name: Who}}\nsequence:\n  - action: light.turn_on\n    target: {entity_id: light.a}\n  - delay: 2\n") as JsonObject
        val s = BlockParser().script(script)
        assertEquals(script, s.toJson())
        ConfigParser.script("wake", s.toJson() as JsonObject)
    }

    @Test fun unknownShapesAreKeptVerbatim() {
        val weird = Yaml.parse("triggers:\n  - foo: bar\n  - 42\nconditions:\n  - 7\nactions:\n  - custom_thing: 1\n") as JsonObject
        val root = BlockParser().automation(weird)
        assertEquals(weird, root.toJson())
        assertTrue(root.slots.flatMap { it.blocks }.all { it.type == BlockParser.UNKNOWN })
    }

    @Test fun editingProducesValidConfigs() {
        val p = BlockParser()
        val start = Yaml.parse("id: x\nalias: New\ntriggers: []\nactions: []\n") as JsonObject
        var st = BlockEditorState(p.automation(start))
        val root0 = st.root

        // Add a trigger, a condition and nested actions everywhere.
        val trigger = BlockTree.setField(BlockCatalog.newBlock(p, BlockKind.TRIGGER, "state"), "entity_id", JsonArray(listOf(JsonPrimitive("binary_sensor.door"))))
        st = st.edit { BlockTree.insert(it, root0.id, "triggers", trigger) }
        val cond = BlockCatalog.newBlock(p, BlockKind.CONDITION, "sun")
        st = st.edit { BlockTree.insert(it, root0.id, "conditions", cond) }
        val ifBlock = BlockCatalog.newBlock(p, BlockKind.ACTION, "if")
        st = st.edit { BlockTree.insert(it, root0.id, "actions", ifBlock) }
        st = st.edit { BlockTree.insert(it, ifBlock.id, "if", BlockCatalog.newBlock(p, BlockKind.CONDITION, "template")) }
        val svc = BlockTree.setField(BlockCatalog.newBlock(p, BlockKind.ACTION, "service"), "target", JsonObject(mapOf("entity_id" to JsonPrimitive("light.hall"))))
        st = st.edit { BlockTree.insert(it, ifBlock.id, "then", svc) }
        st = st.edit { BlockTree.insert(it, ifBlock.id, "else", BlockCatalog.newBlock(p, BlockKind.ACTION, "delay")) }
        val choose = BlockCatalog.newBlock(p, BlockKind.ACTION, "choose")
        st = st.edit { BlockTree.insert(it, root0.id, "actions", choose) }
        val option = choose.slot("choose")!!.blocks[0]
        st = st.edit { BlockTree.insert(it, option.id, "sequence", BlockCatalog.newBlock(p, BlockKind.ACTION, "scene").let { b -> BlockTree.setField(b, "scene", JsonPrimitive("scene.x")) }) }
        st = st.edit { BlockTree.insert(it, choose.id, "default", BlockCatalog.newBlock(p, BlockKind.ACTION, "stop")) }
        var repeat = BlockCatalog.newBlock(p, BlockKind.ACTION, "repeat")
        st = st.edit { BlockTree.insert(it, root0.id, "actions", repeat) }
        repeat = BlockCatalog.setRepeatMode(p, BlockTree.find(st.root, repeat.id)!!, "until")
        st = st.edit { BlockTree.update(it, repeat.id) { repeat } }
        st = st.edit { BlockTree.insert(it, repeat.id, "repeat.until", BlockCatalog.newBlock(p, BlockKind.CONDITION, "time")) }
        st = st.edit { BlockTree.insert(it, repeat.id, "repeat.sequence", BlockCatalog.newBlock(p, BlockKind.ACTION, "delay")) }
        val par = BlockCatalog.newBlock(p, BlockKind.ACTION, "parallel")
        st = st.edit { BlockTree.insert(it, root0.id, "actions", par) }
        st = st.edit { BlockTree.insert(it, par.id, "parallel", BlockCatalog.newBlock(p, BlockKind.ACTION, "event")) }

        val json = st.root.toJson() as JsonObject
        val parsed = ConfigParser.automation(json)
        assertEquals(1, parsed.triggers.size)
        assertEquals(1, parsed.conditions.size)
        assertEquals(4, parsed.actions.size)
        val r = json["actions"]!!.jsonArray[2].jsonObject["repeat"]!!.jsonObject
        assertEquals(setOf("until", "sequence"), r.keys)
        // Re-parsing the output gives the same tree shape.
        assertEquals(json, BlockParser().automation(json).toJson())

        // Move, remove, undo/redo.
        st = st.edit { BlockTree.move(it, par.id, -3) }
        assertEquals("parallel", BlockTree.find(st.root, root0.id)!!.slot("actions")!!.blocks.first().type)
        st = st.edit { BlockTree.remove(it, par.id) }
        assertEquals(3, (st.root.toJson() as JsonObject)["actions"]!!.jsonArray.size)
        st = st.undo().undo()
        assertEquals(json, st.root.toJson())
        st = st.redo()
        assertEquals("parallel", (st.root.toJson() as JsonObject)["actions"]!!.jsonArray[0].jsonObject.keys.first())
        assertTrue(st.dirty)
        assertFalse(st.markSaved().dirty)
    }

    @Test fun everyNewBlockIsAcceptedOnceRequiredFieldsAreFilled() {
        val p = BlockParser()
        val fill = mapOf(
            "entity_id" to JsonArray(listOf(JsonPrimitive("light.hall"))),
        )
        for (t in BlockCatalog.triggers) {
            var b = BlockCatalog.newBlock(p, BlockKind.TRIGGER, t.type)
            if (t.type in setOf("state", "numeric_state")) b = BlockTree.setField(b, "entity_id", fill["entity_id"])
            if (t.type in setOf("calendar")) b = BlockTree.setField(b, "entity_id", JsonPrimitive("calendar.family"))
            if (t.type in setOf("device")) b = BlockTree.setField(b, "entity_id", JsonPrimitive("light.hall"))
            ConfigParser.trigger(b.toJson() as JsonObject)
        }
        for (t in BlockCatalog.conditions) {
            var b = BlockCatalog.newBlock(p, BlockKind.CONDITION, t.type)
            if (t.type in setOf("state", "numeric_state")) b = BlockTree.setField(b, "entity_id", fill["entity_id"])
            if (t.type == "device") b = BlockTree.setField(b, "entity_id", JsonPrimitive("light.hall"))
            if (t.type == "trigger") b = BlockTree.setField(b, "id", JsonPrimitive("t1"))
            ConfigParser.condition(b.toJson())
        }
        for (t in BlockCatalog.actions) {
            var b = BlockCatalog.newBlock(p, BlockKind.ACTION, t.type)
            if (t.type == "scene") b = BlockTree.setField(b, "scene", JsonPrimitive("scene.x"))
            if (t.type == "condition") b = BlockTree.setField(b, "entity_id", fill["entity_id"])
            ConfigParser.action(b.toJson() as JsonObject)
        }
    }

    @Test fun fieldsAndSummaries() {
        val p = BlockParser()
        val cond = p.action(Yaml.parse("condition: numeric_state\nentity_id: sensor.t\nabove: 3\n") as JsonObject)
        val keys = BlockCatalog.fieldsOf(cond).map { it.key }
        assertEquals("condition", keys.first())
        assertTrue("above" in keys && "continue_on_error" in keys)
        val rep = p.action(Yaml.parse("repeat: {count: 3, sequence: []}\n") as JsonObject)
        assertEquals(3.toString(), (BlockTree.field(rep, "repeat.count") as JsonPrimitive).content)
        val rep2 = BlockTree.setField(rep, "repeat.count", JsonPrimitive(5))
        assertEquals("count 5", rep2.summary())
        assertEquals(rep2.toJson().jsonObject["repeat"]!!.jsonObject["count"], JsonPrimitive(5))
        assertEquals("light.turn_on · light.hall", p.action(Yaml.parse("action: light.turn_on\ntarget: {entity_id: light.hall}\n") as JsonObject).summary())
        assertEquals("binary_sensor.door → on", p.trigger(Yaml.parse("trigger: state\nentity_id: binary_sensor.door\nto: \"on\"\n") as JsonObject).summary())
        // A template condition edited in the form keeps the shorthand while it is only a template.
        val tpl = p.condition(JsonPrimitive("{{ 1 }}"))
        assertEquals(JsonPrimitive("{{ 2 }}"), BlockTree.setField(tpl, "value_template", JsonPrimitive("{{ 2 }}")).toJson())
        assertIs<JsonObject>(BlockTree.setField(tpl, "alias", JsonPrimitive("A")).toJson())
    }
}
