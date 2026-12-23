package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

// Only the reference goes in Matrix room state. The duration is inside an encrypted notice.
// A real "Off" event is required. An absent reference must never undo a timer we already saw.
internal const val SHARED_TIMER_STATE = "com.vellivex.room_defaults.v1"
internal const val SHARED_TIMER_FIELD = "com.vellivex.text_timer.v1"
private const val SHARED_TIMER_BODY = "Conversation settings updated"

internal fun earlierTextTimer(personal: ChatExpiry?, shared: ChatExpiry?): ChatExpiry? =
    if (shared != null && (personal == null || shared.millis < personal.millis)) shared else personal

internal data class SharedTextTimer(val reference: String, val sentAt: Long, val duration: ChatExpiry?) {
    init { require(validPollEventId(reference) && sentAt > 0) }
    override fun toString() = "SharedTextTimer(redacted)"
}

internal fun sharedTimerNotice(room: String, duration: ChatExpiry?) = JSONObject()
    .put("msgtype", "m.notice").put("body", SHARED_TIMER_BODY)
    .put(SHARED_TIMER_FIELD, JSONObject().put("room", room).put("duration_ms", duration?.millis ?: 0L))

internal fun sharedTimerReference(event: JSONObject, room: String, creator: String): String {
    require(event.opt("type") == SHARED_TIMER_STATE && event.opt("state_key") == "" &&
        event.opt("sender") == creator && (!event.has("room_id") || event.opt("room_id") == room))
    return requireNotNull(event.getJSONObject("content").opt("reference") as? String).also { require(validPollEventId(it)) }
}

internal fun readSharedTimer(room: String, reference: String, sentAt: Long, content: JSONObject): SharedTextTimer {
    require(content.opt("msgtype") == "m.notice" && content.opt("body") == SHARED_TIMER_BODY &&
        content.keys().asSequence().all { it in setOf("msgtype", "body", SHARED_TIMER_FIELD, "m.mentions") })
    val value = content.getJSONObject(SHARED_TIMER_FIELD)
    require(value.length() == 2 && value.opt("room") == room)
    val millis = value.opt("duration_ms")
    require(millis is Long || millis is Int)
    val duration = (millis as Number).toLong()
    return SharedTextTimer(reference, sentAt,
        if (duration == 0L) null else requireNotNull(ChatExpiry.fromMillis(duration)))
}

internal fun checkedTimerUpdate(previous: SharedTextTimer?, next: SharedTextTimer?): SharedTextTimer? {
    require(previous == null || previous == next || (next != null && next.sentAt > previous.sentAt))
    return next
}

internal fun packSharedTimers(values: Map<String, SharedTextTimer>): JSONObject = JSONObject().apply {
    for ((room, setting) in values) put(room, JSONObject().put("id", setting.reference)
        .put("time", setting.sentAt).put("duration", setting.duration?.millis ?: 0L))
}

internal fun unpackSharedTimers(policy: JSONObject): Map<String, SharedTextTimer> {
    if (!policy.has("sharedTimers")) return emptyMap()
    val map = policy.getJSONObject("sharedTimers")
    return map.keys().asSequence().associateWith { room ->
        val value = map.getJSONObject(room)
        require(room.isNotBlank() && value.opt("id") is String &&
            (value.opt("time") is Long || value.opt("time") is Int) &&
            (value.opt("duration") is Long || value.opt("duration") is Int))
        val duration = value.getLong("duration")
        SharedTextTimer(value.getString("id"), value.getLong("time"),
            if (duration == 0L) null else requireNotNull(ChatExpiry.fromMillis(duration)))
    }
}

// A legacy phone can still send a regular row in a timed room. Preserve the
// periods we verified, even after an explicit Off or a longer replacement.
// Store only server times and durations in the encrypted local safety policy.
internal data class SharedTimerPeriod(val from: Long, val until: Long, val duration: ChatExpiry) {
    init { require(from > 0L && until > from) }
    override fun toString() = "SharedTimerPeriod(private)"
}

internal fun MessengerSafetyPolicy.withSharedTimer(room: String, next: SharedTextTimer): MessengerSafetyPolicy {
    require(room.isNotBlank())
    val previous = sharedTimers[room]
    checkedTimerUpdate(previous, next)
    if (next == previous) return this
    val completed = if (previous?.duration != null) {
        val period = SharedTimerPeriod(previous.sentAt, next.sentAt, previous.duration)
        sharedPeriods + (room to (sharedPeriods[room].orEmpty() + period))
    } else sharedPeriods
    return copy(sharedTimers = sharedTimers + (room to next), sharedPeriods = completed)
}

// Never use the current duration for a message from an earlier interval.
// An unrepresentable end is closed, never interpreted as a permanent row.
internal fun MessengerSafetyPolicy.sharedDeadline(room: String, sentAt: Long): Long? {
    val current = sharedTimers[room] ?: return null
    val duration = if (sentAt >= current.sentAt) current.duration ?: return null else {
        val history = sharedPeriods[room] ?: return null
        val index = history.binarySearchBy(sentAt) { it.from }
        val period = history.getOrNull(if (index >= 0) index else -index - 2) ?: return null
        if (sentAt >= period.until) return null
        period.duration
    }
    return if (sentAt >= Long.MAX_VALUE - duration.millis) 0L else sentAt + duration.millis
}

// Both the sender's copy and each recipient use the original event timestamp.
// The private read/open countdown and any earlier sender deadline still win.
internal fun MessengerSafetyPolicy.messageDeadline(room: MessengerRoom, row: MessengerMessage,
    now: Long = System.currentTimeMillis()): MessengerMessage {
    val local = incomingTimers.applyDeadline(room, row, now)
    val cap = sharedDeadline(room.id, local.timestampMillis) ?: return local
    if (room.selfNotes || local.callRecord || local.groupRequest != null || local.callInvite != null ||
        local.groupCallEvent != null || local.poll != null || local.location != null ||
        local.attachment == null && (local.text.isBlank() || messengerTransferName(local.text) != null)) return local
    if (local.expiresAt != null && local.expiresAt <= cap) return local
    return local.copy(expiresAt = cap)
}

internal fun packSharedPeriods(values: Map<String, List<SharedTimerPeriod>>) = JSONObject().apply {
    for ((room, periods) in values) {
        val rows = JSONArray()
        for (period in periods) rows.put(JSONArray().put(period.from).put(period.until).put(period.duration.millis))
        put(room, rows)
    }
}

internal fun unpackSharedPeriods(policy: JSONObject, latest: Map<String, SharedTextTimer>): Map<String, List<SharedTimerPeriod>> {
    if (!policy.has("sharedPeriods")) return emptyMap()
    val map = policy.getJSONObject("sharedPeriods")
    return map.keys().asSequence().associateWith { room ->
        val head = requireNotNull(latest[room])
        val rows = map.getJSONArray(room)
        require(room.isNotBlank() && rows.length() > 0)
        var end = 0L
        List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            require(row.length() == 3 && (0..2).all { row.get(it) is Long || row.get(it) is Int })
            val period = SharedTimerPeriod(row.getLong(0), row.getLong(1),
                requireNotNull(ChatExpiry.fromMillis(row.getLong(2))))
            require(period.from >= end && period.until <= head.sentAt)
            end = period.until
            period
        }
    }
}
