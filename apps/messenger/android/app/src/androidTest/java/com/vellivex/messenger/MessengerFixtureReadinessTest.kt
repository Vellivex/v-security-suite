// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerFixtureReadinessTest {
    private val owner = "@owner:example.test"
    private val contact = "@peer:example.test"
    private val audience = setOf(owner, contact, "@other:example.test")
    private val members = audience.mapIndexed { index, id ->
        MessengerGroupMember(id, MessengerMembership.Joined, true, "\$join$index")
    }
    private val group = MessengerRoom("!group:example.test", "Test", null, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, isGroup = true, members = members, canReadHistory = true,
        firstContact = true, automaticReady = true)
    private val direct = MessengerRoom("!dm:example.test", "Direct", contact, MessengerMembership.Joined,
        encrypted = true, peerVerified = true)

    private fun view(room: MessengerRoom = group) = MessengerState(userId = owner,
        recovery = MessengerRecovery.Ready, connection = MessengerConnection.Synced,
        rooms = listOf(room), selectedRoomId = room.id)

    private fun writer() = RestrictedAnnouncementReadiness(owner, group.id, audience)

    @Test fun freshJoinOrChangedKeyRequiresTwoMatchingObservations() {
        val gate = writer()
        assertFalse(gate.observe(view(), false))
        assertTrue(gate.observe(view(group.copy(members = members.reversed())), false))
        val rejoined = members.dropLast(1) + members.last().copy(membershipEvent = "\$rejoined")
        assertFalse(gate.observe(view(group.copy(members = rejoined)), false))
        val changed = rejoined.dropLast(1) + rejoined.last().copy(contactRevision = ContactKeyRevision("updated"))
        assertFalse(gate.observe(view(group.copy(members = changed)), false))
        assertTrue(gate.observe(view(group.copy(members = changed)), false))
    }

    @Test fun aSingleUnsafeObservationRestartsTheWait() {
        val gate = writer()
        val first = members.first()
        val badRosters = listOf(members.dropLast(1), members + first,
            members.dropLast(1) + first, members.dropLast(1) + first.copy(userId = "@extra:example.test"),
            members.dropLast(1) + members.last().copy(membershipEvent = first.membershipEvent),
            members.dropLast(1) + members.last().copy(membershipEvent = null),
            members.dropLast(1) + members.last().copy(verified = false),
            members.dropLast(1) + members.last().copy(membership = MessengerMembership.Invited))
        val badViews = badRosters.map { view(group.copy(members = it)) } + listOf(
            view(group.copy(canPost = false)), view(group.copy(contactKeyChanged = true)),
            view(group.copy(automaticReady = false)), view(group.copy(firstContact = false)),
            view(group.copy(sharedTimerUnavailable = true)), view(group.copy(canReadHistory = false)),
            view(group.copy(contactComparison = ContactComparison.Changed)), view(direct),
            view().copy(userId = contact), view().copy(connection = MessengerConnection.Syncing),
            view().copy(busy = true), view().copy(selectedRoomId = null))
        for (bad in badViews) {
            assertFalse(gate.observe(view(), false))
            assertFalse(gate.observe(bad, false))
            assertFalse(gate.observe(bad, false))
        }
        assertFalse(gate.observe(view(), false))
        assertFalse(gate.observe(view(), true))
        assertFalse(gate.observe(view(), false))
        assertTrue(gate.observe(view(), false))
    }

    @Test fun openingARoomAloneDoesNotEnableReverseCalling() {
        fun ready(state: MessengerState) = state.readyForReverseCall(owner, contact, direct.id)
        assertTrue(ready(view(direct)))
        for (room in listOf(group, direct.copy(encrypted = false), direct.copy(peerVerified = false),
            direct.copy(contactKeyChanged = true), direct.copy(peerId = "@other:example.test"),
            direct.copy(contactComparison = ContactComparison.Unavailable),
            direct.copy(membership = MessengerMembership.Invited))) assertFalse(ready(view(room)))
        val state = view(direct)
        for (bad in listOf(state.copy(busy = true), state.copy(userId = contact),
            state.copy(selectedRoomId = null), state.copy(connection = MessengerConnection.Offline),
            state.copy(recovery = MessengerRecovery.KeyRequired),
            state.copy(verification = MessengerVerification(contact, MessengerVerificationStage.Incoming)))) {
            assertFalse(ready(bad))
        }
    }
}
