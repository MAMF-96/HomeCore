package com.homecore.smarthome.assist

import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.automation.JsonDocStore
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EntityRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Assist on one hub: settings (persisted), to-do lists, timers, the conversation agent and the pipeline
 * (`assist_pipeline/run`: optional speech-to-text, intent, optional text-to-speech). Speech services are hooks the
 * server fills with Wyoming clients; the app's embedded hub runs text-only pipelines.
 */
class AssistSystem(
    private val runtime: EntityRuntime,
    private val docs: JsonDocStore,
    runActions: (suspend (JsonArray, Map<String, Any?>, Context) -> Unit)? = null,
    renderSpeech: (String, Map<String, Any?>) -> String = { t, _ -> t },
    /** Receives failure details that are only described generically to clients. */
    private val onDetail: (String) -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AssistSettings> = _settings.asStateFlow()

    val todo = TodoManager(runtime, docs)
    val timers = AssistTimers(runtime)
    val agent = ConversationAgent(runtime, { _settings.value }, todo, timers, runActions, renderSpeech, onDetail)
    private var restrictedScripts: Set<String> = emptySet()

    /** Speech hooks (server: Wyoming Whisper / Piper); null = that stage is not available. */
    var stt: SpeechToText? = null
    var tts: TextToSpeech? = null

    private fun load(): AssistSettings = docs.readObject(KEY)?.let { runCatching { json.decodeFromJsonElement(AssistSettings.serializer(), it) }.getOrNull() } ?: AssistSettings()

    fun start(scope: CoroutineScope) {
        timers.scope = scope
        todo.start()
        applyScriptRestrictions(_settings.value)
    }

    fun stop() {
        timers.stop()
        todo.stop()
    }

    /** Replaces the settings after validating custom sentences (each must parse) and sizes. */
    fun saveSettings(next: AssistSettings) {
        if (next.customSentences.size > 200 || next.intentScripts.size > 100 || next.aliases.size > 2000) throw ConfigException("Too many Assist settings")
        for (c in next.customSentences) {
            if (c.intent.isBlank() || c.intent.length > 64) throw ConfigException("Custom sentences need an intent name")
            if (c.language !in setOf("en", "ar")) throw ConfigException("language must be en or ar")
            if (c.sentences.isEmpty() || c.sentences.size > 100) throw ConfigException("Each intent needs 1 to 100 sentences")
            c.sentences.forEach { s -> runCatching { SentenceTemplate.parse(s, BuiltInSentences.rules(c.language)) }.onFailure { throw ConfigException("Bad sentence '$s': ${it.message}") } }
        }
        for ((id, list) in next.aliases) if (list.size > 20 || list.any { it.length > 64 }) throw ConfigException("Too many or too long aliases for $id")
        for ((intent, script) in next.intentScripts) {
            if (intent.isBlank() || intent.length > 64) throw ConfigException("Intent scripts need an intent name")
            if (script.action.any { entityFieldUsesWildcard(it) }) {
                throw ConfigException("Intent $intent: free-text slots (item, text, list) cannot name an entity or target")
            }
        }
        for (ep in listOfNotNull(next.stt, next.tts)) {
            if (ep.host.isBlank() || ep.host.length > 253 || !ep.host.matches(Regex("[A-Za-z0-9.:\\-\\[\\]]+"))) throw ConfigException("Invalid Wyoming host")
            if (ep.port !in 1..65535) throw ConfigException("Invalid Wyoming port")
        }
        _settings.value = next
        applyScriptRestrictions(next)
        docs.writeObject(KEY, json.encodeToJsonElement(AssistSettings.serializer(), next).jsonObject)
    }

    /** Scripts without `allow_users` are admin-only for API callers (`intent_script.<intent>`); the others are open to users. */
    private fun applyScriptRestrictions(s: AssistSettings) {
        val now = s.intentScripts.filterValues { !it.allowUsers }.keys.map { "intent_script.$it" }.toSet()
        for (key in restrictedScripts - now) runtime.services.unrestrict("intent_script", key.removePrefix("intent_script."))
        for (key in now) runtime.services.restrictToAdmins("intent_script", key.removePrefix("intent_script."))
        restrictedScripts = now
    }

    fun settingsJson(): JsonObject = json.encodeToJsonElement(AssistSettings.serializer(), _settings.value).jsonObject

    fun parseSettings(o: JsonObject): AssistSettings = runCatching { json.decodeFromJsonElement(AssistSettings.serializer(), o) }
        .getOrElse { throw ConfigException("Invalid Assist settings: ${it.message?.take(160)}") }

    /**
     * Runs a pipeline from [startStage] (`stt` or `intent`) to [endStage] (`intent` or `tts`), reporting HA's pipeline
     * events through [emit]. [ttsUrl] turns synthesized audio into a playable URL (the server signs a short-lived one).
     */
    suspend fun runPipeline(
        startStage: String,
        endStage: String,
        text: String?,
        audio: PcmAudio?,
        language: String?,
        conversationId: String?,
        caller: AssistCaller,
        emit: suspend (String, JsonObject) -> Unit,
        ttsUrl: (suspend (PcmAudio) -> String)? = null,
    ) {
        val stages = listOf("stt", "intent", "tts")
        val from = stages.indexOf(startStage)
        val to = stages.indexOf(endStage)
        if (from < 0 || to < 0 || to < from) throw ConfigException("Invalid pipeline stages")
        val lang = language ?: _settings.value.defaultLanguage
        emit("run-start", buildJsonObject {
            put("pipeline", "homecore"); put("language", lang)
            putJsonObject("runner_data") { put("stt_binary_handler_id", null as String?); put("timeout", 300) }
        })
        try {
            var input = text
            if (from == 0) {
                val s = stt ?: throw PipelineError("stt-provider-missing", "Speech-to-text is not configured")
                val a = audio ?: throw PipelineError("stt-no-audio", "No audio was sent")
                emit("stt-start", buildJsonObject { put("engine", "wyoming"); putJsonObject("metadata") { put("language", lang) } })
                input = s.transcribe(a, lang)
                if (input.isBlank()) throw PipelineError("stt-no-text-recognized", "No speech was recognised")
                emit("stt-end", buildJsonObject { putJsonObject("stt_output") { put("text", input) } })
            }
            var speech: String? = null
            if (to >= 1) {
                val t = input?.takeIf { it.isNotBlank() } ?: throw PipelineError("intent-no-input", "No text to process")
                emit("intent-start", buildJsonObject { put("engine", "homecore"); put("language", lang); put("intent_input", t) })
                val result = agent.process(t, language, conversationId, caller)
                speech = result.speech
                emit("intent-end", buildJsonObject { put("intent_output", result.toJson()) })
            }
            if (to == 2) {
                val s = tts ?: throw PipelineError("tts-provider-missing", "Text-to-speech is not configured")
                val say = speech ?: input.orEmpty()
                emit("tts-start", buildJsonObject { put("engine", "wyoming"); put("language", lang); put("tts_input", say) })
                val pcm = s.synthesize(say, _settings.value.tts?.voice, lang)
                val url = ttsUrl?.invoke(pcm)
                emit("tts-end", buildJsonObject { putJsonObject("tts_output") { put("url", url); put("mime_type", "audio/wav") } })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PipelineError) {
            emit("error", buildJsonObject { put("code", e.code); put("message", e.code.replace('-', ' ').replaceFirstChar { it.uppercase() }) })
        } catch (e: Exception) {
            onDetail("assist pipeline $startStage..$endStage failed: ${e::class.simpleName}: ${e.message}")
            emit("error", buildJsonObject { put("code", "pipeline-failed"); put("message", "The voice pipeline failed.") })
        }
        emit("run-end", JsonObject(emptyMap()))
    }

    class PipelineError(val code: String, message: String) : Exception(message)

    companion object {
        const val KEY = "core.assist"

        private val WILDCARD_REFERENCE = Regex("""slots\.(item|text|list)\b|\{\{\s*(item|text|list)\s*\}\}""")
        private val ENTITY_FIELDS = setOf("entity_id", "target", "device_id", "area_id")

        /** True when an action (or anything nested in it) puts a free-text slot into an entity or target field. */
        internal fun entityFieldUsesWildcard(e: JsonElement): Boolean = when (e) {
            is JsonObject -> e.any { (k, v) ->
                (k in ENTITY_FIELDS && mentionsWildcard(v)) || entityFieldUsesWildcard(v)
            }
            is JsonArray -> e.any { entityFieldUsesWildcard(it) }
            else -> false
        }

        private fun mentionsWildcard(e: JsonElement): Boolean = when (e) {
            is JsonPrimitive -> e.isString && WILDCARD_REFERENCE.containsMatchIn(e.content)
            is JsonObject -> e.values.any { mentionsWildcard(it) }
            is JsonArray -> e.any { mentionsWildcard(it) }
        }
    }
}
