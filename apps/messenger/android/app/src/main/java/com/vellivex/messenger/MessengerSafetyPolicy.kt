package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject

internal const val MESSAGE_RETRACTION_MILLIS = 86_400_000L

internal fun MessengerMessage.canRetract(now: Long): Boolean =
    own && delivery == MessengerDelivery.Sent && id.startsWith('$') &&
        timestampMillis in (now - MESSAGE_RETRACTION_MILLIS + 1)..now

// A new Matrix event may carry the server's clock before the phone reaches it.
// This only permits a pending request. The action still requires canRetract at dispatch.
internal fun MessengerMessage.canRequestRetraction(now: Long): Boolean =
    canRetract(now) || (own && delivery == MessengerDelivery.Sent && id.startsWith('$') &&
        timestampMillis > now && timestampMillis <= now + 30_000L)

/** Per-installation policy. No message bodies or attachment keys are kept here. */
internal data class MessengerSafetyPolicy(
    val blocked: Set<String> = emptySet(),
    val blockedGroups: Set<String> = emptySet(),
    val clearedThrough: Map<String, Long> = emptyMap(),
    val hidden: Map<String, Set<String>> = emptyMap(),
) {
    fun allows(room: String, sender: String, eventId: String, timestamp: Long) =
        sender !in blocked && room !in blockedGroups && timestamp > (clearedThrough[room] ?: Long.MIN_VALUE) &&
            eventId !in hidden[room].orEmpty()

    fun visibleRoom(room: MessengerRoom): MessengerRoom? {
        if (room.id in blockedGroups || room.peerId in blocked) return null
        if (!room.isGroup || room.members.none { it.userId in blocked }) return room
        if (room.membership == MessengerMembership.Invited) return null
        // Never drop a blocked person from the roster and then send to the entire room.
        return room.copy(peerVerified = false, canReadHistory = false, canInvite = false,
            hasConferenceCall = false, canPublishConferenceMembership = false)
    }

    fun hide(room: String, event: String) = copy(hidden = hidden + (room to (hidden[room].orEmpty() + event)))

    fun clear(room: String, through: Long) = copy(
        clearedThrough = clearedThrough + (room to maxOf(through, clearedThrough[room] ?: Long.MIN_VALUE)),
    )

    fun encode(): ByteArray {
        val times = JSONObject()
        clearedThrough.forEach { (id, time) -> times.put(id, time) }
        val markers = JSONObject()
        hidden.forEach { (id, ids) -> markers.put(id, JSONArray(ids.toList())) }
        return JSONObject().put("version", 1).put("users", JSONArray(blocked.toList()))
            .put("groups", JSONArray(blockedGroups.toList())).put("times", times)
            .put("hidden", markers).toString().encodeToByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): MessengerSafetyPolicy {
            val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            require(json.getInt("version") == 1)
            fun ids(values: JSONArray) = (0 until values.length()).map { values.getString(it) }.toSet()
            val times = json.getJSONObject("times")
            val markers = json.getJSONObject("hidden")
            return MessengerSafetyPolicy(
                ids(json.getJSONArray("users")), ids(json.getJSONArray("groups")),
                times.keys().asSequence().associateWith { times.getLong(it) },
                markers.keys().asSequence().associateWith { ids(markers.getJSONArray(it)) },
            )
        }
    }
}
