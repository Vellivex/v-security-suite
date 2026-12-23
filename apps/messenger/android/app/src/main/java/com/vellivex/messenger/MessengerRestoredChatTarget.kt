package com.vellivex.messenger

/**
 * An in-memory route from the unlocked backup browser. Keep only routing metadata
 * and the trusted room snapshot here. Never pass file content to the live timeline.
 */
internal class RestoredChatTarget private constructor(
    private val owner: String, private val store: String, private val source: MessengerRoom,
    private val event: String, private val sender: String, private val time: Long,
    private val media: Boolean, private val position: Int, private val unlock: Any,
) {
    val room get() = source.id

    fun current(state: MessengerState, currentStore: String?, policy: MessengerSafetyPolicy?,
        blocksCurrent: Boolean, chat: MessengerRoom? = state.rooms.singleOrNull { it.id == room }): Boolean {
        if (!blocksCurrent || policy == null || state.connection != MessengerConnection.Synced ||
            state.recovery != MessengerRecovery.Ready || state.userId != owner || currentStore != store ||
            (state.selectedRoomId != null && state.selectedRoomId != room) ||
            chat == null || chat.id != room || chat.peerId != source.peerId ||
            chat.isGroup != source.isGroup || chat.selfNotes != source.selfNotes ||
            chat.contactKeyRevision != source.contactKeyRevision || chat.contactComparison != source.contactComparison ||
            chat.members != source.members || !chat.inboxReadable(owner, state.verification?.userId)) return false
        return RestoredRoomAccess.verified(owner, chat, policy, state.verification?.userId)
            ?.allows(sender, event, time, media) == true
    }

    // A backup can claim a live event ID. Only focus the exact read-only row
    // from this unlock. An edit, deletion or superseding live event wins.
    fun match(index: HistoryIndex, timeline: List<ChatTimelineItem>): Int {
        if (index.unlock !== unlock || index.owner != owner || index.storeId != store) return -1
        val line = index.rows.getOrNull(position) ?: return -1
        if (line.room != room || line.id != event || line.sender != sender || line.time != time ||
            (line.attachment != null) != media || line.attachment?.viewOnce == true) return -1
        timeline.indexedCopyPosition(line)?.let { return it }
        var found = -1
        for ((i, item) in timeline.withIndex()) {
            when (item) {
                is ChatTimelineItem.Live -> if (item.id == event) return -1
                is ChatTimelineItem.Restored -> if (item.line.id == event) {
                    if (found >= 0 || item.line !== line) return -1
                    found = i
                }
            }
        }
        return found
    }

    override fun toString() = "RestoredChatTarget(private)"

    companion object {
        fun from(index: HistoryIndex, line: HistoryLine, state: MessengerState, currentStore: String?,
            policy: MessengerSafetyPolicy?, blocksCurrent: Boolean): RestoredChatTarget? {
            val store = index.storeId ?: return null
            val chat = state.rooms.singleOrNull { it.id == line.room } ?: return null
            val position = index.rows.indexOfFirst { it === line }
            if (position < 0 || line.attachment?.viewOnce == true || messengerTransferName(line.body) != null) return null
            return RestoredChatTarget(index.owner, store, chat, line.id, line.sender, line.time,
                line.attachment != null, position, index.unlock)
                .takeIf { it.current(state, currentStore, policy, blocksCurrent, chat) }
        }
    }
}

internal fun MatrixRepository.restoredTargetCurrent(target: RestoredChatTarget): Boolean {
    val live = state.value
    val owner = live.userId ?: return false
    return target.current(live, historyStoreId(owner), safetyPolicy(owner), blockSync.value.current)
}
