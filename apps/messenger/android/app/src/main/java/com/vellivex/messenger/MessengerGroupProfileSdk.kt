package com.vellivex.messenger

import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.DateDividerMode
import org.matrix.rustcomponents.sdk.EventOrTransactionId
import org.matrix.rustcomponents.sdk.MessageType
import org.matrix.rustcomponents.sdk.MsgLikeKind
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.RoomStateEvent
import org.matrix.rustcomponents.sdk.Timeline
import org.matrix.rustcomponents.sdk.TimelineConfiguration
import org.matrix.rustcomponents.sdk.TimelineFilter
import org.matrix.rustcomponents.sdk.TimelineFocus
import org.matrix.rustcomponents.sdk.TimelineItemContent
import uniffi.matrix_sdk_ui.TimelineEventFocusThreadMode
import uniffi.matrix_sdk_ui.TimelineReadReceiptTracking
import uniffi.ruma_events.StateEventType

// Compare both directions. Checking only the members seen earlier misses a new join
// or invitation that sync delivered while the preceding snapshot was being verified.
internal fun checkedGroupProfileJoins(
    members: List<MessengerGroupMember>, events: List<RoomStateEvent>,
): Map<String, String>? {
    val expected = members.associateBy { it.userId }
    if (members.size !in 1..GROUP_MAX_MEMBERS || expected.size != members.size || members.any { !it.verified }) return null
    val active = mutableSetOf<String>()
    val joins = mutableMapOf<String, String>()
    for (entry in events) {
        val state = try { JSONObject(entry.contentJson).opt("membership") }
            catch (_: org.json.JSONException) { return null }
        val user = entry.stateKey
        if (state == "leave" || state == "ban") {
            if (user in expected) return null
            continue
        }
        val member = expected[user] ?: return null
        if (!active.add(user)) return null
        when (member.membership) {
            MessengerMembership.Invited -> if (state != "invite") return null
            MessengerMembership.Joined -> {
                if (state != "join" || entry.sender != user) return null
                joins[user] = entry.eventId ?: return null
            }
        }
    }
    return joins.takeIf { active == expected.keys }
}

// Always use a fresh, safety-filtered snapshot. Invite previews, incomplete membership,
// unverified devices and rooms with a blocked participant get no decrypted profile.
internal suspend fun Room.profileSource(snapshot: MessengerRoom, self: String, editing: Boolean = false): GroupProfileSource? {
    if (!snapshot.isGroup || !snapshot.encrypted || !snapshot.canReadHistory ||
        snapshot.membership != MessengerMembership.Joined || !snapshot.members.all { it.verified }) return null
    return try {
        val name = rawName()?.let(::normalizedGroupName) ?: return null
        val topic = topic().orEmpty()
        val reference = groupProfileReference(topic)
        if (name != PRIVATE_GROUP_NAME && reference == null && !editing) return null
        val creator = stateEvents(StateEventType.RoomCreate).singleOrNull { it.stateKey.isEmpty() }?.sender ?: return null
        if (reference != null) {
            val pointer = stateEvents(StateEventType.RoomTopic).singleOrNull { it.stateKey.isEmpty() } ?: return null
            if (pointer.sender != creator || JSONObject(pointer.contentJson).opt("topic") != topic) return null
        }
        val joins = checkedGroupProfileJoins(snapshot.members, stateEvents(StateEventType.RoomMember)) ?: return null
        GroupProfileSource(snapshot.id, creator, self, joins, name, topic, snapshot.canPost).takeIf { it.eligible }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null } // Missing profile state must never disable group administration or leaving.
}

internal typealias NoticeReader = suspend (org.matrix.rustcomponents.sdk.EventTimelineItem) -> JSONObject?

internal suspend fun Room.fetchGroupProfile(source: GroupProfileSource, readProtected: NoticeReader): GroupProfile? {
    val id = source.reference ?: return null
    return fetchCreatorNotice(id, source.creator, "group-details",readProtected) { content, _ ->
        authenticatedGroupProfile(source, id, source.creator, content)
    }
}

internal suspend fun Room.fetchGroupNotice(id: String, sender: String, readProtected: NoticeReader): JSONObject? =
    fetchCreatorNotice(id, sender, "member-label",readProtected) { content, _ -> content }

internal suspend fun Room.fetchSharedTimer(roomId: String, id: String, creator: String, readProtected: NoticeReader): SharedTextTimer? =
    fetchCreatorNotice(id, creator, "text-timer",readProtected) { content, timestamp ->
        readSharedTimer(roomId, id, timestamp, content)
    }

private suspend fun <T: Any> Room.fetchCreatorNotice(id: String, creator: String, label: String,
    readProtected: NoticeReader, parse: (JSONObject, Long) -> T?): T? {
    suspend fun read(timeline: Timeline): T? {
        val event = timeline.getEventTimelineItemByEventId(id)
        try {
            if (!event.isRemote || event.sender != creator ||
                (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId != id) return null
            val kind = (event.content as? TimelineItemContent.MsgLike)?.content?.kind as? MsgLikeKind.Message ?: return null
            if (kind.content.isEdited) return null
            if (kind.content.msgType is MessageType.Text)
                return parse(readProtected(event) ?: return null,event.timestamp.toLong())
            if (kind.content.msgType !is MessageType.Notice ||
                !canRenderStrictTimelineText(true,event.lazyProvider.getShields(true))) return null
            val debug = event.lazyProvider.debugInfo()
            if (debug.latestEditJson != null) return null
            val content = JSONObject(debug.originalJson ?: return null).optJSONObject("content") ?: return null
            return parse(content, event.timestamp.toLong())
        } finally { event.destroy() }
    }

    // First use the existing SDK event cache. On cold restore the referenced event may
    // be far outside the live window. Focus on it without tracking or sending read receipts.
    try { timeline().use { read(it) }?.let { return it } } catch (_: ClientException) { }
    val target = TimelineFocus.Event(id, 1u, TimelineEventFocusThreadMode.Automatic(false))
    val configuration = TimelineConfiguration(target, TimelineFilter.All, label, DateDividerMode.DAILY,
        TimelineReadReceiptTracking.DISABLED, false)
    return timelineWithConfiguration(configuration).use { read(it) }
}
