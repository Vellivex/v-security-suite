package com.vellivex.messenger

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class MessengerContactWarningsTest {
    private val account = "@owner:example.test"
    private val alice = "@alice:example.test"
    private val bob = "@bob:example.test"
    private val visitor = "@visitor:example.test"
    private val dm = MessengerRoom("!direct:example.test", "Alice", alice, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("original"))
    private val roster = listOf(account, alice, bob).map { MessengerGroupMember(it, MessengerMembership.Joined, true) }
    private val group = MessengerRoom("!group:example.test", "Group", null, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, isGroup = true, canReadHistory = true, members = roster)

    private fun state(room: MessengerRoom) = MessengerState(userId = account, recovery = MessengerRecovery.Ready,
        selectedRoomId = room.id, rooms = listOf(room))


    @Test fun aChangedGroupKeyInvalidatesEvenAnOtherwiseIdenticalRoster() {
        val old = group.copy(members = roster.map {
            if (it.userId == alice) it.copy(contactRevision = ContactKeyRevision("first")) else it
        })
        val replacement = old.copy(members = old.members.map {
            if (it.userId == alice) it.copy(contactRevision = ContactKeyRevision("next")) else it
        })
        assertNotEquals(old.members, replacement.members)
        val watch = ContactWarningWatch(account, old)
        assertTrue(watch.enqueue(sequenceOf(alice)))
        assertTrue(watch.take(state(replacement)).isEmpty())
    }

    @Test fun separateCopiesNeverUseAnInvitationGroupDuplicateOrChangedPeer() {
        val other = dm.copy(id = "!next:example.test", title = "Bob", peerId = bob)
        val selected = listOf(dm, other)
        val s = state(dm).copy(connection = MessengerConnection.Synced, selectedRoomId = null, rooms = selected)
        assertTrue(s.privateListReady(account, selected))
        assertFalse(s.privateListReady(account, listOf(dm)))
        assertFalse(s.privateListReady(account, listOf(dm, dm)))
        assertFalse(s.privateListReady(bob, selected))
        assertFalse(s.copy(connection = MessengerConnection.Offline).privateListReady(account, selected))
        assertFalse(s.copy(selectedRoomId = other.id).privateListReady(account, selected))
        for (changed in listOf(group, other.copy(peerId = alice), other.copy(peerId = account),
            other.copy(archived = true), other.copy(encrypted = false), other.copy(peerVerified = false),
            other.copy(contactKeyRevision = null), other.copy(contactKeyRevision = ContactKeyRevision("new")),
            other.copy(canPost = false), other.copy(title = "Different"), other.copy(selfNotes = true),
            other.copy(contactComparison = ContactComparison.Disagreement), other.copy(contactKeyChanged = true),
            other.copy(membership = MessengerMembership.Invited))) {
            assertFalse(s.copy(rooms = listOf(dm, changed)).privateListReady(account, selected))
        }
        assertTrue(privateCopyTextAllowed("a".repeat(4096)))
        assertFalse(privateCopyTextAllowed("é".repeat(2049)))
        assertFalse(privateCopyTextAllowed("\u0000"))
        assertFalse(privateCopyTextAllowed("   "))
    }

    @Test fun privateListIncludesSenderInTheHundredPersonLimit() {
        val peers = (1..100).map { dm.copy(id = "!r$it:example.test", peerId = "@p$it:example.test") }
        val s = state(dm).copy(connection = MessengerConnection.Synced, selectedRoomId = null, rooms = peers)
        assertTrue(s.privateListReady(account, peers.dropLast(1)))
        assertFalse(s.privateListReady(account, peers))
    }

    @Test fun warningsAreBoundedToTheCurrentJoinedMembersAndCoalesced() {
        val source = group.copy(members = roster + MessengerGroupMember(visitor, MessengerMembership.Invited, true))
        val watch = ContactWarningWatch(account, source)
        assertTrue(watch.active)
        assertFalse(watch.enqueue(sequenceOf(account, visitor, "@other:example.test")))
        assertTrue(watch.enqueue(sequenceOf(alice, alice)))
        assertFalse(watch.enqueue(sequenceOf(bob, visitor)))
        assertEquals(setOf(alice, bob), watch.take(state(source.copy(unread = true))))
        assertTrue(watch.take(state(source)).isEmpty())
        assertTrue(watch.enqueue(sequenceOf(bob)))
        assertEquals(setOf(bob), watch.take(state(source)))
    }

    @Test fun anOldCallbackCannotFlagAnotherLoginChatRosterOrKey() {
        for (wrong in listOf(state(dm).copy(userId = bob), state(dm).copy(selectedRoomId = null),
            state(dm).copy(recovery = MessengerRecovery.Checking), state(group),
            state(dm.copy(peerId = bob)), state(dm.copy(contactKeyRevision = ContactKeyRevision("different"))),
            state(dm.copy(contactComparison = ContactComparison.Unavailable)))) {
            val watch = ContactWarningWatch(account, dm)
            assertTrue(watch.enqueue(sequenceOf(alice)))
            assertTrue(watch.take(wrong).isEmpty())
            assertTrue(watch.take(state(dm)).isEmpty())
        }
        val watch = ContactWarningWatch(account, group)
        assertTrue(watch.enqueue(sequenceOf(alice)))
        assertTrue(watch.take(state(group.copy(members = roster.dropLast(1)))).isEmpty())
    }

    @Test fun untrustedOrIncompleteTimelinesDoNotAttach() {
        for (room in listOf(dm.copy(contactKeyRevision = null), dm.copy(selfNotes = true), dm.copy(peerId = account),
            dm.copy(encrypted = false), dm.copy(contactKeyChanged = true), dm.copy(peerVerified = false),
            dm.copy(contactComparison = ContactComparison.Changed), dm.copy(membership = MessengerMembership.Invited),
            group.copy(canReadHistory = false), group.copy(members = roster.drop(1)),
            group.copy(members = roster + roster.first()), group.copy(members = roster.map { it.copy(verified = false) }))) {
            val watch = ContactWarningWatch(account, room)
            assertFalse(watch.active)
            assertFalse(watch.enqueue(sequenceOf(account, alice, bob)))
        }
    }

    @Test fun aBriefViolationSurvivesAKeyReturningAndARestartWithoutEnrollingAnyGroupOnlyMember() {
        fun key(n: Int) = Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + n).toByte() })
        val expected = MessengerContactCode.from(account, key(1), alice, key(2))
        val separate = MessengerContactCode.from(account, key(1), bob, key(3))
        val local = ComparedContactCodes().observeVerified(alice, expected, true, null)
        val manual = ComparedContactCodes().remember(alice, expected, expected)
        val watch = ContactWarningWatch(account, dm)
        assertTrue(watch.enqueue(sequenceOf(alice)))
        val changed = watch.take(state(dm))
        assertEquals(setOf(alice), changed)
        for (initial in listOf(local, manual)) {
            val saved = initial.remember(bob, separate, separate).flag(bob, ContactComparison.Disagreement)
            val flagged = saved.flagAll(changed + setOf(bob, visitor), ContactComparison.Changed)
            val reopened = ComparedContactCodes.decode(flagged.encode())
            assertFalse(visitor in reopened)
            assertSame(reopened, reopened.flagAll(changed, ContactComparison.Changed))
            assertEquals(ContactComparison.Disagreement, reopened.compare(bob, separate))
            assertEquals(ContactComparison.Changed, reopened.compare(alice, expected))
            assertFalse(reopened.permitsDirectoryRefresh(alice))
            assertSame(reopened, reopened.observeVerified(alice, expected, true, null))
            assertEquals(ContactComparison.Same, reopened.remember(alice, expected, expected).compare(alice, expected))
        }
    }
}
