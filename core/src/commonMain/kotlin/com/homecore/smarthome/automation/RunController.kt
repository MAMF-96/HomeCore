package com.homecore.smarthome.automation

import com.homecore.smarthome.platform.PlatformLock
import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * HA run modes for one automation / script: `single` rejects a run while one is active, `restart` cancels the
 * active run first, `queued` runs one at a time in order, `parallel` runs concurrently; queued and parallel accept
 * at most [max] runs (running + waiting).
 */
class RunController(
    private val scope: CoroutineScope,
    val mode: RunMode,
    val max: Int,
    private val onCountChanged: (Int) -> Unit = {},
) {
    enum class Outcome { STARTED, REJECTED_SINGLE, REJECTED_MAX }

    private val active = MutableStateFlow<Set<Job>>(emptySet())
    private val queue = Mutex()

    /** Serialises admission: deciding the outcome and registering the run happen together, so restarts are atomic. */
    private val admission = PlatformLock()

    /** Runs active or waiting. */
    val count: StateFlow<Set<Job>> = active.asStateFlow()
    val running: Int get() = active.value.size

    /**
     * Starts [block] per the mode; returns the outcome and the run's job when started. A restart cancels the active
     * runs and runs [block] after they have finished.
     */
    fun start(block: suspend () -> Unit): Pair<Outcome, Job?> {
        val (outcome, job) = admission.locked { admit(block) }
        // Started outside the lock: a dispatcher may run the block at once, and the block may start another run.
        job?.start()
        return outcome to job
    }

    /** Under [admission]: decides the outcome; for an accepted run, registers a job that is not started yet. */
    private fun admit(block: suspend () -> Unit): Pair<Outcome, Job?> {
        val cur = active.value
        val reject = when (mode) {
            RunMode.SINGLE -> if (cur.isNotEmpty()) Outcome.REJECTED_SINGLE else null
            RunMode.QUEUED, RunMode.PARALLEL -> if (cur.size >= max) Outcome.REJECTED_MAX else null
            RunMode.RESTART -> null
        }
        if (reject != null) return reject to null
        val previous = if (mode == RunMode.RESTART) cur else emptySet()
        previous.forEach { it.cancel() }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            when (mode) {
                RunMode.QUEUED -> queue.withLock { block() }
                RunMode.RESTART -> { previous.joinAll(); block() }
                else -> block()
            }
        }
        active.update { it + job }
        job.invokeOnCompletion {
            active.update { s -> s - job }
            onCountChanged(active.value.size)
        }
        onCountChanged(active.value.size)
        return Outcome.STARTED to job
    }

    /** Cancels every active and queued run. */
    fun cancelAll() = active.value.forEach { it.cancel() }

    suspend fun cancelAndJoin() {
        val jobs = active.value
        jobs.forEach { it.cancel() }
        jobs.joinAll()
    }
}

/**
 * Versioned JSON documents in a [KeyValueStore] (`{"version":1,"items":[…]}`). A document that does not parse is
 * kept aside under `<key>.corrupt` and reported, never silently dropped.
 */
class JsonDocStore(private val store: KeyValueStore?, private val onWarning: (String) -> Unit = {}) {
    private val json = Json { ignoreUnknownKeys = true }

    fun readList(key: String): List<JsonObject> {
        val doc = readDoc(key) ?: return emptyList()
        return (doc["items"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
    }

    fun writeList(key: String, items: List<JsonObject>) =
        writeDoc(key, buildJsonObject { put("version", VERSION); put("items", JsonArray(items)) })

    fun readObject(key: String): JsonObject? = readDoc(key)?.get("data") as? JsonObject

    fun writeObject(key: String, data: JsonObject) =
        writeDoc(key, buildJsonObject { put("version", VERSION); put("data", data) })

    private fun readDoc(key: String): JsonObject? {
        val raw = store?.read(key) ?: return null
        val doc = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        val version = (doc?.get("version") as? JsonPrimitive)?.intOrNull
        if (doc == null || version == null || version > VERSION) {
            store.write("$key.corrupt", raw)
            onWarning("Stored '$key' is unreadable or from a newer version; kept a copy in '$key.corrupt'")
            return null
        }
        return doc
    }

    private fun writeDoc(key: String, doc: JsonElement) {
        store?.write(key, json.encodeToString(JsonElement.serializer(), doc))
    }

    companion object {
        const val VERSION = 1
    }
}
