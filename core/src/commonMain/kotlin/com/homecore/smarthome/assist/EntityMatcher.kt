package com.homecore.smarthome.assist

import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.Registries
import kotlinx.serialization.json.JsonPrimitive

/** An entity Assist may address, with every name it answers to (folded with [TextNormalizer.key]). */
data class AssistEntity(
    val state: EntityState,
    val displayName: String,
    val names: Set<String>,
    val areaId: String?,
) {
    val entityId: String get() = state.entityId
    val domain: String get() = state.domain
}

data class AssistArea(val id: String, val name: String, val names: Set<String>)

/** A scored match of a spoken name. */
data class NameMatch(val entity: AssistEntity, val score: Double)

/**
 * The names Assist knows, built from the exposed entities, the registries (entity and device names, the device's
 * Arabic name, area names and aliases) and the Assist aliases. Names are compared folded (case, Arabic letter variants,
 * articles); a near miss within about one edit in five letters still matches, at a lower score.
 */
class EntityMatcher(
    val entities: List<AssistEntity>,
    val areas: List<AssistArea>,
) {
    private val byId = entities.associateBy { it.entityId }

    fun entity(id: String): AssistEntity? = byId[id]

    /** Entities whose name (or "area name" / "name area") matches [words]; best first, only those within [FUZZY] of the best. */
    fun matchName(words: List<String>, domains: Set<String>? = null): List<NameMatch> {
        val spoken = TextNormalizer.key(words.joinToString(" "))
        if (spoken.isEmpty()) return emptyList()
        val scored = ArrayList<NameMatch>()
        for (e in entities) {
            if (domains != null && e.domain !in domains) continue
            var best = 0.0
            for (n in e.names) {
                val s = if (n == spoken) 1.0 else similarity(n, spoken)
                if (s > best) best = s
            }
            if (best >= FUZZY) scored += NameMatch(e, best)
        }
        if (scored.isEmpty()) return emptyList()
        val top = scored.maxOf { it.score }
        return scored.filter { it.score >= top - 1e-9 }.sortedBy { it.entity.displayName }
    }

    fun matchArea(words: List<String>): Pair<AssistArea, Double>? {
        val spoken = TextNormalizer.key(words.joinToString(" "))
        if (spoken.isEmpty()) return null
        var best: Pair<AssistArea, Double>? = null
        for (a in areas) for (n in a.names) {
            val s = if (n == spoken) 1.0 else similarity(n, spoken)
            if (s >= FUZZY && (best == null || s > best.second)) best = a to s
        }
        return best
    }

    fun inArea(areaId: String, domains: Set<String>? = null): List<AssistEntity> =
        entities.filter { it.areaId == areaId && (domains == null || it.domain in domains) }

    fun ofDomain(domains: Set<String>): List<AssistEntity> = entities.filter { it.domain in domains }

    companion object {
        const val FUZZY = 0.8

        /** Builds the lexicon from [states] (only those [exposed] accepts), the [registries] and the Assist [settings]. */
        fun build(
            states: Collection<EntityState>,
            registries: Registries?,
            settings: AssistSettings,
            exposed: (EntityState) -> Boolean = { Exposure.isExposed(it, settings) },
            /** Answers name entities in this language (Arabic names where an entity or its device has one). */
            language: String = "en",
        ): EntityMatcher {
            val areaList = registries?.areas?.value?.values.orEmpty().map { a ->
                AssistArea(a.id, a.name, (listOf(a.name, a.id.replace('_', ' ')) + a.aliases).map(TextNormalizer::key).filter { it.isNotEmpty() }.toSet())
            }
            val areaNames = areaList.associateBy { it.id }
            val entries = registries?.entities?.value.orEmpty()
            val devices = registries?.devices?.value.orEmpty()
            val list = states.filter(exposed).map { st ->
                val entry = entries[st.entityId]
                val device = entry?.deviceId?.let { devices[it] }
                val areaId = entry?.areaId ?: device?.areaId
                val friendly = (st.attributes["friendly_name"] as? JsonPrimitive)?.content
                val raw = listOfNotNull(
                    friendly, entry?.name, entry?.originalName, device?.nameByUser, device?.nameAr,
                    (st.attributes["friendly_name_ar"] as? JsonPrimitive)?.content,
                    st.objectId.replace('_', ' '),
                ) + settings.aliases[st.entityId].orEmpty()
                val base = raw.map(TextNormalizer::key).filter { it.isNotEmpty() }.toSet()
                // "kitchen light" / "ضوء المطبخ" for a light named "Light" (or "Ceiling") in the Kitchen.
                val areaKeys = areaId?.let { areaNames[it]?.names }.orEmpty()
                val composite = buildSet {
                    for (a in areaKeys) for (n in base) if (!n.contains(a)) { add("$a $n"); add("$n $a") }
                }
                val arabic = if (language == "ar") (st.attributes["friendly_name_ar"] as? JsonPrimitive)?.content ?: device?.nameAr else null
                AssistEntity(st, arabic ?: friendly ?: entry?.name ?: st.entityId, base + composite, areaId)
            }
            return EntityMatcher(list, areaList)
        }
    }
}
