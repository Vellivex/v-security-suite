// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

/** Two consecutive refreshes must agree on the verified join events for the entire fixture. */
internal class RestrictedAnnouncementReadiness(
    private val owner: String, private val group: String, private val audience: Set<String>,
) {
    init { require(audience.size == 3 && owner in audience) }
    private var previous: List<MessengerGroupMember>? = null

    fun observe(state: MessengerState, timerPending: Boolean): Boolean {
        val room = state.selectedRoom
        val joined = room?.members?.sortedBy { it.userId }
        if (state.userId != owner || state.connection != MessengerConnection.Synced || state.busy ||
            state.verification != null || !state.canSend || room == null || room.id != group ||
            !room.isGroup || !room.canReadHistory || room.contactKeyChanged ||
            !room.automaticReady || !room.firstContact || room.sharedTimerUnavailable || timerPending ||
            joined == null || joined.size != audience.size || joined.map { it.userId }.toSet() != audience ||
            joined.any { !it.verified || it.membership != MessengerMembership.Joined ||
                it.membershipEvent?.startsWith('$') != true } ||
            joined.map { it.membershipEvent }.toSet().size != audience.size) {
            previous = null
            return false
        }
        val unchanged = previous == joined
        previous = joined
        return unchanged
    }
}

internal fun MessengerState.readyForReverseCall(self: String, peer: String, room: String): Boolean =
    userId == self && connection == MessengerConnection.Synced && !busy && verification == null &&
        canSend && selectedRoom?.permitsVerifiedDirectCall(room, peer) == true
