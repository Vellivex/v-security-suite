// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessengerHistoryResumeTest {
    @get:Rule val folder = TemporaryFolder()
    private val account = "@me:example.test"
    private val peer = "@peer:example.test"
    private val room = MessengerRoom("!first:example.test", "Current", peer, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("original"))
    private val other = room.copy(id = "!second:example.test")
    private val session = "session"
    private val lock = "A".repeat(43) + "="
    private val code = newHistoryCode()
    private val active = MessengerState(account, recovery = MessengerRecovery.Ready,
        connection = MessengerConnection.Synced, rooms = listOf(room, other))
    private val policy = MessengerSafetyPolicy(accountBlocks = AccountBlocks(emptySet(), emptySet()))

    @Test fun lockingCancelsPendingSaveAndItsLateCleanupCannotClearANewerSave() {
        val access = ChatArchiveAccess(lock)
        val window = access.window
        val first = kotlinx.coroutines.Job()
        access.startResumeAction(first, forgetting = false)
        access.lock()
        assertNotSame(window, access.window)
        assertTrue(first.isCancelled)
        assertNull(access.saving)
        val next = kotlinx.coroutines.Job()
        access.startResumeAction(next, forgetting = false)
        access.finishResumeAction(first)
        assertSame(next, access.saving)
        access.lock()
        assertTrue(next.isCancelled)
    }

    @Test fun confirmingForgetStopsReopeningAndSurvivesLocking() {
        val access = ChatArchiveAccess(lock)
        val reopening = kotlinx.coroutines.Job()
        access.saved = true
        access.resuming = reopening
        val deletion = kotlinx.coroutines.Job()
        access.startResumeAction(deletion, forgetting = true)
        assertTrue(reopening.isCancelled)
        assertNull(access.resuming)
        access.lock()
        assertTrue(deletion.isActive)
        assertNull(access.saving)
        deletion.complete()
        access.finishResumeAction(deletion)
    }

    private fun file() = File(folder.newFolder(session), "personal-history.vxh").also { write(it) }
    private fun write(file: File, text: String = "Example message") {
        HistoryWriter(file.outputStream(), account, code).use { out ->
            out.append(HistoryLine(room.id, "Earlier", "\$hidden", peer, 100L, "Hidden"), null)
            out.append(HistoryLine(other.id, "Other", "\$other", peer, 110L, "Other chat"), null)
            out.append(HistoryLine(room.id, "Earlier", "\$text", peer, 120L, text), null)
            out.append(HistoryLine(room.id, "Earlier", "\$media", account, 130L, "",
                MessengerAttachment(MessengerAttachmentKind.File, "file.txt", "text/plain", 3L)), byteArrayOf(4, 7, 9))
            out.finish(0)
        }
    }

    private fun grant(file: File, state: MessengerState = active, include: (HistoryLine) -> Boolean = { true }): HistoryResumePlan {
        val selected = policy.hide(room.id, "\$hidden")
        val scope = checkNotNull(RestoredChatScope.verifiedChats(state, session, selected, true))
        val index = checkNotNull(scope.project(readHistoryIndex(file, account, code), selected))
        return HistoryResumePlan.create(file, index, code, scope, state, selected, true, lock, {}, include)
    }

    @Test fun reopeningRetainsOnlyAuthorisedPositionsFromTheExactArchiveAndCurrentLiveMessagesWin() {
        val file = file()
        val plan = grant(file, active.copy(rooms = listOf(room)))
        val saved = HistoryResumePlan.decode(plan.encode())
        assertTrue(saved.sameGrant(plan))
        assertFalse(saved.toString().contains(code))
        assertFalse(saved.toString().contains(account))
        val scope = checkNotNull(saved.scope(active, session, policy, true, lock))
        assertTrue(scope.includes(room.id))
        assertFalse(scope.includes(other.id))
        val recovered = saved.read(file, scope) {}
        assertEquals(listOf("\$text", "\$media"), recovered.rows.map { it.id })
        assertEquals(1, recovered.counts.attachments)
        assertArrayEquals(byteArrayOf(4, 7, 9), readHistoryAttachment(file, account, saved.code, recovered.rows.last()))
        val live = MessengerMessage("\$text", peer, "After editing", 120L, false, MessengerDelivery.Received)
        val timeline = chatTimeline(listOf(live), recovered.rows)
        assertSame(live, (timeline.first() as ChatTimelineItem.Live).message)
        assertEquals("restored:\$media", timeline.last().id)
        assertEquals(2, timeline.size)
    }

    @Test fun missingUnlockChangedSignInUnsyncedBlocksAndStaleContactPinsFailClosed() {
        val plan = grant(file())
        fun permits(state: MessengerState = active, id: String? = session, key: String? = lock,
            sync: Boolean = true, rules: MessengerSafetyPolicy? = policy) =
            plan.scope(state, id, rules, sync, key) != null
        assertTrue(permits())
        assertFalse(permits(key = null))
        assertFalse(permits(key = "B".repeat(43) + "="))
        assertFalse(permits(id = null))
        assertFalse(permits(id = "replacement"))
        assertFalse(permits(active.copy(userId = peer)))
        assertFalse(permits(active.copy(recovery = MessengerRecovery.Checking)))
        assertFalse(permits(active.copy(connection = MessengerConnection.SignedOut)))
        assertFalse(permits(active.copy(verification = MessengerVerification(peer, MessengerVerificationStage.Compare))))
        assertFalse(permits(sync = false))
        assertFalse(permits(rules = null))
        assertFalse(permits(rules = policy.phoneBlock(peer, false, true)))
        assertFalse(permits(active.copy(rooms = listOf(room))))
        assertFalse(permits(active.copy(rooms = listOf(room, room, other))))
        assertTrue(permits(active.copy(rooms = listOf(room.copy(title = "New title", unread = true), other))))
        for (changed in listOf(room.copy(contactKeyRevision = null),
            room.copy(contactKeyRevision = ContactKeyRevision("replacement")), room.copy(earlierTimersUnavailable = true),
            room.copy(contactComparison = ContactComparison.Disagreement), room.copy(peerVerified = false),
            room.copy(automaticContactCheck = true), room.copy(peerId = "@replacement:example.test"),
            room.copy(membership = MessengerMembership.Invited))) {
            assertFalse(permits(active.copy(rooms = listOf(changed, other))))
        }
    }

    @Test fun automaticReopenCannotReinstateHiddenTimedOrLocallySuppressedCopies() {
        val file = file()
        val plan = grant(file) { it.id != "\$other" }
        val scope = checkNotNull(plan.scope(active, session, policy, true, lock))
        val index = plan.read(file, scope) {}
        assertEquals(listOf("\$text", "\$media"), index.rows.map { it.id })
        val restricted = policy.copy(incomingTimers = IncomingTimers().change(room.id, ChatExpiry.Hour, 1L))
        assertEquals(listOf("\$media"), scope.project(index, restricted)?.rows?.map { it.id })
        assertNull(scope.project(index, restricted.hide(room.id, "\$media")))
        assertNull(scope.project(index, policy.clear(room.id, 200L)))
        val normal = MessengerMessage("\$test", peer, "Example", 120L, false, MessengerDelivery.Received)
        assertFalse(normal.copy(waitingForRead = true).eligibleForHistory())
        assertFalse(normal.copy(openWindowMillis = 1L).eligibleForHistory())
        assertFalse(normal.copy(expiresAt = 1_000L).eligibleForHistory())
    }

    @Test fun replacementWithSameCodeCorruptionCancellationAndMalformedRecordsFailClosed() {
        val file = file()
        val plan = grant(file)
        val scope = checkNotNull(plan.scope(active, session, policy, true, lock))
        assertThrows(CancellationException::class.java) { plan.read(file, scope) { throw CancellationException() } }
        val record = plan.encode()
        for (bytes in listOf(record.copyOf(12), record.copyOf(record.size - 1), record + byteArrayOf(1),
            record.clone().also { it[3] = 2 }, ByteArray(524289))) {
            assertThrows(Exception::class.java) { HistoryResumePlan.decode(bytes) }
        }
        write(file)
        assertThrows(Exception::class.java) { plan.read(file, scope) {} }
        val fresh = grant(file)
        file.appendBytes(byteArrayOf(0))
        assertThrows(Exception::class.java) { fresh.read(file, scope) {} }
    }

    @Test fun singleChatGrantOrStaleForegroundProjectionCannotPersist() {
        val file = file()
        val state = active.copy(selectedRoomId = room.id)
        val single = checkNotNull(RestoredChatScope.active(state, session, policy, true))
        val all = checkNotNull(RestoredChatScope.verifiedChats(active, session, policy, true))
        val history = readHistoryIndex(file, account, code)
        fun create(consent: RestoredChatScope) = HistoryResumePlan.create(file, history, code,
            consent, state, policy, true, lock, {}) { true }
        assertThrows(Exception::class.java) { create(single) }
        assertThrows(Exception::class.java) { grant(file) { false } }
        write(file, "Replaced after opening")
        assertThrows(Exception::class.java) { create(all) }
    }

    @Test fun previousGroupHistoryRequiresExactVerifiedMembershipAndJoinEvents() {
        val file = file()
        val self = MessengerGroupMember(account, MessengerMembership.Joined, true, "\$myjoin")
        val member = MessengerGroupMember(peer, MessengerMembership.Joined, true, "\$theirjoin",
            contactRevision = ContactKeyRevision("first"))
        val group = room.copy(isGroup = true, peerId = null, canReadHistory = true, members = listOf(self, member))
        fun state(person: MessengerGroupMember) = active.copy(rooms = listOf(group.copy(members = listOf(self, person))))
        val plan = grant(file, state(member))
        assertNotNull(plan.scope(state(member), session, policy, true, lock))
        assertNull(plan.scope(state(member.copy(membershipEvent = "\$rejoin")), session, policy, true, lock))
        assertNull(plan.scope(state(member.copy(contactRevision = ContactKeyRevision("other"))), session, policy, true, lock))
        assertThrows(Exception::class.java) { grant(file, state(member.copy(contactRevision = null))) }
    }
}
