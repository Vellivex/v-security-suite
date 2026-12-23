package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerRestoredChatTargetTest {
    private val owner = "@owner:example.test"
    private val peer = "@peer:example.test"
    private val room = MessengerRoom("!first:example.test", "Verified name", peer,
        MessengerMembership.Joined, encrypted = true, peerVerified = true,
        contactKeyRevision = ContactKeyRevision("current"))
    private val other = room.copy(id = "!second:example.test")
    private val line = HistoryLine(room.id, "Old title", "\$event", peer, 100, "Budget ||hidden-token||")
    private val file = HistoryLine(room.id, "Old title", "\$file", peer, 200, "Report",
        MessengerAttachment(MessengerAttachmentKind.File, "report.pdf", "application/pdf", 3))
    private val foreign = HistoryLine(other.id, "Old title", line.id, peer, 110, "Budget")
    private val history = HistoryIndex(listOf(line, foreign, file), HistoryCount(3, 1, 0), owner, "store")
    private val state = MessengerState(owner, connection = MessengerConnection.Synced,
        recovery = MessengerRecovery.Ready, rooms = listOf(room, other))
    private val policy = MessengerSafetyPolicy(accountBlocks = AccountBlocks(emptySet(), emptySet()))
    private fun target(row: HistoryLine = line) =
        checkNotNull(RestoredChatTarget.from(history, row, state, "store", policy, true))

    @Test fun perChatSearchUsesCurrentTitlesRoomIdsAndVisibleTextOnly() {
        val names = state.rooms.associate { it.id to it.title }
        fun find(query: String, media: Boolean = false, id: String? = room.id) =
            historyBrowserResult(history.rows, query, media, id, names) { true }
                .also { assertEquals(HistoryAvailability(3, 1), it.available) }.matches
        assertEquals(listOf(file, line), find("VERIFIED NAME"))
        assertTrue(find("Old title").isEmpty())
        assertTrue(find("hidden-token").isEmpty())
        assertEquals(listOf(file), find("report.PDF", media = true))
        assertEquals(listOf(line), find("budget"))
        assertEquals(listOf(foreign, line), find("budget", id = null))
        assertEquals(listOf(foreign), find("budget", id = other.id))
        val limited = historyBrowserResult(history.rows, "Verified", true, room.id, names) { it === line }
        assertEquals(HistoryAvailability(1, 0), limited.available)
        assertTrue(limited.matches.isEmpty())
    }

    @Test fun onlyTheExactUnlockedReadOnlyResultCanBeFocused() {
        val target = target()
        val live = MessengerMessage("\$current", peer, "Live", 50, false, MessengerDelivery.Received)
        val rows = history.chatRows(owner, "store", room, policy)
        val timeline = chatTimeline(listOf(live), rows)
        assertEquals(1, target.match(history, timeline))
        assertEquals(2, target(file).match(history, timeline))
        assertEquals(-1, target.match(history, chatTimeline(emptyList(), listOf(foreign))))
        assertEquals(-1, target.match(history, chatTimeline(emptyList(), rows, setOf(line.id))))
        assertEquals(-1, target.match(history, chatTimeline(listOf(live.copy(id = line.id)), rows)))
        assertEquals(-1, target.match(history, timeline + ChatTimelineItem.Restored(line)))
        assertEquals(-1, target.match(HistoryIndex(history.rows, history.counts, owner, "store"), timeline))
        val duplicate = HistoryLine(line.room, line.title, line.id, peer, line.time, line.body)
        assertNull(RestoredChatTarget.from(history, duplicate, state, "store", policy, true))
        assertEquals(-1, target.match(history, chatTimeline(emptyList(), listOf(duplicate))))
        assertFalse(target.toString().contains(peer))
        assertFalse(target.toString().contains(line.body))
    }

    @Test fun openingAndFocusRequireTheSameTrustedAccountStoreAndChat() {
        val target = target()
        fun current(now: MessengerState = state, store: String? = "store",
            safety: MessengerSafetyPolicy? = policy, ready: Boolean = true) = target.current(now, store, safety, ready)
        assertTrue(current())
        assertTrue(current(state.copy(selectedRoomId = room.id)))
        assertFalse(current(state.copy(selectedRoomId = other.id)))
        assertFalse(current(state.copy(userId = peer)))
        assertFalse(current(state.copy(recovery = MessengerRecovery.Checking)))
        assertFalse(current(state.copy(connection = MessengerConnection.Offline)))
        assertFalse(current(state.copy(rooms = listOf(room, room))))
        assertFalse(current(state.copy(rooms = listOf(other))))
        assertFalse(current(store = "new"))
        assertFalse(current(store = null))
        assertFalse(current(safety = null))
        assertFalse(current(ready = false))
        for (changed in listOf(room.copy(peerVerified = false), room.copy(encrypted = false),
            room.copy(peerId = "@replacement:example.test"), room.copy(contactKeyChanged = true),
            room.copy(contactKeyRevision = null), room.copy(contactKeyRevision = ContactKeyRevision("new")),
            room.copy(membership = MessengerMembership.Invited), room.copy(contactComparison = ContactComparison.Changed),
            room.copy(contactComparison = ContactComparison.Unavailable))) {
            assertFalse(current(state.copy(rooms = listOf(changed))))
            assertFalse(target.current(state, "store", policy, true, changed))
        }
        for (safety in listOf(policy.hide(room.id, line.id), policy.clear(room.id, line.time),
            policy.phoneBlock(room.id, true, true), policy.phoneBlock(peer, false, true),
            policy.copy(accountBlocks = AccountBlocks(setOf(peer), emptySet())),
            policy.copy(incomingTimers = IncomingTimers().change(room.id, ChatExpiry.Hour, 1)))) {
            assertFalse(current(safety = safety))
            assertNull(RestoredChatTarget.from(history, line, state, "store", safety, true))
        }
    }

    @Test fun verificationAndMediaRulesRestrictSearchJumpAndTransferTogether() {
        val grant = HistoryPhoneAccess.verified(history, state, policy, 7, 1) {}
        val pendingTimer = room.copy(sharedTimerUnavailable = true)
        val pending = state.copy(rooms = state.rooms.map { if (it.id == room.id) pendingTimer else it })
        assertFalse(grant.current(pending, "store", policy, 7, 10))
        assertFalse(target().current(pending, "store", policy, true))
        assertTrue(history.chatRows(owner, "store", pendingTimer, policy).isEmpty())
        assertThrows(IllegalStateException::class.java) {
            HistoryPhoneAccess.verified(history, pending, policy, 7, 1) {}
        }
        for (who in listOf(owner, peer)) {
            val verifying = state.copy(verification = MessengerVerification(who, MessengerVerificationStage.Compare))
            assertFalse(target().current(verifying, "store", policy, true))
            assertTrue(history.chatRows(owner, "store", room, policy, who).isEmpty())
            assertFalse(grant.current(verifying, "store", policy, 7, 10))
            assertThrows(IllegalStateException::class.java) {
                HistoryPhoneAccess.verified(history, verifying, policy, 7, 1) {}
            }
        }
        val restricted = policy.copy(incomingTimers = IncomingTimers().changeMedia(room.id, ChatExpiry.Hour, 1))
        assertTrue(target().current(state, "store", restricted, true))
        assertFalse(target(file).current(state, "store", restricted, true))
        assertNull(RestoredChatTarget.from(history, file, state, "store", restricted, true))
        assertEquals(listOf(line), history.chatRows(owner, "store", room, restricted))
        assertThrows(IllegalStateException::class.java) {
            HistoryPhoneAccess.verified(history, state, restricted, 7, 1) {}
        }
        val outgoing = HistoryLine(room.id, "Old title", "\$own", owner, 150, "Copy", file.attachment)
        val access = checkNotNull(RestoredRoomAccess.verified(owner, room, restricted))
        assertTrue(access.allows(outgoing))
        assertFalse(access.allows(file))
    }

    @Test fun groupRosterChangesCancelRoutingEvenWhenSenderAndTitleStayTheSame() {
        val members = listOf(owner, peer).map { MessengerGroupMember(it, MessengerMembership.Joined, true, "\$event") }
        val group = room.copy(isGroup = true, peerId = null, canReadHistory = true, members = members)
        val original = state.copy(rooms = listOf(group))
        val target = checkNotNull(RestoredChatTarget.from(history, line, original, "store", policy, true))
        val changed = group.copy(members = members.map { it.copy(membershipEvent = "\$rejoined") })
        assertFalse(target.current(original.copy(rooms = listOf(changed)), "store", policy, true))
        assertFalse(target.current(original.copy(verification =
            MessengerVerification(peer, MessengerVerificationStage.Waiting)), "store", policy, true))
    }
}
