package com.vellivex.messenger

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
        val duration = value.getLong("duration")
        SharedTextTimer(value.getString("id"), value.getLong("time"),
            if (duration == 0L) null else requireNotNull(ChatExpiry.fromMillis(duration)))
    }
}
