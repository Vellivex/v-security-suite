package com.vellivex.messenger

import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.matrix.rustcomponents.sdk.IdentityStatusChange
import uniffi.matrix_sdk_crypto.IdentityState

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

    private val enrolled = dm.copy(automaticContactCheck = true)
    private val saved = dm.copy(id = "!b:example.test", peerId = bob, contactComparison = ContactComparison.Same)

    @Test fun monitoringFollowsEnrolledPeersAcrossTheInboxWithoutGrantingTrustOrReadingOtherChats() = runBlocking<Unit> {
        val callbacks = mutableMapOf<String, (Sequence<String>) -> Unit>()
        val retired = mutableListOf<String>()
        val monitor = ContactIdentityMonitor<String> { retired += it }
        var wakeups = 0
        val wake = { if (monitor.schedule()) wakeups++ }
        val rooms = listOf(enrolled, saved, group, enrolled.copy(id = "!later:example.test"))
        monitor.update(account, rooms, emptySet(), 1L, wake) { id, callback ->
            callbacks[id] = callback
            id
        }
        assertEquals(setOf(enrolled.id, saved.id), callbacks.keys)
        assertTrue(monitor.covers(enrolled))
        assertTrue(monitor.covers(saved))
        assertFalse(monitor.covers(enrolled.copy(id = "!different:example.test")))
        assertFalse(monitor.covers(saved.copy(contactKeyRevision = ContactKeyRevision("another"))))
        assertFalse(monitor.covers(group))
        val previous = callbacks.getValue(enrolled.id)
        previous(sequenceOf(account, bob, visitor))
        assertEquals(0, wakeups)
        monitor.update(account, rooms.reversed().map { it.copy(unread = true, title = "Edited") },
            emptySet(), 2L, wake) { _, _ -> error("A label cannot change who was verified") }
        repeat(50) { previous(sequenceOf(alice, alice)) }
        callbacks.getValue(saved.id)(sequenceOf(bob))
        assertEquals(1, wakeups)
        assertTrue(monitor.interrupted(alice))
        assertTrue(monitor.interrupted(bob))
        assertEquals(setOf(alice, bob), monitor.take(emptySet()))
        assertFalse(monitor.interrupted(alice))
        assertTrue(monitor.take(emptySet()).isEmpty())
        monitor.close()
        assertEquals(setOf(enrolled.id, saved.id), retired.toSet())
        assertFalse(monitor.covers(enrolled))
        previous(sequenceOf(alice))
        assertFalse(monitor.schedule())
        assertTrue(monitor.take(emptySet()).isEmpty())
    }

    @Test fun noSubscriptionsForUnverifiedBlockedUnenrolledInvitedOrGroupOnlyAccounts() = runBlocking<Unit> {
        val monitor = ContactIdentityMonitor<String> {}
        val rejected = listOf(dm, group, saved, enrolled.copy(contactKeyRevision = null),
            enrolled.copy(encrypted = false), enrolled.copy(membership = MessengerMembership.Invited),
            enrolled.copy(peerId = account), enrolled.copy(peerId = null), enrolled.copy(selfNotes = true),
            enrolled.copy(isGroup = true), enrolled.copy(peerVerified = false), enrolled.copy(contactKeyChanged = true),
            enrolled.copy(contactComparison = ContactComparison.Changed),
            enrolled.copy(contactComparison = ContactComparison.Disagreement),
            enrolled.copy(contactComparison = ContactComparison.Unavailable))
        monitor.update(account, rejected, setOf(bob), 1L, { error("unexpected signal") }) { _, _ ->
            error("An existing verified pair is required")
        }
        for (room in rejected) {
            assertFalse(state(room).lostVerifiedContact(account, room.id, room.peerId.orEmpty(), setOf(bob)))
        }
        val previous = state(enrolled).copy(selectedRoomId = null)
        assertTrue(previous.lostVerifiedContact(account, dm.id, alice, emptySet()))
        assertFalse(previous.lostVerifiedContact(bob, dm.id, alice, emptySet()))
        assertFalse(previous.lostVerifiedContact(account, saved.id, alice, emptySet()))
        assertFalse(previous.lostVerifiedContact(account, dm.id, bob, emptySet()))
        assertFalse(previous.lostVerifiedContact(account, dm.id, alice, setOf(alice)))
        assertFalse(previous.copy(recovery = MessengerRecovery.Checking).lostVerifiedContact(account, dm.id, alice, emptySet()))
    }

    @Test fun replacementBlockingRecoveryLossAndLogoutInvalidateTheExactCallback() = runBlocking<Unit> {
        val callbacks = mutableListOf<(Sequence<String>) -> Unit>()
        var releases = 0
        val monitor = ContactIdentityMonitor<Int> { releases++ }
        suspend fun refresh(rooms: List<MessengerRoom>, blocked: Set<String> = emptySet()) {
            monitor.update(account, rooms, blocked, 1L, { monitor.schedule() }) { _, callback ->
                callbacks += callback
                callbacks.size
            }
        }
        refresh(listOf(enrolled))
        refresh(listOf(enrolled.copy(contactKeyRevision = ContactKeyRevision("changed"))))
        callbacks.first()(sequenceOf(alice))
        assertFalse(monitor.interrupted(alice))
        callbacks.last()(sequenceOf(alice))
        assertTrue(monitor.interrupted(alice))
        refresh(listOf(enrolled), setOf(alice))
        assertTrue(monitor.take(setOf(alice)).isEmpty())
        refresh(listOf(enrolled))
        refresh(emptyList())
        refresh(listOf(enrolled))
        for (callback in callbacks.dropLast(1)) callback(sequenceOf(alice))
        assertFalse(monitor.interrupted(alice))
        monitor.close()
        monitor.close()
        assertEquals(4, callbacks.size)
        assertEquals(callbacks.size, releases)
        callbacks.last()(sequenceOf(alice))
        assertFalse(monitor.interrupted(alice))
    }

    @Test fun failedOrCancelledAttachmentsCannotQueueWarningsAndSlowRoomsDoNotStarveOthers() = runBlocking<Unit> {
        val rooms = (0..6).map { enrolled.copy(id = "!room$it:example.test", peerId = "@peer$it:example.test") }
        val monitor = ContactIdentityMonitor<String> {}
        lateinit var late: (Sequence<String>) -> Unit
        val calls = mutableListOf<String>()
        suspend fun refresh(now: Long) {
            monitor.update(account, rooms, emptySet(), now, { error("stale callback") }) { id, callback ->
                calls += id
                if (id == rooms.first().id && now < 30_000L) { late = callback; null } else id
            }
        }
        refresh(0L)
        assertEquals(1, calls.size)
        refresh(100L)
        assertEquals(5, calls.size)
        refresh(200L)
        assertEquals(7, calls.size)
        refresh(29_999L)
        assertEquals(7, calls.size)
        refresh(30_000L)
        assertEquals(8, calls.size)
        late(sequenceOf(rooms.first().peerId!!))
        val failed = runCatching {
            monitor.update(account, listOf(enrolled), emptySet(), 31_000L, { error("cancelled") }) { _, callback ->
                late = callback
                throw CancellationException()
            }
        }
        assertTrue(failed.exceptionOrNull() is CancellationException)
        late(sequenceOf(alice))
        assertTrue(monitor.take(emptySet()).isEmpty())
    }


    @Test fun onlyViolationSignalsCanInterruptAnEnrolledContact() {
        val changes = listOf(
            IdentityStatusChange(account, IdentityState.VERIFIED),
            IdentityStatusChange(visitor, IdentityState.PINNED),
            IdentityStatusChange(alice, IdentityState.VERIFICATION_VIOLATION),
            IdentityStatusChange(bob, IdentityState.PIN_VIOLATION),
            IdentityStatusChange(alice, IdentityState.VERIFIED),
        )
        assertEquals(listOf(alice, bob), identityViolations(changes).toList())
    }

    @Test fun immediateBlockWithdrawsTheSubscriptionBeforeTheNextRoomRefresh() = runBlocking<Unit> {
        val monitor = ContactIdentityMonitor<String> {}
        val callbacks = mutableListOf<(Sequence<String>) -> Unit>()
        suspend fun attach() {
            monitor.update(account, listOf(enrolled), emptySet(), 1L, { monitor.schedule() }) { id, callback ->
                callbacks += callback
                id
            }
        }
        attach()
        callbacks[0](sequenceOf(alice))
        monitor.block(setOf(alice), emptySet())
        assertFalse(monitor.interrupted(alice))
        attach()
        callbacks[0](sequenceOf(alice))
        monitor.block(emptySet(), setOf(enrolled.id))
        callbacks[1](sequenceOf(alice))
        assertTrue(monitor.take(emptySet()).isEmpty())
        attach()
        callbacks[2](sequenceOf(alice))
        assertEquals(setOf(alice), monitor.take(emptySet()))
    }

    @Test fun synchronousInitialSignalIsHeldEvenWhenTheKeyRollsBackBeforeTheNextSdkRead() = runBlocking<Unit> {
        val monitor = ContactIdentityMonitor<String> {}
        var reads = 0
        monitor.update(account, listOf(enrolled), emptySet(), 1L, { if (monitor.schedule()) reads++ }) { id, callback ->
            callback(identityViolations(listOf(IdentityStatusChange(alice, IdentityState.PIN_VIOLATION))))
            callback(identityViolations(listOf(IdentityStatusChange(alice, IdentityState.VERIFIED))))
            id
        }
        assertTrue(monitor.interrupted(alice))
        assertEquals(1, reads)
        assertFalse(monitor.schedule())
        assertEquals(setOf(alice), monitor.take(emptySet()))
        assertTrue(monitor.schedule())
        assertTrue(monitor.take(emptySet()).isEmpty())
    }

}
