package com.vellivex.messenger

/** Authorises a short read of one already authenticated encrypted file. No
 * backup code, plaintext messages, file names or attachment bytes are kept. */
internal class HistoryPhoneAccess private constructor(
    private val owner: String,
    private val store: String,
    private val policy: MessengerSafetyPolicy,
    private val rooms: Map<String, MessengerRoom>,
    private val erasure: Long,
    private val created: Long,
) {
    fun current(state: MessengerState, currentStore: String?, currentPolicy: MessengerSafetyPolicy?,
        revision: Long, now: Long): Boolean {
        if (now < created || now - created >= HISTORY_GRANT_LIFETIME || erasure != revision ||
            store != currentStore || policy !== currentPolicy || state.userId != owner ||
            state.recovery != MessengerRecovery.Ready || state.connection == MessengerConnection.SignedOut) return false
        val byId = state.rooms.associateBy { it.id }
        return rooms.all { (id, room) ->
            val current = byId[id] ?: return@all false
            !current.sharedTimerUnavailable && current.canArchiveHistory() && current.historyTrustCurrent(owner, state.verification?.userId) &&
                current.peerId == room.peerId && current.contactKeyRevision == room.contactKeyRevision &&
                current.isGroup == room.isGroup && current.selfNotes == room.selfNotes && current.members == room.members
        }
    }

    companion object {
        fun verified(index: HistoryIndex, state: MessengerState, policy: MessengerSafetyPolicy,
            revision: Long, created: Long, active: () -> Unit): HistoryPhoneAccess {
            val owner = index.owner
            val store = checkNotNull(index.storeId)
            check(created >= 0L && state.userId == owner && state.recovery == MessengerRecovery.Ready &&
                state.connection != MessengerConnection.SignedOut &&
                policy.accountBlocks != null && index.rows.isNotEmpty())
            val ids = index.rows.mapTo(hashSetOf()) { it.room }
            val rooms = state.rooms.filter { it.id in ids }.associateBy { it.id }
            val allowed = rooms.mapValues { (_, room) ->
                check(!room.contactComparison.requiresCheck)
                if (!room.selfNotes && !room.isGroup) checkNotNull(room.contactKeyRevision)
                checkNotNull(RestoredRoomAccess.verified(owner, room, policy, state.verification?.userId))
            }
            for (line in index.rows) {
                active()
                check(allowed[line.room]?.allows(line) == true)
            }
            return HistoryPhoneAccess(owner, store, policy, rooms, revision, created)
        }
    }
}

internal const val HISTORY_GRANT_LIFETIME = 10 * 60_000L
