package com.vellivex.messenger

/**
 * An in-memory consent for the current sign-in. The chat menu and a jump from the
 * browser grant one room. Showing copies in multiple chats requires explicit consent.
 * Later joins and newly verified contacts cannot inherit an earlier unlock.
 */
internal class RestoredChatScope private constructor(
    val owner: String, val store: String, val onlyRoom: String?,
    private val approved: Map<String, MessengerRoom>,
) {
    fun includes(room: String) = room in approved

    private fun unchanged(chat: MessengerRoom, source: MessengerRoom) =
        chat.peerId == source.peerId && chat.selfNotes == source.selfNotes &&
            chat.isGroup == source.isGroup && chat.members == source.members &&
            chat.contactKeyRevision == source.contactKeyRevision && chat.contactComparison == source.contactComparison &&
            chat.automaticContactCheck == source.automaticContactCheck && chat.firstContact == source.firstContact &&
            chat.earlierTimersUnavailable == source.earlierTimersUnavailable

    fun inboxAccess(account: String, chat: MessengerRoom, policy: MessengerSafetyPolicy,
        verifying: String?): RestoredRoomAccess? {
        val source = approved[chat.id] ?: return null
        if (onlyRoom != null || account != owner || !unchanged(chat, source) ||
            !chat.inboxReadable(account, verifying)) return null
        return RestoredRoomAccess.verified(account, chat, policy, verifying)
    }

    fun current(state: MessengerState, currentStore: String?, policy: MessengerSafetyPolicy?,
        blocksCurrent: Boolean): Boolean {
        if (!blocksCurrent || policy == null || state.userId != owner || currentStore != store ||
            state.connection != MessengerConnection.Synced || state.recovery != MessengerRecovery.Ready ||
            (onlyRoom != null && state.selectedRoomId != onlyRoom)) return false
        val checked = hashSetOf<String>()
        for (chat in state.rooms) {
            val source = approved[chat.id] ?: continue
            if (!checked.add(chat.id) || !unchanged(chat, source) ||
                !eligible(owner, chat, policy, state.verification?.userId)) return false
        }
        return checked.size == approved.size
    }

    // Run after the complete file has authenticated. Retain only authorised rows,
    // preserving the original attachment offset, digest and row identity for focus.
    fun project(index: HistoryIndex, policy: MessengerSafetyPolicy, checkActive: () -> Unit = {}): HistoryIndex? {
        if (index.owner != owner || index.storeId != store) return null
        val allowed = approved.mapValues { RestoredRoomAccess.verified(owner, it.value, policy) }
        val rows = ArrayList<HistoryLine>()
        var attachments = 0
        for (line in index.rows) {
            checkActive()
            if (allowed[line.room]?.allows(line) != true) continue
            rows.add(line)
            if (line.attachment != null) attachments++
        }
        if (rows.isEmpty()) return null
        return HistoryIndex(rows, HistoryCount(rows.size, attachments, 0), owner, store)
    }

    override fun toString() = "RestoredChatScope(private)"

    companion object {
        private fun eligible(owner: String, chat: MessengerRoom, policy: MessengerSafetyPolicy, verifying: String?) =
            chat.inboxReadable(owner, verifying) && RestoredRoomAccess.verified(owner, chat, policy, verifying) != null

        fun active(state: MessengerState, store: String?, policy: MessengerSafetyPolicy?,
            blocksCurrent: Boolean): RestoredChatScope? {
            val selected = state.selectedRoomId ?: return null
            return create(state, store, policy, blocksCurrent, selected)
        }

        fun verifiedChats(state: MessengerState, store: String?, policy: MessengerSafetyPolicy?,
            blocksCurrent: Boolean): RestoredChatScope? = create(state, store, policy, blocksCurrent, null)

        private fun create(state: MessengerState, store: String?, policy: MessengerSafetyPolicy?,
            blocksCurrent: Boolean, onlyRoom: String?): RestoredChatScope? {
            val owner = state.userId ?: return null
            if (store.isNullOrBlank() || policy == null || !blocksCurrent ||
                state.recovery != MessengerRecovery.Ready || state.connection != MessengerConnection.Synced) return null
            val rooms = linkedMapOf<String, MessengerRoom>()
            for (room in state.rooms) {
                if (onlyRoom != null && room.id != onlyRoom) continue
                if (eligible(owner, room, policy, state.verification?.userId))
                    rooms[room.id] = room.copy(members = room.members.toList())
            }
            if (rooms.isEmpty()) return null
            return RestoredChatScope(owner, store, onlyRoom, rooms)
                .takeIf { it.current(state, store, policy, blocksCurrent) }
        }
    }
}

// One bounded, in-memory index per explicit unlock. UI and background searches
// share only suppression IDs. No backup item becomes a live Matrix message.
internal class RestoredChatCopies(index: HistoryIndex, val consent: RestoredChatScope) {
    val unlock = index.unlock
    private val linesByRoom = mutableMapOf<String, MutableMap<String, HistoryLine>>()
    private val seen = mutableMapOf<String, MutableSet<String>>()
    private var lastHidden: java.lang.ref.WeakReference<Set<String>>? = null
    private var lastRoom: String? = null

    init {
        require(index.owner == consent.owner && index.storeId == consent.store)
        for (line in index.rows) {
            require(consent.includes(line.room))
            val rows = linesByRoom.getOrPut(line.room) { linkedMapOf() }
            require(rows.put(line.id, line) == null)
        }
    }

    fun find(room: String, event: String) = linesByRoom[room]?.get(event)
    fun lines(room: String): Collection<HistoryLine> = linesByRoom[room]?.values.orEmpty()

    @Synchronized
    fun observe(room: String, live: List<MessengerMessage>, hidden: Set<String>) {
        val rows = linesByRoom[room] ?: return
        val observed = seen.getOrPut(room) { hashSetOf() }
        for (message in live) if (message.id in rows) observed.add(message.id)
        if (lastRoom != room || lastHidden?.get() !== hidden) {
            for (id in hidden) if (id in rows) observed.add(id)
            lastRoom = room
            lastHidden = java.lang.ref.WeakReference(hidden)
        }
    }

    @Synchronized
    fun hasAdditionalCopies(room: String) = lines(room).size > seen[room].orEmpty().size

    @Synchronized
    fun available(line: HistoryLine) = linesByRoom[line.room]?.get(line.id) === line &&
        line.id !in seen[line.room].orEmpty()

    @Synchronized
    fun merge(room: String, rows: RestoredTimelineRows, live: List<MessengerMessage>, hidden: Set<String>) =
        rows.merge(live, seen[room].orEmpty(), hidden)

    override fun toString() = "RestoredChatCopies(private)"
}
