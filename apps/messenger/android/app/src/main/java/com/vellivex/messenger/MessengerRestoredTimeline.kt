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
    private val owner: String, private val room: MessengerRoom, private val senders: Set<String>, private val policy: MessengerSafetyPolicy,
) {
    fun allows(row: HistoryLine) =
        row.room == room.id && row.attachment?.viewOnce != true && messengerTransferName(row.body) == null &&
            allows(row.sender, row.id, row.time, row.attachment != null)

    fun allows(sender: String, event: String, time: Long, media: Boolean): Boolean {
        if (sender !in senders || !policy.allows(room.id, sender, event, time)) return false
        return !room.timerIncoming(owner, sender) || !policy.incomingTimers.protectedAt(room.id, time, media)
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
            return RestoredRoomAccess(owner, room, senders, policy)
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

/**
 * Build this index once off the main thread. The lazy list can then address the
 * first or last of 50,000 archived rows without rebuilding 50,000 bubbles for each
 * receipt, edit or live reply. A live timeline is never reordered, even if the
 * timestamp on a pending send is earlier than its predecessor.
 */
internal class RestoredTimelineRows(
    private val sorted: List<HistoryLine>, checkActive: () -> Unit = {},
) {
    private val positions = hashMapOf<String, Int>()
    private val copies = ArrayList<ChatTimelineItem.Restored>(sorted.size)
    init {
        for ((i, row) in sorted.withIndex()) {
            checkActive()
            // readHistoryIndex rejects repeated event IDs in the same room.
            // Also reject ambiguous input here, before it can become a lazy-list key.
            if (positions.put(row.id, i) != null || (i > 0 && sorted[i - 1].time > row.time)) {
                positions.clear()
                break
            }
            copies.add(ChatTimelineItem.Restored(row))
        }
    }

    fun merge(live: List<MessengerMessage>, seen: Set<String> = emptySet()): List<ChatTimelineItem> {
        if (positions.isEmpty()) return live.map { ChatTimelineItem.Live(it) }
        val suppressed = hashSetOf<Int>()
        fun suppress(id: String) {
            positions[id]?.let { suppressed.add(it) }
            if (id.startsWith("restored:")) positions[id.removePrefix("restored:")]?.let { suppressed.add(it) }
        }
        seen.forEach(::suppress)
        live.forEach { suppress(it.id) }
        val hidden = suppressed.toIntArray().apply { sort() }
        val messages = live.map { ChatTimelineItem.Live(it) }
        val insertions = IntArray(live.size)
        var reached = 0
        var skipped = 0
        for ((i, message) in live.withIndex()) {
            var end = sorted.size
            while (reached < end) {
                val mid = (reached + end) ushr 1
                if (sorted[mid].time <= message.timestampMillis) reached = mid + 1 else end = mid
            }
            while (skipped < hidden.size && hidden[skipped] < reached) skipped++
            insertions[i] = i + reached - skipped
        }
        // Translate each suppressed position to the number of *visible* copies
        // before it. Runs of consecutive live duplicates have the same rank.
        for (i in hidden.indices) hidden[i] -= i
        return object : AbstractList<ChatTimelineItem>(), IndexedChatTimeline {
            override val size = live.size + sorted.size - hidden.size
            override fun positionOf(id: String): Int {
                val active = live.indexOfFirst { it.id == id }
                if (active >= 0) return insertions[active]
                if (!id.startsWith("restored:")) return -1
                val original = positions[id.removePrefix("restored:")] ?: return -1
                var visible = original
                for (i in hidden.indices) {
                    val skippedIndex = hidden[i] + i
                    if (skippedIndex > original) break
                    if (skippedIndex == original) return -1
                    visible--
                }
                for (position in insertions) {
                    if (position > visible) break
                    visible++
                }
                return visible
            }
            override fun get(index: Int): ChatTimelineItem {
                if (index !in indices) throw IndexOutOfBoundsException()
                val found = insertions.binarySearch(index)
                if (found >= 0) return messages[found]
                val copy = index - found.inv()
                var before = 0
                var end = hidden.size
                while (before < end) {
                    val mid = (before + end) ushr 1
                    if (hidden[mid] <= copy) before = mid + 1 else end = mid
                }
                return copies[copy + before]
            }
        }
    }
}

private interface IndexedChatTimeline {
    fun positionOf(id: String): Int
}

internal fun List<ChatTimelineItem>.chatPosition(id: String): Int =
    (this as? IndexedChatTimeline)?.positionOf(id) ?: indexOfFirst { it.id == id }

// Only the validated, duplicate-free merge can take this shortcut. Other
// timelines still require the full duplicate and exact-row check.
internal fun List<ChatTimelineItem>.indexedCopyPosition(line: HistoryLine): Int? {
    if (this !is IndexedChatTimeline) return null
    val position = positionOf("restored:" + line.id)
    return if ((getOrNull(position) as? ChatTimelineItem.Restored)?.line === line) position else -1
}

internal fun chatTimeline(
    live: List<MessengerMessage>, restored: List<HistoryLine>, seenLive: Set<String> = emptySet(),
): List<ChatTimelineItem> = RestoredTimelineRows(restored).merge(live, seenLive)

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
