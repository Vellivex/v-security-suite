package com.vellivex.messenger

/**
 * This projection is private to the current screen. Never turn a backup record into a
 * MessengerMessage. Recorded senders are claims in a user-supplied file, not signed events.
 */
internal sealed class ChatTimelineItem {
    abstract val id: String
    abstract val timestampMillis: Long
    class Live(val message: MessengerMessage) : ChatTimelineItem() {
        override val id = message.id
        override val timestampMillis = message.timestampMillis
    }
    class Restored(val line: HistoryLine) : ChatTimelineItem() {
        override val id = "restored:" + line.id
        override val timestampMillis = line.time
    }
}

internal fun MessengerRoom.historyTrustCurrent(owner: String, verifying: String?) =
    !contactKeyChanged && !contactComparison.requiresCheck &&
        (verifying == null || (verifying != owner && verifying != peerId && members.none { it.userId == verifying }))

/** Apply the same room and sender checks to the archive browser, local combination and chat rows. */
internal class RestoredRoomAccess private constructor(
    private val room: MessengerRoom, private val senders: Set<String>, private val policy: MessengerSafetyPolicy,
) {
    fun allows(row: HistoryLine) =
        row.room == room.id && row.attachment?.viewOnce != true && messengerTransferName(row.body) == null &&
            allows(row.sender, row.id, row.time, row.attachment != null)

    fun allows(sender: String, event: String, time: Long, media: Boolean): Boolean {
        if (sender !in senders || !policy.allows(room.id, sender, event, time)) return false
        return sender != room.peerId || !policy.incomingTimers.protectedAt(room.id, time, media)
    }

    companion object {
        fun verified(owner: String, room: MessengerRoom, policy: MessengerSafetyPolicy,
            verifying: String? = null): RestoredRoomAccess? {
            if (!room.historyTrustCurrent(owner, verifying) ||
                policy.visibleRoom(room)?.canArchiveHistory() != true) return null
            val senders = when {
                room.selfNotes && !room.isGroup -> setOf(owner)
                room.isGroup -> room.members.filter { it.verified && it.membership == MessengerMembership.Joined }
                    .mapTo(mutableSetOf()) { it.userId }.also { if (owner !in it) return null }
                room.peerId != null -> setOf(owner, room.peerId)
                else -> return null
            }
            return RestoredRoomAccess(room, senders, policy)
        }
    }
}

internal fun HistoryIndex.chatRows(
    account: String, store: String?, room: MessengerRoom, policy: MessengerSafetyPolicy,
    verifying: String? = null,
    checkActive: () -> Unit = {},
): List<HistoryLine> {
    if (account != owner || store == null || storeId != store) return emptyList()
    val access = RestoredRoomAccess.verified(owner, room, policy, verifying) ?: return emptyList()
    return rows.filter { row ->
        checkActive()
        access.allows(row)
    }.sortedBy { it.time }
}

/** Preserve server order, including pending deliveries. The archived side is chronological. */
internal fun chatTimeline(
    live: List<MessengerMessage>, restored: List<HistoryLine>, seenLive: Set<String> = emptySet(),
): List<ChatTimelineItem> {
    if (restored.isEmpty()) return live.map { ChatTimelineItem.Live(it) }
    val current = live.mapTo(hashSetOf()) { it.id }
    return buildList {
        var n = 0
        fun appendBefore(time: Long) {
            while (n < restored.size && restored[n].time <= time) {
                val line = restored[n++]
                if (line.id !in current && line.id !in seenLive) add(ChatTimelineItem.Restored(line))
            }
        }
        for (item in live) {
            appendBefore(item.timestampMillis)
            add(ChatTimelineItem.Live(item))
        }
        appendBefore(Long.MAX_VALUE)
    }
}

internal fun HistoryLine.matchesHistory(query: String): Boolean =
    query.isEmpty() || sender.contains(query, true) || attachment?.name?.contains(query, true) == true ||
        parseChatDisplay(body).text.contains(query, true)

private fun ChatSearchFilter.acceptsCopy(line: HistoryLine, account: String?): Boolean = when (this) {
    ChatSearchFilter.All -> true
    ChatSearchFilter.Sent -> line.sender == account
    ChatSearchFilter.Received -> line.sender != account
    ChatSearchFilter.Media -> when (line.attachment?.kind) {
        MessengerAttachmentKind.Image, MessengerAttachmentKind.Gif, MessengerAttachmentKind.Video -> true
        else -> false
    }
    ChatSearchFilter.Audio -> line.attachment?.kind == MessengerAttachmentKind.Voice ||
        line.attachment?.kind == MessengerAttachmentKind.Audio
    ChatSearchFilter.Files -> line.attachment?.kind == MessengerAttachmentKind.File
    ChatSearchFilter.Links -> line.attachment == null && localSiteUri(parseChatDisplay(line.body).text) != null
    ChatSearchFilter.Polls, ChatSearchFilter.Pinned -> false
}

internal fun searchChatTimeline(
    timeline: List<ChatTimelineItem>, account: String?, query: String, filter: ChatSearchFilter,
    checkActive: () -> Unit = {},
): List<ChatTimelineItem> {
    val needle = query.trim()
    if (needle.isEmpty() && filter == ChatSearchFilter.All) return emptyList()
    val live = timeline.mapNotNull { (it as? ChatTimelineItem.Live)?.message }
    val ids = searchChatMessages(live, needle, filter, checkActive).mapTo(hashSetOf()) { it.id }
    return timeline.asReversed().filter { item ->
        checkActive()
        when (item) {
            is ChatTimelineItem.Live -> item.id in ids
            is ChatTimelineItem.Restored -> filter.acceptsCopy(item.line, account) && item.line.matchesHistory(needle)
        }
    }
}
