// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.matrix.rustcomponents.sdk.RoomStateEvent
import uniffi.ruma_events.StateEventType

class MessengerSealedGroupTest {
    private val owner = "@one:local.test"
    private val other = "@two:local.test"
    private val third = "@three:local.test"
    private val waiting = "@waiting:local.test"
    private val joined = MessengerMembership.Joined
    private fun seat(user: String, join: String?) = MessengerGroupMember(user,
        if (join == null) MessengerMembership.Invited else joined, true, join,
        contactRevision = if (user == owner) null else ContactKeyRevision("verified-" + user))
    private val roster = listOf(seat(owner, "\$one"), seat(other, "\$two"), seat(third, "\$three"), seat(waiting, null))
    private val room = MessengerRoom("!group:local.test", "Group", null, joined, true, true,
        isGroup = true, members = roster, canReadHistory = true)
    private fun event(seat: MessengerGroupMember): RoomStateEvent {
        val invited = seat.membership == MessengerMembership.Invited
        return RoomStateEvent(StateEventType.RoomMember, seat.userId, if (invited) owner else seat.userId,
            JSONObject().put("membership", if (invited) "invite" else "join").toString(),
            seat.membershipEvent ?: "\$invite", 10uL)
    }

    @Test fun allParticipantsAgreeOnTheExactJoinedAudience() {
        val binding = sealedGroupBinding(room, owner)
        assertEquals(setOf(other, third), sealedGroupPeers(room, owner))
        val received = room.copy(members = roster.reversed().map {
            it.copy(contactRevision = if (it.userId == other) null else ContactKeyRevision("verified-" + it.userId),
                label = "Other phone")
        }, canPost = false)
        assertEquals(setOf(owner, third), sealedGroupPeers(received, other))
        assertEquals(binding, sealedGroupBinding(received, other))
        assertEquals(binding, sealedGroupBinding(room.copy(members = roster.dropLast(1)), owner))
        assertNotEquals(binding, sealedGroupBinding(room.copy(id = "!else:local.test"), owner))
        assertNotEquals(binding, sealedGroupBinding(room.copy(members = roster.dropLast(1) +
            seat(waiting, "\$accepted")), owner))
        assertNotEquals(binding, sealedGroupBinding(room.copy(members = roster.map {
            if (it.userId == other) it.copy(membershipEvent = "\$again") else it
        }), owner))
    }

    @Test fun everyJoinedMemberExceptThisDeviceGetsACopyAtTheRosterLimit() {
        val full = room.copy(members = roster.take(1) + (1..99).map { seat("@person$it:local.test", "\$joined$it") })
        assertEquals(full.members.drop(1).map { it.userId }.toSet(), sealedGroupPeers(full, owner))
        assertThrows(IllegalArgumentException::class.java) {
            sealedGroupPeers(full.copy(members = full.members + roster.last()), owner)
        }
    }

    @Test fun malformedOrIncompleteRostersNeverProduceASmallerAudience() {
        val invalid = listOf(
            room.copy(id = "!"), room.copy(encrypted = false), room.copy(peerVerified = false),
            room.copy(selfNotes = true), room.copy(isGroup = false), room.copy(peerId = other),
            room.copy(membership = MessengerMembership.Invited), room.copy(canReadHistory = false),
            room.copy(contactKeyChanged = true), room.copy(contactComparison = ContactComparison.Disagreement),
            room.copy(members = roster.drop(1)), room.copy(members = roster + roster.first()),
            room.copy(members = roster + seat(other, null)), room.copy(members = roster + seat("@x:else.test", "\$x")),
            room.copy(members = roster + seat("@extra:local.test", "\$two")),
            room.copy(members = roster + seat("@extra:local.test", "\$space id")),
            room.copy(members = roster.dropLast(1) + roster.last().copy(verified = false)),
            room.copy(members = roster.dropLast(1) + roster.last().copy(membershipEvent = "\$joined")),
            room.copy(members = roster.map { if (it.userId == other) it.copy(contactRevision = null) else it }),
        )
        for (bad in invalid) {
            assertThrows(IllegalArgumentException::class.java) { sealedGroupBinding(bad, owner) }
            assertFalse(sealedGroupMatches(bad, bad, owner))
            assertFalse(sealedGroupMatches(room, bad, owner))
        }
    }

    @Test fun anUnchangedMembershipEventDoesNotOverrideAChangedKeyPermissionOrTimer() {
        assertTrue(sealedGroupMatches(room, room.copy(firstContact = true), owner))
        assertTrue(sealedGroupMatches(room.copy(canPost = false), room.copy(canPost = false), owner))
        for (changed in listOf(
            room.copy(members = roster.map { if (it.userId == other) it.copy(contactRevision = ContactKeyRevision("new")) else it }),
            room.copy(members = roster.dropLast(1)), room.copy(canPost = false),
            room.copy(sharedTextMillis = 30_000L), room.copy(sharedTimerUnavailable = true),
            room.copy(earlierTimersUnavailable = true)
        )) assertFalse(sealedGroupMatches(room, changed, owner))
    }

    @Test fun incomingPacketsRequireCurrentRoomPostingRightsAndTheExactJoinEvents() {
        val events = roster.map(::event)
        assertEquals(setOf(other), sealedGroupSenders(room, owner, events) { it != third })
        assertEquals(setOf(third), sealedGroupSenders(room.copy(canPost = false), owner, events) { it == third })
        assertThrows(IllegalStateException::class.java) { sealedGroupSenders(room, owner, events) { false } }
        for (changed in listOf(events.dropLast(1), events + event(seat("@new:local.test", "\$extra")),
            events.dropLast(1) + event(seat(waiting, "\$accepted")),
            events.map { if (it.stateKey == other) it.copy(eventId = "\$rejoin") else it },
            events.map { if (it.stateKey == other) it.copy(sender = third) else it })) {
            assertThrows(IllegalStateException::class.java) { sealedGroupSenders(room, owner, changed) { true } }
        }
    }
}
