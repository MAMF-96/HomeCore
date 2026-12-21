package com.homecore.server.recorder

import com.homecore.server.api.Redaction
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.Event
import com.homecore.smarthome.entity.EventTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** One recorded state, as history returns it. [attributes] is null when the query asked for none. */
data class HistoryState(
    val entityId: String,
    val state: String,
    val attributes: JsonObject?,
    val lastChanged: Instant,
    val lastUpdated: Instant,
)

/** One recorded non-state event (`call_service`, `homecore_started`, …). */
data class RecordedEvent(val eventType: String, val data: JsonObject, val timeFired: Instant, val contextId: String?)

/** A query that would return more than [HistoryLimits.MAX_ROWS] rows. The caller answers with an error, not a truncation. */
class HistoryTooLargeException(message: String) : Exception(message)

/** Bounds for history queries, enforced by the REST and WebSocket routes and by [Recorder.statesDuring]. */
object HistoryLimits {
    const val MAX_SPAN_DAYS = 31
    const val MAX_ENTITY_IDS = 100
    const val MAX_ROWS = 50_000

    /** [end], but no later than [MAX_SPAN_DAYS] after [start]. */
    fun clampEnd(start: Instant, end: Instant): Instant {
        val latest = start + MAX_SPAN_DAYS.days
        return if (end > latest) latest else end
    }
}

/**
 * The recorder: keeps state history and events in SQLite (`homecore.db`, WAL) for [keepDays] days.
 *
 * Writes go through one queue, drained by one writer coroutine: the writer waits for [commitInterval] after the
 * first item so a burst lands in one transaction (SD-card writes stay low). The queue is capped at
 * [MAX_QUEUE_BYTES] (roughly): when it is full the oldest recorded events are dropped, with a warning; flushes and
 * purges are never dropped. A row that cannot be stored is skipped on its own (logged), not the whole batch.
 *
 * Reads use a small pool of connections (WAL allows readers next to the writer), limited by a semaphore. Results
 * larger than [HistoryLimits.MAX_ROWS] fail with [HistoryTooLargeException]. Everything stored is already redacted,
 * so the database never holds credentials from attributes or service data.
 *
 * Schema (version 1):
 * - `states_meta(metadata_id, entity_id)`; `state_attributes(attributes_id, hash, shared_attrs)` deduplicated;
 *   `states(state_id, metadata_id, state, attributes_id, last_changed_ts, last_updated_ts, context_id, context_user_id)`
 *   with an index on `last_updated_ts`.
 * - `event_types(event_type_id, event_type)`; `events(event_id, event_type_id, event_data, time_fired_ts, context_id, context_user_id)`.
 * Timestamps are epoch seconds (REAL), as in Home Assistant.
 */
class Recorder(
    private val dbFile: Path,
    private val keepDays: Int = DEFAULT_KEEP_DAYS,
    private val commitInterval: Duration = 1.seconds,
    private val now: () -> Instant = { kotlinx.datetime.Clock.System.now() },
    /** Rows one history query may return before it fails with [HistoryTooLargeException]. */
    private val maxRows: Int = HistoryLimits.MAX_ROWS,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger("homecore.server.recorder")
    private val json = Json { encodeDefaults = true }

    private sealed interface Item {
        data class Record(val event: Event, val bytes: Long) : Item
        data class Flush(val done: CompletableDeferred<Unit>) : Item
        data class Purge(val cutoff: Instant, val done: CompletableDeferred<Int>) : Item
    }

    // The queue: a deque guarded by [lock]; [wake] is a conflated signal for the writer.
    private val lock = Any()
    private val items = ArrayDeque<Item>()
    private var queuedBytes = 0L
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val dropped = AtomicLong(0)

    private val writer: Connection
    private val readers = Channel<Connection>(READER_CONNECTIONS)
    private val readPermits = Semaphore(READER_CONNECTIONS)
    private val metaIds = HashMap<String, Long>()
    private val eventTypeIds = HashMap<String, Long>()
    private val attributeIds = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 4096
    }
    private val jobs = ArrayList<Job>()

    init {
        dbFile.parent?.let { Files.createDirectories(it) }
        writer = open().apply { autoCommit = false }
        migrate(writer)
        // Auto-commit: every query sees the latest committed data (an open read transaction would pin a snapshot).
        repeat(READER_CONNECTIONS) { readers.trySend(open()) }
    }

    /** Starts the writer, the bus subscription and the daily purge. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(scope: CoroutineScope, events: Flow<Event>) {
        val io = Dispatchers.IO.limitedParallelism(1)
        jobs += scope.launch(io) { writeLoop() }
        // UNDISPATCHED: subscribed before start() returns, so no event fired afterwards is missed. Unconfined: an
        // event is queued on the thread that fired it, so flush() after a state change always covers that change.
        jobs += scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            events.collect { event ->
                if (event.type == EventTypes.STATE_CHANGED && event.data["new_state"] !is JsonObject) return@collect
                enqueue(Item.Record(event, approxBytes(event)))
            }
        }
        jobs += scope.launch {
            delay(FIRST_PURGE_DELAY) // not during start-up, when integrations are connecting
            while (true) {
                runCatching { purge() }.onFailure { if (it is CancellationException) throw it; log.warn("Recorder purge failed", it) }
                delay(PURGE_EVERY)
            }
        }
    }

    /** Waits until everything queued so far is committed. */
    suspend fun flush() {
        val done = CompletableDeferred<Unit>()
        enqueue(Item.Flush(done))
        done.await()
    }

    /** Deletes states and events older than [keepDays] (or older than [cutoff]); returns how many rows went. */
    suspend fun purge(cutoff: Instant = now() - keepDays.days): Int {
        val done = CompletableDeferred<Int>()
        enqueue(Item.Purge(cutoff, done))
        return done.await()
    }

    /** Records one state or event directly (tests, imports); normally they arrive from the bus. */
    fun record(event: Event) = enqueue(Item.Record(event, approxBytes(event)))

    /** Runs [block] on a reader connection (statistics and logbook queries). */
    internal suspend fun <T> read(block: (Connection) -> T): T = withReader(block)

    /** Runs [block] on the single writer connection and commits (rolls back when it throws). Serialised with the event writer. */
    internal suspend fun <T> write(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        synchronized(writer) {
            try {
                block(writer).also { writer.commit() }
            } catch (e: Throwable) {
                runCatching { writer.rollback() }
                throw e
            }
        }
    }

    /** Size of the database file with its WAL, in bytes (system health). */
    fun databaseBytes(): Long = listOf("", "-wal").sumOf { suffix -> runCatching { Files.size(dbFile.resolveSibling(dbFile.fileName.toString() + suffix)) }.getOrDefault(0L) }

    /** Number of events dropped because the queue was full. */
    fun droppedEvents(): Long = dropped.get()

    // ------------------------------------------------------------------ queries

    /**
     * States of [entityIds] (all entities when null) that were current between [start] and [end], grouped by entity
     * and ordered by time. With [includeStartState], the state an entity had at [start] comes first, its time clamped
     * to [start] (Home Assistant's `include_start_time_state`). Throws [HistoryTooLargeException] past [HistoryLimits.MAX_ROWS].
     */
    suspend fun statesDuring(
        start: Instant,
        end: Instant,
        entityIds: Collection<String>? = null,
        includeStartState: Boolean = true,
        noAttributes: Boolean = false,
    ): Map<String, List<HistoryState>> = withReader { conn ->
        val ids = entityIds?.let { metadataIds(conn, it) }
        if (ids != null && ids.isEmpty()) return@withReader emptyMap()
        val inClause = ids?.let { " AND s.metadata_id IN (${it.keys.joinToString(",")})" }.orEmpty()
        val result = LinkedHashMap<String, MutableList<HistoryState>>()
        var rows = 0L
        fun add(row: HistoryState) {
            if (++rows > maxRows) throw HistoryTooLargeException("History returns more than $maxRows rows; use a shorter period or fewer entities")
            result.getOrPut(row.entityId) { mutableListOf() } += row
        }
        val attrs = if (noAttributes) "NULL" else "a.shared_attrs"
        if (includeStartState) {
            val sql = """
                SELECT m.entity_id, s.state, $attrs, s.last_changed_ts, s.last_updated_ts
                FROM states s
                JOIN (SELECT metadata_id, MAX(last_updated_ts) AS mx FROM states WHERE last_updated_ts < ? GROUP BY metadata_id) t
                  ON s.metadata_id = t.metadata_id AND s.last_updated_ts = t.mx
                JOIN states_meta m ON m.metadata_id = s.metadata_id
                LEFT JOIN state_attributes a ON a.attributes_id = s.attributes_id
                WHERE 1 = 1$inClause
                ORDER BY m.entity_id
            """.trimIndent()
            conn.prepareStatement(sql).use { st ->
                st.setDouble(1, start.toTs())
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        val row = rs.toHistory()
                        add(row.copy(lastChanged = start, lastUpdated = start))
                    }
                }
            }
        }
        val sql = """
            SELECT m.entity_id, s.state, $attrs, s.last_changed_ts, s.last_updated_ts
            FROM states s
            JOIN states_meta m ON m.metadata_id = s.metadata_id
            LEFT JOIN state_attributes a ON a.attributes_id = s.attributes_id
            WHERE s.last_updated_ts >= ? AND s.last_updated_ts < ?$inClause
            ORDER BY m.entity_id, s.last_updated_ts, s.state_id
        """.trimIndent()
        conn.prepareStatement(sql).use { st ->
            st.setDouble(1, start.toTs())
            st.setDouble(2, end.toTs())
            st.executeQuery().use { rs ->
                while (rs.next()) add(rs.toHistory())
            }
        }
        // Keep the caller's entity order when one was given.
        if (entityIds == null) result else entityIds.mapNotNull { id -> result[id]?.let { id to it } }.toMap(LinkedHashMap())
    }

    /** Non-state events between [start] and [end], oldest first (at most [limit]). */
    suspend fun eventsDuring(start: Instant, end: Instant, limit: Int = 10_000): List<RecordedEvent> = withReader { conn ->
        conn.prepareStatement(
            """
            SELECT t.event_type, e.event_data, e.time_fired_ts, e.context_id FROM events e
            JOIN event_types t ON t.event_type_id = e.event_type_id
            WHERE e.time_fired_ts >= ? AND e.time_fired_ts < ? ORDER BY e.time_fired_ts, e.event_id LIMIT ?
            """.trimIndent(),
        ).use { st ->
            st.setDouble(1, start.toTs())
            st.setDouble(2, end.toTs())
            st.setInt(3, limit)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val data = rs.getString(2)?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
                        add(RecordedEvent(rs.getString(1), data ?: JsonObject(emptyMap()), fromTs(rs.getDouble(3)), rs.getString(4)))
                    }
                }
            }
        }
    }

    /** Row counts, for tests and diagnostics. */
    suspend fun counts(): Map<String, Long> = withReader { conn ->
        listOf("states", "state_attributes", "states_meta", "events").associateWith { table ->
            conn.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { it.next(); it.getLong(1) } }
        }
    }

    override fun close() {
        jobs.forEach { it.cancel() }
        wake.close()
        readers.close()
        while (true) {
            val idle = readers.tryReceive().getOrNull() ?: break
            runCatching { idle.close() }
        }
        runCatching { synchronized(writer) { writer.close() } }
    }

    // ------------------------------------------------------------------ queue

    private fun enqueue(item: Item) {
        var droppedNow = 0L
        synchronized(lock) {
            items.addLast(item)
            if (item is Item.Record) queuedBytes += item.bytes
            // Over the cap: drop the oldest recorded events. Flushes and purges are control items and always stay.
            if (queuedBytes > MAX_QUEUE_BYTES) {
                val it = items.iterator()
                while (queuedBytes > MAX_QUEUE_BYTES && it.hasNext()) {
                    val old = it.next()
                    if (old is Item.Record) {
                        it.remove()
                        queuedBytes -= old.bytes
                        droppedNow++
                    }
                }
            }
        }
        if (droppedNow > 0) {
            val total = dropped.addAndGet(droppedNow)
            if (total / 1000 != (total - droppedNow) / 1000 || total == droppedNow) {
                log.warn("Recorder queue is full (about {} MB): dropped {} event(s) so far", MAX_QUEUE_BYTES / 1_000_000, total)
            }
        }
        wake.trySend(Unit)
    }

    /** Rough size of an event in memory (its JSON is what dominates). */
    private fun approxBytes(event: Event): Long = EVENT_OVERHEAD_BYTES.toLong() + event.data.toString().length

    // ------------------------------------------------------------------ writer

    private suspend fun writeLoop() {
        while (true) {
            if (wake.receiveCatching().isClosed) return
            delay(commitInterval) // a burst collects into one transaction
            while (true) {
                val batch = synchronized(lock) {
                    val out = ArrayList<Item>(minOf(items.size, MAX_BATCH))
                    while (out.size < MAX_BATCH && items.isNotEmpty()) {
                        val next = items.removeFirst()
                        if (next is Item.Record) queuedBytes -= next.bytes
                        out += next
                    }
                    out
                }
                if (batch.isEmpty()) break
                processBatch(batch)
            }
        }
    }

    private fun processBatch(batch: List<Item>) {
        val records = batch.filterIsInstance<Item.Record>().map { it.event }
        if (records.isNotEmpty()) synchronized(writer) { writeRecords(records) }
        for (item in batch) {
            when (item) {
                is Item.Flush -> item.done.complete(Unit)
                is Item.Purge -> item.done.complete(
                    try {
                        synchronized(writer) { purgeNow(item.cutoff) }
                    } catch (e: Exception) {
                        log.error("Recorder purge failed", e)
                        runCatching { synchronized(writer) { writer.rollback() } }
                        0
                    },
                )
                is Item.Record -> Unit
            }
        }
    }

    /** Stores [events] in one transaction. A row that fails is skipped and counted; the others are still committed. */
    private fun writeRecords(events: List<Event>) {
        var skipped = 0
        try {
            writer.prepareStatement(
                "INSERT INTO states(metadata_id, state, attributes_id, last_changed_ts, last_updated_ts, context_id, context_user_id) VALUES (?,?,?,?,?,?,?)",
            ).use { insertState ->
                writer.prepareStatement(
                    "INSERT INTO events(event_type_id, event_data, time_fired_ts, context_id, context_user_id) VALUES (?,?,?,?,?)",
                ).use { insertEvent ->
                    for (event in events) {
                        try {
                            writeOne(event, insertState, insertEvent)
                        } catch (e: Exception) {
                            skipped++
                            if (skipped == 1) log.warn("Recorder skipped an event it could not store: {}", e.message)
                        }
                    }
                }
            }
            writer.commit()
        } catch (e: Exception) {
            log.error("Recorder could not commit {} event(s)", events.size, e)
            runCatching { writer.rollback() }
        }
        if (skipped > 0) log.warn("Recorder skipped {} of {} event(s) that could not be stored", skipped, events.size)
    }

    private fun writeOne(event: Event, insertState: PreparedStatement, insertEvent: PreparedStatement) {
        if (event.type == EventTypes.STATE_CHANGED) {
            val newState = event.data["new_state"] as? JsonObject ?: return
            val state = runCatching { json.decodeFromJsonElement(EntityState.serializer(), newState) }.getOrNull() ?: return
            val attrs = json.encodeToString(JsonElement.serializer(), Redaction.element(state.attributes))
            insertState.setLong(1, metadataId(state.entityId))
            insertState.setString(2, Redaction.string(state.state).take(MAX_STATE_LENGTH))
            insertState.setLong(3, attributesId(attrs))
            insertState.setDouble(4, state.lastChanged.toTs())
            insertState.setDouble(5, state.lastUpdated.toTs())
            insertState.setString(6, state.context.id)
            insertState.setNullableString(7, state.context.userId)
            insertState.executeUpdate()
        } else {
            insertEvent.setLong(1, eventTypeId(event.type))
            insertEvent.setString(2, json.encodeToString(JsonElement.serializer(), Redaction.element(event.data)))
            insertEvent.setDouble(3, event.timeFired.toTs())
            insertEvent.setString(4, event.context.id)
            insertEvent.setNullableString(5, event.context.userId)
            insertEvent.executeUpdate()
        }
    }

    private fun purgeNow(cutoff: Instant): Int {
        val ts = cutoff.toTs()
        var removed = 0
        writer.prepareStatement("DELETE FROM states WHERE last_updated_ts < ?").use { it.setDouble(1, ts); removed += it.executeUpdate() }
        writer.prepareStatement("DELETE FROM events WHERE time_fired_ts < ?").use { it.setDouble(1, ts); removed += it.executeUpdate() }
        // Five-minute statistics are kept as long as the states (the hourly rows stay for good).
        writer.prepareStatement("DELETE FROM statistics_short_term WHERE start_ts < ?").use { it.setLong(1, cutoff.epochSeconds); it.executeUpdate() }
        writer.createStatement().use { st ->
            st.executeUpdate("DELETE FROM state_attributes WHERE attributes_id NOT IN (SELECT DISTINCT attributes_id FROM states WHERE attributes_id IS NOT NULL)")
            st.executeUpdate("DELETE FROM states_meta WHERE metadata_id NOT IN (SELECT DISTINCT metadata_id FROM states)")
        }
        writer.commit()
        attributeIds.clear()
        metaIds.clear()
        if (removed > 0) log.info("Recorder purged {} row(s) older than {}", removed, cutoff)
        return removed
    }

    private fun metadataId(entityId: String): Long = metaIds.getOrPut(entityId) {
        writer.prepareStatement("INSERT OR IGNORE INTO states_meta(entity_id) VALUES (?)").use { it.setString(1, entityId); it.executeUpdate() }
        writer.prepareStatement("SELECT metadata_id FROM states_meta WHERE entity_id = ?").use { st ->
            st.setString(1, entityId)
            st.executeQuery().use { it.next(); it.getLong(1) }
        }
    }

    private fun eventTypeId(type: String): Long = eventTypeIds.getOrPut(type) {
        writer.prepareStatement("INSERT OR IGNORE INTO event_types(event_type) VALUES (?)").use { it.setString(1, type); it.executeUpdate() }
        writer.prepareStatement("SELECT event_type_id FROM event_types WHERE event_type = ?").use { st ->
            st.setString(1, type)
            st.executeQuery().use { it.next(); it.getLong(1) }
        }
    }

    /** Deduplicated attributes: identical JSON documents share one row. */
    private fun attributesId(shared: String): Long = attributeIds.getOrPut(shared) {
        val hash = shared.hashCode().toLong()
        writer.prepareStatement("SELECT attributes_id, shared_attrs FROM state_attributes WHERE hash = ?").use { st ->
            st.setLong(1, hash)
            st.executeQuery().use { rs ->
                while (rs.next()) if (rs.getString(2) == shared) return@getOrPut rs.getLong(1)
            }
        }
        writer.prepareStatement("INSERT INTO state_attributes(hash, shared_attrs) VALUES (?, ?)", java.sql.Statement.RETURN_GENERATED_KEYS).use { st ->
            st.setLong(1, hash)
            st.setString(2, shared)
            st.executeUpdate()
            st.generatedKeys.use { it.next(); it.getLong(1) }
        }
    }

    // ------------------------------------------------------------------ readers

    /** Runs [block] on a pooled reader connection; at most [READER_CONNECTIONS] queries run at once. */
    private suspend fun <T> withReader(block: (Connection) -> T): T = readPermits.withPermit {
        val conn = readers.receive()
        try {
            withContext(Dispatchers.IO) { block(conn) }
        } finally {
            if (readers.trySend(conn).isFailure) runCatching { conn.close() }
        }
    }

    private fun metadataIds(conn: Connection, entityIds: Collection<String>): Map<Long, String> {
        if (entityIds.isEmpty()) return emptyMap()
        val placeholders = entityIds.joinToString(",") { "?" }
        return conn.prepareStatement("SELECT metadata_id, entity_id FROM states_meta WHERE entity_id IN ($placeholders)").use { st ->
            entityIds.forEachIndexed { i, id -> st.setString(i + 1, id) }
            st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getLong(1), rs.getString(2)) } }
        }
    }

    private fun ResultSet.toHistory(): HistoryState {
        val attrs = getString(3)?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
        val updated = fromTs(getDouble(5))
        val changedRaw = getDouble(4)
        val changed = if (wasNull()) updated else fromTs(changedRaw)
        return HistoryState(getString(1), getString(2) ?: "", attrs, changed, updated)
    }

    private fun open(): Connection {
        val conn = DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}")
        conn.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute("PRAGMA synchronous=NORMAL")
            st.execute("PRAGMA busy_timeout=5000")
        }
        return conn
    }

    private fun migrate(conn: Connection) {
        conn.createStatement().use { st ->
            st.executeUpdate("CREATE TABLE IF NOT EXISTS schema_version(version INTEGER NOT NULL)")
            val version = st.executeQuery("SELECT MAX(version) FROM schema_version").use { if (it.next()) it.getInt(1) else 0 }
            if (version > SCHEMA_VERSION) error("homecore.db has schema $version, newer than this server ($SCHEMA_VERSION)")
            if (version < 1) {
                SCHEMA_V1.forEach { st.executeUpdate(it) }
                st.executeUpdate("INSERT INTO schema_version(version) VALUES (1)")
            }
            if (version < 2) {
                SCHEMA_V2.forEach { st.executeUpdate(it) }
                st.executeUpdate("INSERT INTO schema_version(version) VALUES (2)")
            }
        }
        conn.commit()
    }

    private fun PreparedStatement.setNullableString(index: Int, value: String?) {
        if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
    }

    companion object {
        const val DEFAULT_KEEP_DAYS = 10
        const val SCHEMA_VERSION = 2
        /** The queue holds about this much event JSON; beyond it the oldest events go (see [enqueue]). */
        const val MAX_QUEUE_BYTES = 16L * 1024 * 1024
        private const val EVENT_OVERHEAD_BYTES = 128
        private const val READER_CONNECTIONS = 2
        private const val MAX_BATCH = 1_000
        private const val MAX_STATE_LENGTH = 255
        private val PURGE_EVERY = 12.hours
        private val FIRST_PURGE_DELAY = 2.minutes

        private val SCHEMA_V1 = listOf(
            "CREATE TABLE IF NOT EXISTS states_meta(metadata_id INTEGER PRIMARY KEY, entity_id TEXT NOT NULL UNIQUE)",
            "CREATE TABLE IF NOT EXISTS state_attributes(attributes_id INTEGER PRIMARY KEY, hash INTEGER NOT NULL, shared_attrs TEXT NOT NULL)",
            "CREATE INDEX IF NOT EXISTS ix_state_attributes_hash ON state_attributes(hash)",
            """CREATE TABLE IF NOT EXISTS states(state_id INTEGER PRIMARY KEY, metadata_id INTEGER NOT NULL, state TEXT,
               attributes_id INTEGER, last_changed_ts REAL, last_updated_ts REAL NOT NULL, context_id TEXT, context_user_id TEXT)""",
            "CREATE INDEX IF NOT EXISTS ix_states_metadata_updated ON states(metadata_id, last_updated_ts)",
            "CREATE INDEX IF NOT EXISTS ix_states_updated ON states(last_updated_ts)",
            "CREATE TABLE IF NOT EXISTS event_types(event_type_id INTEGER PRIMARY KEY, event_type TEXT NOT NULL UNIQUE)",
            """CREATE TABLE IF NOT EXISTS events(event_id INTEGER PRIMARY KEY, event_type_id INTEGER NOT NULL, event_data TEXT,
               time_fired_ts REAL NOT NULL, context_id TEXT, context_user_id TEXT)""",
            "CREATE INDEX IF NOT EXISTS ix_events_time ON events(time_fired_ts)",
        )

        /** Long-term statistics: sensors with a `state_class`, 5-minute and hourly (see [Statistics]). */
        private val SCHEMA_V2 = listOf(
            """CREATE TABLE IF NOT EXISTS statistics_meta(metadata_id INTEGER PRIMARY KEY, statistic_id TEXT NOT NULL UNIQUE,
               unit TEXT, state_class TEXT NOT NULL, name TEXT)""",
            """CREATE TABLE IF NOT EXISTS statistics_short_term(metadata_id INTEGER NOT NULL, start_ts INTEGER NOT NULL,
               mean REAL, min REAL, max REAL, state REAL, sum REAL, last_reset TEXT, PRIMARY KEY(metadata_id, start_ts))""",
            """CREATE TABLE IF NOT EXISTS statistics(metadata_id INTEGER NOT NULL, start_ts INTEGER NOT NULL,
               mean REAL, min REAL, max REAL, state REAL, sum REAL, last_reset TEXT, PRIMARY KEY(metadata_id, start_ts))""",
        )

        fun Instant.toTs(): Double = epochSeconds + nanosecondsOfSecond / 1_000_000_000.0
        fun fromTs(ts: Double): Instant {
            val seconds = kotlin.math.floor(ts).toLong()
            val micros = kotlin.math.round((ts - seconds) * 1_000_000).toLong()
            return Instant.fromEpochSeconds(seconds, micros * 1_000)
        }
    }
}
