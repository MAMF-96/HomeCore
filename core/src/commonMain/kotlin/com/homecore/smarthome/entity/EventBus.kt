package com.homecore.smarthome.entity

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.serialization.json.JsonObject

/**
 * In-process publish/subscribe for [Event]s. Firing never suspends: a slow subscriber that falls more than
 * [bufferCapacity] events behind loses the oldest ones (it must not stall the hub).
 */
class EventBus(
    private val time: TimeSource = TimeSource.System,
    bufferCapacity: Int = 1024,
) {
    private val _events = MutableSharedFlow<Event>(
        replay = 0,
        extraBufferCapacity = bufferCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Every event, hot. Subscribe before the events you care about are fired. */
    val events: SharedFlow<Event> = _events.asSharedFlow()

    fun fire(event: Event) {
        _events.tryEmit(event)
    }

    fun fire(type: String, data: JsonObject = JsonObject(emptyMap()), context: Context = Context()): Event =
        Event(type, data, time.now(), context).also(::fire)

    /** Events of one [type]. */
    fun subscribe(type: String): Flow<Event> = events.filter { it.type == type }
}
