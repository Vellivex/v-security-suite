// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.matrix.rustcomponents.sdk.JoinRule
import org.matrix.rustcomponents.sdk.Membership
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.RoomHistoryVisibility
import org.matrix.rustcomponents.sdk.RoomStateEvent
import uniffi.matrix_sdk_base.EncryptionState
import uniffi.ruma_events.MessageLikeEventType
import uniffi.ruma_events.StateEventType

internal fun sealedGroupSenders(info: MessengerRoom, owner: String, events: List<RoomStateEvent>,
    mayPost: (String) -> Boolean): Set<String> {
    val peers = sealedGroupPeers(info, owner)
    val joined = checkNotNull(checkedGroupProfileJoins(info.members, events))
    check(joined.keys == peers + owner && info.members.all { joined[it.userId] == it.membershipEvent })
    check(mayPost(owner) == info.canPost)
    return peers.filterTo(linkedSetOf(), mayPost)
}

// A sealed deposit does not go through the Matrix room's posting check.
// Require the same permission from the SDK and a complete fresh membership
// snapshot before accepting a packet, including for admin-only groups.
internal suspend fun Room.sealedSenders(info: MessengerRoom, owner: String): Set<String> {
    check(id() == info.id && latestEncryptionState() == EncryptionState.ENCRYPTED)
    val events = stateEvents(StateEventType.RoomMember)
    val live = roomInfo()
    try {
        check(live.id == info.id && live.membership == Membership.JOINED &&
            live.encryptionState == EncryptionState.ENCRYPTED && live.joinRule == JoinRule.Invite &&
            live.historyVisibility == RoomHistoryVisibility.Joined && !live.isDirect && !live.isDm &&
            !live.isSpace && live.isPublic != true && live.activeServiceMembersCount == 0uL &&
            info.members.isCompleteGroupRoster(owner, live.activeMembersCount, live.joinedMembersCount,
                live.invitedMembersCount))
        val power = checkNotNull(live.powerLevels)
        return sealedGroupSenders(info, owner, events) { user ->
            power.canUserSendMessage(user, MessageLikeEventType.RoomEncrypted)
        }
    } finally { live.destroy() }
}
