package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

/** A transition changes only messages sent from this instant onwards. Zero turns the timer off.
 * Persisting transitions, not a copy of the message, gives paginated and reloaded events the
 * same local deadline. The enclosing session safety file provides encryption and account binding. */
internal data class IncomingTimerChange(val since: Long, val duration: Long, val afterOpen: Long = 0L) {
    init {
        require(since > 0 && (duration == 0L || ChatExpiry.fromMillis(duration) != null))
        require(afterOpen == 0L || afterOpen < duration && afterOpen in OPEN_TEXT_WINDOWS)
    }
}

internal data class IncomingTimers(private val rooms: Map<String, List<IncomingTimerChange>> = emptyMap()) {
    fun active(room: String): ChatExpiry? =
        rooms[room]?.lastOrNull()?.duration?.let { ChatExpiry.fromMillis(it) }

    fun afterOpening(room: String): ChatExpiry? =
        rooms[room]?.lastOrNull()?.afterOpen?.let(ChatExpiry::fromMillis)

    fun change(room: String, duration: ChatExpiry?, since: Long, newestSeen: Long = 0L,
        afterOpening: ChatExpiry? = null): IncomingTimers {
        require(room.isNotBlank())
        val previous = rooms[room].orEmpty()
        val millis = duration?.millis ?: 0L
        val window = afterOpening?.millis ?: 0L
        if ((previous.lastOrNull()?.duration ?: 0L) == millis &&
            (previous.lastOrNull()?.afterOpen ?: 0L) == window) return this
        if (window > 0L) require(rooms.values.sumOf { rows -> rows.count { it.afterOpen > 0L } } < MAX_OPEN_RULES)
        // Reject clock rollback instead of changing the policy on earlier messages.
        require(since > 0 && newestSeen >= 0 && newestSeen - since <= 30_000L && newestSeen < Long.MAX_VALUE)
        val start = maxOf(since, newestSeen + 1)
        require(start > (previous.lastOrNull()?.since ?: 0L))
        return IncomingTimers(rooms + (room to (previous + IncomingTimerChange(start, millis, window))))
    }

    private fun rule(room: String, timestamp: Long): IncomingTimerChange? {
        val changes = rooms[room] ?: return null
        val i = changes.binarySearchBy(timestamp) { it.since }
        return changes.getOrNull(if (i >= 0) i else -i - 2)
    }

    fun deadline(room: String, timestamp: Long): Long? {
        val duration = rule(room, timestamp)?.duration ?: return null
        if (duration == 0L) return null
        // An out-of-range timestamp must not bypass a local disappearance rule.
        return if (timestamp > Long.MAX_VALUE - duration) 0L else timestamp + duration
    }

    fun applyTo(room: MessengerRoom, message: MessengerMessage): MessengerMessage =
        applyDeadline(room, message).withoutPrivateBody()

    // Only the repository’s private timeline can hold an unopened body. Never publish it in UI state.
    fun applyDeadline(room: MessengerRoom, message: MessengerMessage): MessengerMessage {
        if (room.isGroup || room.selfNotes || room.peerId != message.sender || message.own ||
            message.delivery != MessengerDelivery.Received || message.attachment != null ||
            message.callRecord || message.callInvite != null || message.groupCallEvent != null ||
            message.groupRequest != null || message.location != null || message.poll != null ||
            message.text.isBlank()) return message
        val expiry = deadline(room.id, message.timestampMillis) ?: return message
        if (messengerTransferName(message.text) != null) return message
        val end = minOf(message.expiresAt ?: expiry, expiry)
        val window = rule(room.id, message.timestampMillis)?.afterOpen ?: 0L
        if (message.expiresAt == end && message.openWindowMillis == window) return message
        // Include replies, forwards and edits. An edit keeps the original event timestamp.
        return message.copy(expiresAt = end, openWindowMillis = window)
    }

    fun encode(): JSONObject = JSONObject().also { json ->
        for ((room, changes) in rooms) {
            val rows = JSONArray()
            for (change in changes) rows.put(JSONArray().put(change.since).put(change.duration))
            json.put(room, rows)
        }
    }

    // Keep the original [since, duration] tuples intact for older installations.
    fun openingRules(): JSONObject = JSONObject().also { json ->
        for ((room, changes) in rooms) {
            val values = JSONArray()
            for (change in changes) if (change.afterOpen > 0L)
                values.put(JSONArray().put(change.since).put(change.afterOpen))
            if (values.length() > 0) json.put(room, values)
        }
    }

    companion object {
        private const val MAX_OPEN_RULES = 4096

        fun decode(policy: JSONObject): IncomingTimers {
            val opening = if (policy.has("incomingOpenWindows")) policy.getJSONObject("incomingOpenWindows") else JSONObject()
            if (!policy.has("incomingTimers")) {
                require(opening.length() == 0)
                return IncomingTimers()
            }
            val json = policy.getJSONObject("incomingTimers")
            require(opening.keys().asSequence().all(json::has))
            var count = 0
            return IncomingTimers(json.keys().asSequence().associateWith { room ->
                val windows = mutableMapOf<Long, Long>()
                if (opening.has(room)) {
                    val rules = opening.getJSONArray(room)
                    require(rules.length() in 1..(MAX_OPEN_RULES - count))
                    count += rules.length()
                    for (i in 0 until rules.length()) {
                        val value = rules.getJSONArray(i)
                        require(value.length() == 2 && (value.get(0) is Int || value.get(0) is Long) &&
                            (value.get(1) is Int || value.get(1) is Long) && value.getLong(1) in OPEN_TEXT_WINDOWS)
                        require(windows.put(value.getLong(0), value.getLong(1)) == null)
                    }
                }
                require(room.isNotBlank())
                val rows = json.getJSONArray(room)
                require(rows.length() > 0)
                var previous = 0L
                List(rows.length()) { index ->
                    val row = rows.getJSONArray(index)
                    require(row.length() == 2)
                    val since = row.getLong(0)
                    require(since > previous)
                    previous = since
                    IncomingTimerChange(since, row.getLong(1), windows.remove(since) ?: 0L)
                }.also { require(windows.isEmpty()) }
            })
        }
    }
}
