package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerQuickReplyTest {
    private val owner = "@me:example.test"
    private val peer = "@alice:example.test"
    private val message = "\$example"
    private val now = 1_800_000_000_000L
    private val direct = MessengerRoom("!test:example.test", "Alice", peer, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("first"))
    private val state = MessengerState(userId = owner, hasSavedSession = true, recovery = MessengerRecovery.Ready,
        connection = MessengerConnection.Synced, rooms = listOf(direct))
    private fun issue(info: MessengerRoom = direct, sender: String = peer, id: String = message, sentAt: Long = now) =
        QuickReplyTarget.from(owner, info, sender, id, sentAt, now)
    private val target = requireNotNull(issue())

    @Test fun conversationPrivacyCanRestrictButNeverElevateThePreviewSetting() {
        for (global in listOf(false, true)) for (locked in listOf(false, true)) {
            assertEquals(global && !locked, ChatAlertDetails.Inherit.allowPreview(global, locked))
            assertFalse(ChatAlertDetails.Hidden.allowPreview(global, locked))
            assertFalse(ChatAlertDetails.Unavailable.allowPreview(global, locked))
        }
    }

    @Test fun hidingOneConversationRevokesOnlyItsOwnOutstandingReply() {
        val tickets = QuickReplyTickets()
        val first = tickets.issue(target, 1_000)
        tickets.invalidateFor(peer, target.room)
        tickets.invalidateFor(owner, "!elsewhere:example.test")
        assertTrue(tickets.current(first))
        tickets.invalidateFor(owner, target.room)
        assertNull(tickets.claim(first.action))
        val second = tickets.issue(target, 1_001)
        assertSame(second, tickets.claim(second.action))
        tickets.invalidateFor(owner, target.room)
        assertFalse(tickets.current(second))
        assertFalse(tickets.finish(second))
    }

    @Test fun onlyKnownDirectRecipientsWithUntimedMessagesAreEligible() {
        for (ineligible in listOf(direct.copy(id = ""), direct.copy(peerId = null), direct.copy(encrypted = false),
            direct.copy(peerVerified = false), direct.copy(canPost = false), direct.copy(contactKeyRevision = null),
            direct.copy(membership = MessengerMembership.Invited), direct.copy(isGroup = true), direct.copy(selfNotes = true),
            direct.copy(contactKeyChanged = true), direct.copy(sharedTimerUnavailable = true), direct.copy(sharedTextMillis = 1L),
            direct.copy(contactComparison = ContactComparison.Changed), direct.copy(contactComparison = ContactComparison.Unavailable),
            direct.copy(contactComparison = ContactComparison.Disagreement), direct.copy(title = "@fake:example.test"),
            direct.copy(title = "Alice\u202e"), direct.copy(title = "Alice\nBob"))) {
            assertNull(issue(ineligible))
            assertFalse(target.matches(ineligible))
        }
        assertNull(issue(sender = owner))
        assertNull(issue(sender = "@other:example.test"))
        assertNull(issue(id = "temporary"))
        assertNull(issue(sentAt = now + 30_001))
        assertNull(issue(sentAt = now - QUICK_REPLY_LIFETIME))
        assertNotNull(issue(sentAt = now - QUICK_REPLY_LIFETIME + 1))
    }

    @Test fun currentIdentityAndAccountAreRecheckedEvenWhenAnotherRoomIsSelected() {
        assertTrue(target.matches(state.copy(selectedRoomId = "!other:example.test")))
        assertTrue(target.matches(state.copy(rooms = listOf(direct.copy(unread = false, pinned = true)))))
        for (other in listOf(direct.copy(id = "!other:example.test"), direct.copy(title = "Alicia"),
            direct.copy(contactKeyRevision = ContactKeyRevision("other")), direct.copy(peerId = "@other:example.test"),
            direct.copy(contactComparison = ContactComparison.Same))) assertFalse(target.matches(state.copy(rooms = listOf(other))))
        for (other in listOf(state.copy(userId = peer), state.copy(hasSavedSession = false),
            state.copy(recovery = MessengerRecovery.Checking), state.copy(connection = MessengerConnection.Offline),
            state.copy(verification = MessengerVerification(peer, MessengerVerificationStage.Incoming)),
            state.copy(rooms = listOf(direct, direct.copy(id = "!other:example.test", title = "ALICE")))))
            assertFalse(target.matches(other))
        assertFalse(target.toString().contains(peer))
        assertFalse(target.toString().contains(message))
    }

    @Test fun unnamedContactsDoNotExposeTheRawAccountInAndroidAndCollisionsAreRejected() {
        val id = "vx_" + "a".repeat(32)
        val sender = "@$id:example.test"
        val room = direct.copy(title = id, peerId = sender)
        val target = requireNotNull(issue(room, sender))
        assertEquals("Verified contact · aaaaaa", target.label)
        assertFalse(target.label.contains(id))
        assertTrue(target.matches(state.copy(rooms = listOf(room))))
        val duplicate = direct.copy(id = "!second:example.test", title = "vx_" + "b".repeat(26) + "aaaaaa")
        assertFalse(target.matches(state.copy(rooms = listOf(room, duplicate))))
        assertFalse(target.matches(state.copy(rooms = listOf(room, duplicate.copy(title = target.label)))))
    }

    @Test fun oneTimeActionsCannotBeRedirectedOrCompleteOverNewerMessages() {
        val tickets = QuickReplyTickets()
        val first = tickets.issue(target, 500)
        assertNull(tickets.claim(null))
        assertNull(tickets.claim("forged"))
        assertSame(first, tickets.claim(first.action))
        assertNull(tickets.claim(first.action))
        val next = tickets.issue(requireNotNull(issue(id = "\$replacement")), 600)
        assertNotEquals(first.action, next.action)
        assertNotEquals(first.resultKey, next.resultKey)
        assertFalse(first.action.contains(message))
        assertFalse(first.resultKey.contains(peer))
        assertFalse(tickets.current(first))
        assertFalse(tickets.finish(first))
        assertNull(tickets.claim(first.action))
        assertSame(next, tickets.claim(next.action))
        assertTrue(tickets.finish(next))
        assertFalse(tickets.finish(next))
        val previous = tickets.issue(target, 700)
        tickets.invalidate()
        assertNull(tickets.claim(previous.action))
        assertFalse(tickets.current(previous))
        assertNull(QuickReplyTickets().claim(previous.action))
    }

    @Test fun bothClockAndMonotonicDeadlinesMustHold() {
        val ticket = QuickReplyTickets().issue(target, 1000)
        assertTrue(ticket.current(now, 1000))
        assertTrue(ticket.current(now + QUICK_REPLY_LIFETIME - 1, 1000 + QUICK_REPLY_LIFETIME - 1))
        assertFalse(ticket.current(now + QUICK_REPLY_LIFETIME, 1000))
        assertFalse(ticket.current(now, 1000 + QUICK_REPLY_LIFETIME))
        assertFalse(ticket.current(now, 999))
        assertFalse(ticket.current(now - 30_001, 1000))
    }

    @Test fun bodiesHaveTheSameUtf8LimitWithoutSilentlyTruncating() {
        assertTrue(validQuickReplyText("OK\nSee you soon 👋"))
        assertTrue(validQuickReplyText("é".repeat(2048)))
        for (text in listOf("", "   \n", "é".repeat(2049), "x".repeat(4097), "\ud800", "bad\u0000control"))
            assertFalse(validQuickReplyText(text))
    }
}
