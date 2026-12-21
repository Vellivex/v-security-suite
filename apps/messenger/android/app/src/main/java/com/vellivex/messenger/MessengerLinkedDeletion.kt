package com.vellivex.messenger

import java.io.Closeable
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.DateDividerMode
import org.matrix.rustcomponents.sdk.EventOrTransactionId
import org.matrix.rustcomponents.sdk.MessageType
import org.matrix.rustcomponents.sdk.MsgLikeKind
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.TaskHandle
import org.matrix.rustcomponents.sdk.Timeline
import org.matrix.rustcomponents.sdk.TimelineConfiguration
import org.matrix.rustcomponents.sdk.TimelineDiff
import org.matrix.rustcomponents.sdk.TimelineFilter
import org.matrix.rustcomponents.sdk.TimelineFocus
import org.matrix.rustcomponents.sdk.TimelineItem
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.TimelineListener
import uniffi.matrix_sdk_ui.TimelineReadReceiptTracking

private const val LINKED_HIDE_FIELD = "com.vellivex.hide.v1"
private const val LINKED_CLEAR_FIELD = "com.vellivex.clear.v1"
private const val LINKED_HIDE_BODY = "Private settings updated"

internal fun MessengerRoom.privateNotesForDeletion() = selfNotes && !isGroup && peerId == null &&
    members.isEmpty() && encrypted && peerVerified && canReadHistory && !contactKeyChanged &&
    !contactComparison.requiresCheck && membership == MessengerMembership.Joined && BlockList.Groups.valid(id)

internal fun MessengerMessage.mayHideOnLinkedDevices() =
    validPollEventId(id) && id.all { it.code in 33..126 } &&
        delivery == (if (own) MessengerDelivery.Sent else MessengerDelivery.Received) &&
        !callRecord && callInvite == null && groupCallEvent == null

internal sealed interface LinkedChange {
    val room: String
    fun notice(owner: String, notes: MessengerRoom): JSONObject
}

private fun linkedPayload(content: JSONObject, field: String, owner: String, sender: String,
    notes: MessengerRoom): JSONObject? {
    if (!notes.privateNotesForDeletion() || sender != owner || matrixUserId(owner) != owner ||
        content.opt("msgtype") != "m.notice" || content.opt("body") != LINKED_HIDE_BODY ||
        content.keys().asSequence().any { it !in setOf("body", "msgtype", field, "m.mentions") } ||
        (content.has("m.mentions") && content.optJSONObject("m.mentions")?.length() != 0)) return null
    return content.optJSONObject(field)?.takeIf { it.opt("owner") == owner && it.opt("notes") == notes.id }
}

// A single monotonic marker, never a range, remote redaction, message body or attachment key.
// The owner and personal room bindings are part of the encrypted message, not room state.
internal data class LinkedDeletion(override val room: String, val event: String) : LinkedChange {
    private fun valid() = BlockList.Groups.valid(room) && validPollEventId(event) && event.all { it.code in 33..126 }
    override fun toString() = "LinkedDeletion(redacted)"

    override fun notice(owner: String, notes: MessengerRoom): JSONObject {
        require(valid() && matrixUserId(owner) == owner && notes.privateNotesForDeletion())
        return JSONObject().put("msgtype", "m.notice").put("body", LINKED_HIDE_BODY)
            .put(LINKED_HIDE_FIELD, JSONObject().put("owner", owner).put("notes", notes.id)
                .put("room", room).put("event", event))
    }

    companion object {
        fun read(content: JSONObject, owner: String, sender: String, notes: MessengerRoom): LinkedDeletion? {
            val data = linkedPayload(content, LINKED_HIDE_FIELD, owner, sender, notes) ?: return null
            if (data.length() != 4) return null
            val room = data.opt("room") as? String ?: return null
            val event = data.opt("event") as? String ?: return null
            return LinkedDeletion(room, event).takeIf { it.valid() }
        }
    }
}

// A clear is a different command. Never infer it from a missing message ID,
// a local clock, the time a phone comes online, or a single-message request.
internal data class LinkedClear(override val room: String, val event: String, val through: Long) : LinkedChange {
    private fun valid() = BlockList.Groups.valid(room) && validPollEventId(event) &&
        event.all { it.code in 33..126 } && through > 0
    override fun toString() = "LinkedClear(redacted)"

    override fun notice(owner: String, notes: MessengerRoom): JSONObject {
        require(valid() && matrixUserId(owner) == owner && notes.privateNotesForDeletion())
        return JSONObject().put("msgtype", "m.notice").put("body", LINKED_HIDE_BODY)
            .put(LINKED_CLEAR_FIELD, JSONObject().put("owner", owner).put("notes", notes.id)
                .put("room", room).put("event", event).put("through", through))
    }

    companion object {
        fun selected(room: String, messages: List<MessengerMessage>): LinkedClear? {
            if (messages.any { it.delivery == MessengerDelivery.Queued || it.delivery == MessengerDelivery.Failed }) return null
            val last = messages.maxByOrNull { it.timestampMillis } ?: return null
            if (!last.mayHideOnLinkedDevices()) return null
            return LinkedClear(room, last.id, last.timestampMillis).takeIf { it.valid() }
        }

        fun read(content: JSONObject, owner: String, sender: String, notes: MessengerRoom,
            serverTime: Long, now: Long = System.currentTimeMillis()): LinkedClear? {
            val data = linkedPayload(content, LINKED_CLEAR_FIELD, owner, sender, notes) ?: return null
            if (data.length() != 5 || serverTime <= 0 || serverTime > now + 30_000L) return null
            val room = data.opt("room") as? String ?: return null
            val event = data.opt("event") as? String ?: return null
            val through = when (val value = data.opt("through")) {
                is Long -> value
                is Int -> value.toLong()
                else -> return null
            }
            return LinkedClear(room, event, through).takeIf { it.valid() && through <= serverTime }
        }
    }
}

// Replayed requests must not cause another disk write or disturb existing local settings.
internal fun MessengerSafetyPolicy.withLinkedDeletions(batch: Set<LinkedChange>): MessengerSafetyPolicy {
    val additions = batch.filterIsInstance<LinkedDeletion>().filterNot { it.event in hidden[it.room].orEmpty() }
        .groupBy({ it.room }, { it.event })
    val clears = batch.filterIsInstance<LinkedClear>().filter { it.through > (clearedThrough[it.room] ?: 0L) }
        .groupBy { it.room }.mapValues { (_, requests) -> requests.maxOf { it.through } }
    if (additions.isEmpty() && clears.isEmpty()) return this
    return copy(hidden = hidden + additions.mapValues { (room, events) -> hidden[room].orEmpty() + events },
        clearedThrough = clearedThrough + clears)
}

// Listen to the recent Note to Self window and subsequent decrypted updates. There is no
// history sweep, read receipt, visible reply or open-chat dependency. The repository checks
// the room again under the session lock before applying a batch.
internal class LinkedDeletionWatch private constructor(
    private val timeline: Timeline, private val handle: TaskHandle,
) : Closeable {
    override fun close() {
        try { handle.cancel() } finally {
            try { handle.close() } finally { timeline.close() }
        }
    }

    companion object {
        private const val WINDOW = 128

        suspend fun start(room: Room, notes: MessengerRoom, owner: String,
            apply: (Set<LinkedChange>) -> Unit): LinkedDeletionWatch {
            require(notes.privateNotesForDeletion() && notes.id == room.id())
            val configuration = TimelineConfiguration(TimelineFocus.Live(false), TimelineFilter.All,
                "private-settings", DateDividerMode.DAILY, TimelineReadReceiptTracking.DISABLED, false)
            val timeline = room.timelineWithConfiguration(configuration)
            try {
                val listener = timeline.addListener(object : TimelineListener {
                    override fun onUpdate(diff: List<TimelineDiff>) {
                        try {
                            val pending = linkedSetOf<LinkedChange>()
                            var inspected = 0
                            for (change in diff.asReversed()) {
                                val items = when (change) {
                                    is TimelineDiff.Reset -> change.values
                                    is TimelineDiff.Append -> change.values
                                    is TimelineDiff.PushBack -> listOf(change.value)
                                    is TimelineDiff.PushFront -> listOf(change.value)
                                    is TimelineDiff.Insert -> listOf(change.value)
                                    is TimelineDiff.Set -> listOf(change.value)
                                    else -> continue
                                }
                                for (item in items.asReversed()) {
                                    if (++inspected > WINDOW) break
                                    readItem(item, notes, owner)?.let { pending.add(it) }
                                }
                                if (inspected >= WINDOW || change is TimelineDiff.Reset) break
                            }
                            if (pending.isNotEmpty()) apply(pending)
                        } finally { diff.forEach(TimelineDiff::destroy) }
                    }
                })
                return LinkedDeletionWatch(timeline, listener)
            } catch (e: Exception) {
                timeline.close()
                throw e
            }
        }

        private fun readItem(item: TimelineItem, notes: MessengerRoom, owner: String): LinkedChange? {
            try {
                val event = item.asEvent() ?: return null
                try {
                    if (!event.isRemote || !event.isOwn || event.sender != owner ||
                        event.eventOrTransactionId !is EventOrTransactionId.EventId) return null
                    val kind = (event.content as? TimelineItemContent.MsgLike)?.content?.kind as? MsgLikeKind.Message
                        ?: return null
                    if (kind.content.isEdited || kind.content.msgType !is MessageType.Notice ||
                        !canRenderStrictTimelineText(true, event.lazyProvider.getShields(true))) return null
                    val debug = event.lazyProvider.debugInfo()
                    if (debug.latestEditJson != null) return null
                    val content = JSONObject(debug.originalJson ?: return null).optJSONObject("content") ?: return null
                    return if (content.has(LINKED_CLEAR_FIELD))
                        LinkedClear.read(content, owner, event.sender, notes, event.timestamp.toLong())
                    else LinkedDeletion.read(content, owner, event.sender, notes)
                } finally { event.destroy() }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { return null }
        }
    }
}
