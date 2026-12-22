package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerHistoryPhoneTest {
    private val owner = "@owner:example.test"
    private val peer = "@peer:example.test"
    private val room = MessengerRoom("!room:example.test", "Chat", peer, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("verified"))
    private val state = MessengerState(owner, connection = MessengerConnection.Offline,
        recovery = MessengerRecovery.Ready, rooms = listOf(room))
    private val policy = MessengerSafetyPolicy(accountBlocks = AccountBlocks(emptySet(), emptySet()))
    private val line = HistoryLine(room.id, "Chat", "\$event", peer, 100, "private")
    private fun verified(snapshot: MessengerState = state, safety: MessengerSafetyPolicy = policy,
        rows: List<HistoryLine> = listOf(line), active: () -> Unit = {}) = HistoryPhoneAccess.verified(
        HistoryIndex(rows, HistoryCount(rows.size, 0, 0), owner, "store"), snapshot, safety, 7, 50, active)

    @Test fun offlineCheckedCopyWorksOnlyForItsLifetimeAndOriginalSession() {
        val grant = verified()
        assertTrue(grant.current(state, "store", policy, 7, 50))
        assertTrue(grant.current(state.copy(connection = MessengerConnection.Synced),
            "store", policy, 7, 49 + HISTORY_GRANT_LIFETIME))
        assertFalse(grant.current(state, "store", policy, 7, 50 + HISTORY_GRANT_LIFETIME))
        assertFalse(grant.current(state, "store", policy, 7, 49))
        assertFalse(grant.current(state, "store", policy, 7, Long.MIN_VALUE))
        assertFalse(grant.current(state, "another", policy, 7, 60))
        assertFalse(grant.current(state, null, policy, 7, 60))
        assertFalse(grant.current(state, "store", policy, 8, 60))
        assertFalse(grant.current(state, "store", policy.copy(), 7, 60))
        assertFalse(grant.current(state, "store", null, 7, 60))
        for (changed in listOf(state.copy(userId = peer), state.copy(connection = MessengerConnection.SignedOut),
            state.copy(recovery = MessengerRecovery.KeyRequired), state.copy(rooms = emptyList()))) {
            assertFalse(grant.current(changed, "store", policy, 7, 60))
            assertThrows(IllegalStateException::class.java) { verified(changed) }
        }
    }

    @Test fun oneIneligibleMessageOrUnavailablePolicyWithholdsWholeFile() {
        for (unsafe in listOf(MessengerSafetyPolicy(), policy.hide(room.id, line.id), policy.clear(room.id, line.time),
            policy.phoneBlock(peer, false, true), policy.copy(accountBlocks = AccountBlocks(setOf(peer), emptySet())),
            policy.copy(incomingTimers = IncomingTimers().change(room.id, ChatExpiry.Hour, 90)))) {
            assertThrows(IllegalStateException::class.java) { verified(safety = unsafe) }
        }
        val once = MessengerAttachment(MessengerAttachmentKind.File, "local", "text/plain", 4, viewOnce = true)
        for (other in listOf(HistoryLine(room.id, "", "\$other", "@third:example.test", 150, "chat"),
            HistoryLine("!other:example.test", "", "\$other", owner, 150, "chat"),
            HistoryLine(room.id, "", "\$once", owner, 150, "chat", once))) {
            assertThrows(IllegalStateException::class.java) { verified(rows = listOf(line, other)) }
        }
        assertThrows(IllegalStateException::class.java) { verified(rows = emptyList()) }
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            verified { throw java.util.concurrent.CancellationException() }
        }
    }

    @Test fun directKeyChangesAndLostTrustBlockEvenAnExistingGrant() {
        val grant = verified()
        for (changed in listOf(room.copy(contactKeyChanged = true), room.copy(encrypted = false),
            room.copy(peerVerified = false), room.copy(membership = MessengerMembership.Invited),
            room.copy(contactComparison = ContactComparison.Disagreement), room.copy(contactKeyRevision = null))) {
            val snapshot = state.copy(rooms = listOf(changed))
            assertFalse(grant.current(snapshot, "store", policy, 7, 60))
            assertThrows(IllegalStateException::class.java) { verified(snapshot) }
        }
        val newKey = state.copy(rooms = listOf(room.copy(contactKeyRevision = ContactKeyRevision("other"))))
        assertFalse(grant.current(newKey, "store", policy, 7, 60))
    }

    @Test fun changedGroupMembershipInvalidatesTheOffer() {
        val members = listOf(owner, peer).map { MessengerGroupMember(it, MessengerMembership.Joined, true, "\$initial") }
        val group = room.copy(isGroup = true, peerId = null, canReadHistory = true, members = members)
        val grant = verified(state.copy(rooms = listOf(group)))
        val rejoined = members.first().copy(membershipEvent = "\$rejoined")
        val changed = group.copy(members = listOf(rejoined, members.last()))
        assertFalse(grant.current(state.copy(rooms = listOf(changed)), "store", policy, 7, 60))
        assertThrows(IllegalStateException::class.java) {
            verified(state.copy(rooms = listOf(group.copy(members = members.take(1)))))
        }
    }
}
