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

// A local echo and its authenticated replacement can coexist under the same
// event ID with different timestamps. The visible row proves user selection.
// Only the fresh server row can authorise a redaction. Null means refuse.
internal fun retractionWait(account: String, id: String, selected: MessengerMessage?,
    confirmed: MessengerMessage?, now: Long): Long? {
    if (selected == null || selected.id != id || selected.sender != account || !selected.own ||
        selected.delivery != MessengerDelivery.Sent || !id.startsWith('$')) return null
    if (confirmed == null) return if (selected.canRequestRetraction(now)) 100L else null
    if (confirmed.id != id || confirmed.sender != account || !confirmed.canRequestRetraction(now)) return null
    return if (confirmed.canRetract(now)) 0L else (confirmed.timestampMillis - now).coerceIn(1L, 500L)
}

/** Per-installation policy. No message bodies or attachment keys are kept here. */
internal data class MessengerSafetyPolicy(
    val phoneUsers: Set<String> = emptySet(),
    val phoneGroups: Set<String> = emptySet(),
    val clearedThrough: Map<String, Long> = emptyMap(),
    val hidden: Map<String, Set<String>> = emptyMap(),
    val accountBlocks: AccountBlocks? = null,
    val incomingTimers: IncomingTimers = IncomingTimers(),
    val sharedTimers: Map<String, SharedTextTimer> = emptyMap(),
    val sharedTimerHeads: Map<String, SharedTimerHead> = emptyMap(),
    val sharedPeriods: Map<String, List<SharedTimerPeriod>> = emptyMap(),
) {
    // A remote unblock never removes a separate phone-only rule.
    val blocked = phoneUsers + accountBlocks?.users.orEmpty()
    val blockedGroups = phoneGroups + accountBlocks?.rooms.orEmpty()

    fun phoneBlock(id: String, group: Boolean, block: Boolean): MessengerSafetyPolicy =
        if (group) copy(phoneGroups = if (block) phoneGroups + id else phoneGroups - id)
        else copy(phoneUsers = if (block) phoneUsers + id else phoneUsers - id)

    fun allows(room: String, sender: String, eventId: String, timestamp: Long) =
        sender !in blocked && room !in blockedGroups && !deleted(room, eventId, timestamp)

    fun deleted(room: String, eventId: String, timestamp: Long): Boolean =
        timestamp <= (clearedThrough[room] ?: Long.MIN_VALUE) || eventId in hidden[room].orEmpty()

    fun visibleRoom(room: MessengerRoom): MessengerRoom? {
        if (room.id in blockedGroups || room.peerId in blocked) return null
        if (!room.isGroup) return room
        val paused = room.members.any { it.userId in blocked }
        if (paused && room.membership == MessengerMembership.Invited) return null
        val trusted = !paused && room.encrypted && room.membership == MessengerMembership.Joined &&
            room.canReadHistory && room.members.all { it.verified }
        // Only show labels supplied by joined members in a trusted group. Preserve every
        // identity and membership revision for moderation, key sharing and call checks.
        val members = room.members.map {
            if (it.label != null && (!trusted || it.membership != MessengerMembership.Joined)) it.copy(label = null) else it
        }
        if (trusted) return if (members == room.members) room else room.copy(members = members)
        return room.copy(title = PRIVATE_GROUP_NAME, members = members, peerVerified = false,
            canReadHistory = false, canInvite = false, hasConferenceCall = false, canPublishConferenceMembership = false)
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
        return JSONObject().put("version", 2).put("users", JSONArray(phoneUsers.toList()))
            .apply {
                accountBlocks?.let { blocks ->
                    put("account", JSONObject().put("users", JSONArray(blocks.users.toList()))
                        .put("rooms", JSONArray(blocks.rooms.toList())))
                }
            }
            .put("groups", JSONArray(phoneGroups.toList())).put("times", times)
            .put("sharedTimers", packSharedTimers(sharedTimers))
            .apply { if (sharedTimerHeads.isNotEmpty()) put("sharedTimerHeads", packTimerHeads(sharedTimerHeads)) }
            .apply { if (sharedPeriods.isNotEmpty()) put("sharedPeriods", packSharedPeriods(sharedPeriods)) }
            .put("hidden", markers).put("incomingTimers", incomingTimers.encode())
            .apply { incomingTimers.mediaRules().takeIf { it.length() > 0 }?.let { put("incomingMediaTimers", it) } }
            .apply { incomingTimers.openingRules().takeIf { it.length() > 0 }?.let { put("incomingOpenWindows", it) } }
            .apply { incomingTimers.readingRules().takeIf { it.length() > 0 }?.let { put("incomingReadWindows", it) } }
            .apply { incomingTimers.readStarts().takeIf { it.length() > 0 }?.let { put("incomingReadStarts", it) } }
            .toString().encodeToByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): MessengerSafetyPolicy {
            val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            val version = json.getInt("version")
            require(version in 1..2)
            fun ids(values: JSONArray) = (0 until values.length()).map { values.getString(it) }.toSet()
            val times = json.getJSONObject("times")
            val markers = json.getJSONObject("hidden")
            val shared = unpackSharedTimers(json)
            return MessengerSafetyPolicy(
                ids(json.getJSONArray("users")), ids(json.getJSONArray("groups")),
                times.keys().asSequence().associateWith { times.getLong(it) },
                markers.keys().asSequence().associateWith { ids(markers.getJSONArray(it)) },
                accountBlocks = if (version == 2 && json.has("account")) json.getJSONObject("account").let {
                    AccountBlocks(ids(it.getJSONArray("users")), ids(it.getJSONArray("rooms")))
                } else null,
                incomingTimers = IncomingTimers.decode(json),
                sharedTimers = shared,
                sharedTimerHeads = unpackTimerHeads(json, shared),
                sharedPeriods = unpackSharedPeriods(json, shared),
            )
        }
    }
}
