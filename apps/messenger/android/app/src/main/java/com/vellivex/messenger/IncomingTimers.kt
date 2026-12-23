package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

// One policy per encrypted room. Reading a verified group is independent of
// posting there. This check never grants permission to send activity or receipts.
internal fun MessengerRoom.allowsIncomingTimers(owner: String): Boolean =
    !selfNotes && inboxReadable(owner)

internal fun MessengerState.canStartIncomingReading(): Boolean {
    val owner = userId ?: return false
    val room = selectedRoom ?: return false
    return recovery == MessengerRecovery.Ready && connection == MessengerConnection.Synced &&
        !busy && verification == null && room.allowsIncomingTimers(owner) && (room.isGroup || canSend)
}

// Archive rows have no own flag. Always distinguish the account's copies from
// incoming group messages, including messages seen before a membership change.
internal fun MessengerRoom.timerIncoming(owner: String, sender: String): Boolean =
    sender != owner && !selfNotes && (isGroup || peerId == sender)

private fun MessengerRoom.verifiedTimerAuthor(sender: String): Boolean =
    canReadHistory && encrypted && peerVerified && membership == MessengerMembership.Joined &&
        members.any { it.userId == sender && it.verified && it.membership == MessengerMembership.Joined }

/** A transition only affects new messages. A send-time limit can coexist with either a
 * one-shot viewer or a normal in-chat countdown. No message bodies are stored here. */
internal data class IncomingTimerChange(val since: Long, val duration: Long, val afterOpen: Long = 0L,
    val afterRead: Long = 0L) {
    init {
        require(since > 0 && (duration == 0L || ChatExpiry.fromMillis(duration) != null))
        require(afterOpen == 0L || afterOpen < duration && afterOpen in OPEN_TEXT_WINDOWS)
        require(afterRead == 0L || afterOpen == 0L && ChatExpiry.fromMillis(afterRead) != null)
    }
}

internal data class IncomingReadStart(val sentAt: Long, val readAt: Long) {
    init { require(sentAt > 0 && readAt > 0) }
}

internal data class IncomingTimers(
    private val rooms: Map<String, List<IncomingTimerChange>> = emptyMap(),
    private val starts: Map<String, Map<String, IncomingReadStart>> = emptyMap(),
    private val media: Map<String, List<IncomingTimerChange>> = emptyMap(),
) {
    // Separate opt-in history. Existing text-only settings never restrict a file retroactively.
    fun activeMedia(room: String): ChatExpiry? =
        media[room]?.lastOrNull()?.duration?.let(ChatExpiry::fromMillis)

    fun changeMedia(room: String, duration: ChatExpiry?, since: Long, newestSeen: Long = 0L): IncomingTimers {
        require(room.isNotBlank())
        if (activeMedia(room) == duration) return this
        val previous = media[room].orEmpty()
        val start = nextStart(previous, since, newestSeen)
        return copy(media = media + (room to (previous + IncomingTimerChange(start, duration?.millis ?: 0L))))
    }

    fun mediaDeadline(room: String, timestamp: Long): Long? {
        val change = rule(room, timestamp, media) ?: return null
        return if (change.duration == 0L) null else safeEnd(timestamp, change.duration)
    }

    fun protectedAt(room: String, timestamp: Long, attachment: Boolean): Boolean =
        if (attachment) mediaDeadline(room, timestamp) != null else deadline(room, timestamp) != null

    fun active(room: String): ChatExpiry? =
        rooms[room]?.lastOrNull()?.duration?.let(ChatExpiry::fromMillis)

    fun afterOpening(room: String): ChatExpiry? =
        rooms[room]?.lastOrNull()?.afterOpen?.let(ChatExpiry::fromMillis)

    fun afterReading(room: String): ChatExpiry? =
        rooms[room]?.lastOrNull()?.afterRead?.let(ChatExpiry::fromMillis)

    fun change(room: String, duration: ChatExpiry?, since: Long, newestSeen: Long = 0L,
        afterOpening: ChatExpiry? = null, afterReading: ChatExpiry? = null): IncomingTimers {
        require(room.isNotBlank())
        val previous = rooms[room].orEmpty()
        val millis = duration?.millis ?: 0L
        val window = afterOpening?.millis ?: 0L
        val read = afterReading?.millis ?: 0L
        if ((previous.lastOrNull()?.duration ?: 0L) == millis &&
            (previous.lastOrNull()?.afterOpen ?: 0L) == window &&
            (previous.lastOrNull()?.afterRead ?: 0L) == read) return this
        if (window > 0L) require(rooms.values.sumOf { rows -> rows.count { it.afterOpen > 0L } } < MAX_WINDOW_RULES)
        if (read > 0L) require(rooms.values.sumOf { rows -> rows.count { it.afterRead > 0L } } < MAX_WINDOW_RULES)
        val start = nextStart(previous, since, newestSeen)
        return copy(rooms = rooms + (room to (previous + IncomingTimerChange(start, millis, window, read))))
    }

    private fun nextStart(previous: List<IncomingTimerChange>, since: Long, newestSeen: Long): Long {
        // Reject clock rollback instead of changing the policy on earlier messages.
        require(since > 0 && newestSeen >= 0 && newestSeen - since <= 30_000L && newestSeen < Long.MAX_VALUE)
        val start = maxOf(since, newestSeen + 1)
        require(start > (previous.lastOrNull()?.since ?: 0L))
        return start
    }

    private fun rule(room: String, timestamp: Long,
        source: Map<String, List<IncomingTimerChange>> = rooms): IncomingTimerChange? {
        val changes = source[room] ?: return null
        val i = changes.binarySearchBy(timestamp) { it.since }
        return changes.getOrNull(if (i >= 0) i else -i - 2)
    }

    // Even an unread row with no fixed limit must stay out of previews, quick replies,
    // search, history and delivery acknowledgements. Null means a completely untimed text.
    fun deadline(room: String, timestamp: Long): Long? {
        val change = rule(room, timestamp) ?: return null
        if (change.duration == 0L) return if (change.afterRead > 0L) Long.MAX_VALUE else null
        return safeEnd(timestamp, change.duration)
    }

    private fun safeEnd(at: Long, duration: Long) = if (at > Long.MAX_VALUE - duration) 0L else at + duration

    fun deadline(room: String, timestamp: Long, event: String, now: Long): Long? {
        val limit = deadline(room, timestamp) ?: return null
        val start = starts[room]?.get(event) ?: return limit
        if (start.sentAt != timestamp || now < start.readAt) return 0L
        val duration = rule(room, timestamp)?.afterRead ?: return 0L
        return minOf(limit, safeEnd(start.readAt, duration))
    }

    /** Commit a whole visible batch once. The same row may reappear after an edit, page
     * load or restart. Its first read is final even after the current setting changes. */
    fun startReading(room: MessengerRoom, rows: List<MessengerMessage>, now: Long): IncomingTimers {
        require(now > 0)
        val existing = starts[room.id].orEmpty()
        val additions = mutableMapOf<String, IncomingReadStart>()
        for (row in rows) {
            if (row.id in existing || !validPollEventId(row.id) ||
                (room.isGroup && !room.verifiedTimerAuthor(row.sender))) continue
            val actual = applyDeadline(room, row, now)
            if (!actual.waitingForRead || (actual.expiresAt ?: 0L) <= now || actual.text.isBlank()) continue
            additions[actual.id] = IncomingReadStart(actual.timestampMillis, now)
        }
        return if (additions.isEmpty()) this else copy(starts = starts + (room.id to (existing + additions)))
    }

    fun applyTo(room: MessengerRoom, message: MessengerMessage, now: Long = System.currentTimeMillis()): MessengerMessage =
        applyDeadline(room, message, now).withoutPrivateBody()

    // Only the repository’s private timeline can hold an unopened body. Never publish it in UI state.
    fun applyDeadline(room: MessengerRoom, message: MessengerMessage, now: Long = System.currentTimeMillis()): MessengerMessage {
        // Apply the limit even to historical group events from someone who
        // has since left. Losing membership must never remove an old deadline.
        val fromRoom = if (room.isGroup) room.peerId == null else room.peerId == message.sender
        if (room.selfNotes || !fromRoom || message.own ||
            message.delivery != MessengerDelivery.Received || message.callRecord || message.callInvite != null ||
            message.groupCallEvent != null || message.groupRequest != null || message.location != null ||
            message.poll != null) return message
        if (message.attachment != null) {
            // Include blank captions and view-once rows. Keep any earlier sender deadline,
            // one-use ticket and opened marker, and never apply text viewer rules here.
            val limit = mediaDeadline(room.id, message.timestampMillis) ?: return message
            if (message.expiresAt != null && message.expiresAt <= limit) return message
            return message.copy(expiresAt = limit)
        }
        if (message.text.isBlank()) return message
        val expiry = deadline(room.id, message.timestampMillis, message.id, now) ?: return message
        if (messengerTransferName(message.text) != null) return message
        val end = minOf(message.expiresAt ?: expiry, expiry)
        val change = rule(room.id, message.timestampMillis) ?: return message
        val waiting = change.afterRead > 0L && (starts[room.id]?.containsKey(message.id) != true ||
            (room.isGroup && !room.verifiedTimerAuthor(message.sender)))
        if (message.expiresAt == end && message.openWindowMillis == change.afterOpen && message.waitingForRead == waiting) return message
        // Include replies, forwards and edits. An edit keeps the original event timestamp.
        return message.copy(expiresAt = end, openWindowMillis = change.afterOpen, waitingForRead = waiting)
    }

    fun encode() = encodeRules(rooms)
    fun mediaRules() = encodeRules(media)

    private fun encodeRules(source: Map<String, List<IncomingTimerChange>>) = JSONObject().also { json ->
        for ((room, changes) in source) {
            val rows = JSONArray()
            for (change in changes) rows.put(JSONArray().put(change.since).put(change.duration))
            json.put(room, rows)
        }
    }

    // Keep the original [since, duration] tuples intact for older installations.
    fun openingRules() = windows { it.afterOpen }
    fun readingRules() = windows { it.afterRead }

    private fun windows(duration: (IncomingTimerChange) -> Long): JSONObject = JSONObject().also { json ->
        for ((room, changes) in rooms) {
            val values = JSONArray()
            for (change in changes) if (duration(change) > 0L)
                values.put(JSONArray().put(change.since).put(duration(change)))
            if (values.length() > 0) json.put(room, values)
        }
    }

    fun readStarts(): JSONObject = JSONObject().also { json ->
        for ((room, events) in starts) {
            val values = JSONObject()
            for ((event, start) in events) values.put(event, JSONArray().put(start.sentAt).put(start.readAt))
            json.put(room, values)
        }
    }

    companion object {
        private const val MAX_WINDOW_RULES = 4096

        private fun JSONArray.checkedPair(): Pair<Long, Long> {
            require(length() == 2 && (get(0) is Int || get(0) is Long) && (get(1) is Int || get(1) is Long))
            return getLong(0) to getLong(1)
        }

        private fun decodeWindows(json: JSONObject, rooms: JSONObject): Map<String, MutableMap<Long, Long>> {
            var count = 0
            return json.keys().asSequence().associateWith { room ->
                require(rooms.has(room))
                val result = mutableMapOf<Long, Long>()
                val rules = json.getJSONArray(room)
                require(rules.length() in 1..(MAX_WINDOW_RULES - count))
                count += rules.length()
                for (i in 0 until rules.length()) {
                    val (since, window) = rules.getJSONArray(i).checkedPair()
                    require(window > 0L && result.put(since, window) == null)
                }
                result
            }
        }

        fun decode(policy: JSONObject): IncomingTimers {
            fun field(name: String) = if (policy.has(name)) policy.getJSONObject(name) else JSONObject()
            val json = field("incomingTimers")
            val opening = decodeWindows(field("incomingOpenWindows"), json)
            val reading = decodeWindows(field("incomingReadWindows"), json)
            fun decodeRules(source: JSONObject, text: Boolean) = source.keys().asSequence().associateWith { room ->
                require(room.isNotBlank())
                val rows = source.getJSONArray(room)
                require(rows.length() > 0)
                var previous = 0L
                List(rows.length()) { index ->
                    val (since, duration) = rows.getJSONArray(index).checkedPair()
                    require(since > previous)
                    previous = since
                    if (text) IncomingTimerChange(since, duration, opening[room]?.remove(since) ?: 0L,
                        reading[room]?.remove(since) ?: 0L)
                    else IncomingTimerChange(since, duration)
                }.also { if (text) require(opening[room].isNullOrEmpty() && reading[room].isNullOrEmpty()) }
            }
            val timers = IncomingTimers(decodeRules(json, text = true),
                media = decodeRules(field("incomingMediaTimers"), text = false))
            val saved = field("incomingReadStarts")
            return timers.copy(starts = saved.keys().asSequence().associateWith { room ->
                val events = saved.getJSONObject(room)
                require(events.length() > 0)
                events.keys().asSequence().associateWith { event ->
                    val (sentAt, readAt) = events.getJSONArray(event).checkedPair()
                    require(validPollEventId(event) && (timers.rule(room, sentAt)?.afterRead ?: 0L) > 0L)
                    IncomingReadStart(sentAt, readAt)
                }
            })
        }
    }
}
