package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

/** A transition changes only messages sent from this instant onwards. Zero turns the timer off.
 * Persisting transitions, not a copy of the message, gives paginated and reloaded events the
 * same local deadline. The enclosing session safety file provides encryption and account binding. */
internal data class IncomingTimerChange(val since: Long, val duration: Long) {
    init {
        require(since > 0 && (duration == 0L || ChatExpiry.fromMillis(duration) != null))
    }
}

internal data class IncomingTimers(private val rooms: Map<String, List<IncomingTimerChange>> = emptyMap()) {
    fun active(room: String): ChatExpiry? =
        rooms[room]?.lastOrNull()?.duration?.let { ChatExpiry.fromMillis(it) }

    fun change(room: String, duration: ChatExpiry?, since: Long, newestSeen: Long = 0L): IncomingTimers {
        require(room.isNotBlank())
        val previous = rooms[room].orEmpty()
        val millis = duration?.millis ?: 0L
        if ((previous.lastOrNull()?.duration ?: 0L) == millis) return this
        // Reject clock rollback instead of changing the policy on earlier messages.
        require(since > 0 && newestSeen >= 0 && newestSeen - since <= 30_000L && newestSeen < Long.MAX_VALUE)
        val start = maxOf(since, newestSeen + 1)
        require(start > (previous.lastOrNull()?.since ?: 0L))
        return IncomingTimers(rooms + (room to (previous + IncomingTimerChange(start, millis))))
    }

    fun deadline(room: String, timestamp: Long): Long? {
        val changes = rooms[room] ?: return null
        val i = changes.binarySearchBy(timestamp) { it.since }
        val duration = changes.getOrNull(if (i >= 0) i else -i - 2)?.duration ?: return null
        if (duration == 0L) return null
        // An out-of-range timestamp must not bypass a local disappearance rule.
        return if (timestamp > Long.MAX_VALUE - duration) 0L else timestamp + duration
    }

    fun applyTo(room: MessengerRoom, message: MessengerMessage): MessengerMessage {
        if (room.isGroup || room.selfNotes || room.peerId != message.sender || message.own ||
            message.delivery != MessengerDelivery.Received || message.attachment != null ||
            message.callRecord || message.callInvite != null || message.groupCallEvent != null ||
            message.groupRequest != null || message.location != null || message.poll != null ||
            message.text.isBlank()) return message
        val expiry = deadline(room.id, message.timestampMillis) ?: return message
        if ((message.expiresAt != null && message.expiresAt <= expiry) || messengerTransferName(message.text) != null) return message
        // Include replies, forwards and edits. An edit keeps the original event timestamp.
        return message.copy(expiresAt = expiry)
    }

    fun encode(): JSONObject = JSONObject().also { json ->
        for ((room, changes) in rooms) {
            val rows = JSONArray()
            for (change in changes) rows.put(JSONArray().put(change.since).put(change.duration))
            json.put(room, rows)
        }
    }

    companion object {
        fun decode(policy: JSONObject): IncomingTimers {
            if (!policy.has("incomingTimers")) return IncomingTimers()
            val json = policy.getJSONObject("incomingTimers")
            return IncomingTimers(json.keys().asSequence().associateWith { room ->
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
                    IncomingTimerChange(since, row.getLong(1))
                }
            })
        }
    }
}
