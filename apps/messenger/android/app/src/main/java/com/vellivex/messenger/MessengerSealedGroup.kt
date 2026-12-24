// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONArray

// For existing Matrix groups only. Private rosters already have individually
// authenticated deliveries and must never be turned into Matrix group rooms.
private fun sealedJoins(room: MessengerRoom, owner: String): Map<String, String> {
    require(room.isGroup && !room.selfNotes && room.peerId == null &&
        room.id.length in 2..255 && room.id.startsWith('!') && room.id.all { it.code in 33..126 })
    val peers = room.automaticPeers(owner)
    val members = mutableSetOf<String>()
    val events = mutableSetOf<String>()
    val joined = sortedMapOf<String, String>()
    for (member in room.members) {
        val user = member.userId
        require(members.add(user) && matrixUserId(user) == user &&
            user.substringAfter(':') == owner.substringAfter(':') &&
            (user == owner || member.contactRevision != null))
        if (member.membership == MessengerMembership.Invited) {
            require(member.membershipEvent == null)
            continue
        }
        val event = requireNotNull(member.membershipEvent)
        require(event.length in 2..255 && event.startsWith('$') &&
            event.all { it.code in 33..126 } && events.add(event))
        joined[user] = event
    }
    require(joined.keys == peers + owner)
    return joined
}

internal fun sealedGroupPeers(room: MessengerRoom, owner: String): Set<String> =
    sealedJoins(room, owner).keys - owner

// Only inside an authenticated pair payload. Every participant computes the
// same value irrespective of display labels, sort order, or which member sent
// the message. Leaving and rejoining changes the join event, even for one ID.
internal fun sealedGroupBinding(room: MessengerRoom, owner: String): String {
    val roster = JSONArray().put("com.vellivex.sealed.group.v1").put(room.id)
    for ((user, event) in sealedJoins(room, owner)) roster.put(JSONArray().put(user).put(event))
    return protectedDigest(roster.toString())
}

// Compare the local key revisions as well as the audience. A changed pin,
// permission or timer invalidates a prepared send before the next deposit.
// Read-only members may still check their inbox.
internal fun sealedGroupMatches(expected: MessengerRoom, current: MessengerRoom, owner: String): Boolean =
    expected.id == current.id && expected.members == current.members &&
        expected.canPost == current.canPost && expected.sharedTextMillis == current.sharedTextMillis &&
        expected.sharedTimerUnavailable == current.sharedTimerUnavailable &&
        expected.earlierTimersUnavailable == current.earlierTimersUnavailable &&
        try { sealedJoins(expected, owner) == sealedJoins(current, owner) }
        catch (_: IllegalArgumentException) { false }
