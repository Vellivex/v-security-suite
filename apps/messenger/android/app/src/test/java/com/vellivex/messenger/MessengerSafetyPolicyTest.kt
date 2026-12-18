package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerSafetyPolicyTest {
    private val owner = "@owner:example.test"
    private val peer = "@peer:example.test"
    private val dm = MessengerRoom("!dm:example.test", "Peer", peer, MessengerMembership.Joined, true, true)
    private val group = dm.copy(id = "!group:example.test", isGroup = true, peerId = null, canReadHistory = true,
        canInvite = true, hasConferenceCall = true, canPublishConferenceMembership = true,
        members = listOf(owner, peer).map { MessengerGroupMember(it, MessengerMembership.Joined, true) })

    @Test fun blockedMemberCannotBeSilentlyDroppedFromVerifiedGroupRoster() {
        val policy = MessengerSafetyPolicy(phoneUsers = setOf(peer))
        assertNull(policy.visibleRoom(dm))
        assertNull(policy.visibleRoom(dm.copy(membership = MessengerMembership.Invited)))
        assertNull(policy.visibleRoom(group.copy(membership = MessengerMembership.Invited)))
        val paused = requireNotNull(policy.visibleRoom(group))
        assertEquals(group.members, paused.members)
        assertFalse(paused.canReadHistory || paused.peerVerified || paused.canInvite || paused.hasConferenceCall ||
            paused.canPublishConferenceMembership)
        assertFalse(MessengerState(owner, recovery = MessengerRecovery.Ready, connection = MessengerConnection.Synced,
            rooms = listOf(paused), selectedRoomId = paused.id).canSend)
        assertEquals(group, policy.copy(phoneUsers = emptySet()).visibleRoom(group))
    }

    @Test fun removingOneBlockNeverReactivatesAPausedGroupFromAnOldSnapshot() {
        val local = MessengerSafetyPolicy(phoneUsers = setOf(peer))
        val blocked = local.copy(accountBlocks = AccountBlocks(setOf(peer), emptySet()))
        val paused = checkNotNull(blocked.visibleRoom(group))
        val accountOnly = blocked.phoneBlock(peer, false, false)
        assertFalse(checkNotNull(accountOnly.visibleRoom(group)).canReadHistory)
        val unblocked = MessengerSafetyPolicy()
        val stillMasked = checkNotNull(unblocked.visibleRoom(paused))
        assertEquals(group.id, stillMasked.id)
        assertFalse(stillMasked.canReadHistory || stillMasked.peerVerified)
        assertEquals(group, unblocked.visibleRoom(group))
        assertNull(local.visibleRoom(dm))
        assertNull(local.phoneBlock(group.id, true, true).visibleRoom(paused))
    }

    @Test fun hiddenGroupDetailsCannotBeSearchedOrUsedForCallAdmission() {
        val ids = listOf(owner, peer, "@third:example.test").sorted()
        val roster = ids.mapIndexed { index, id ->
            MessengerGroupMember(id, MessengerMembership.Joined, true, "\$join$index", "Label $index")
        }
        val binding = MessengerGroupCallBinding(group.id, "epoch", roster.map {
            MessengerGroupCallMember(it.userId, checkNotNull(it.membershipEvent))
        })
        val named = group.copy(title = "Family picnic", members = roster)
        val local = MessengerSafetyPolicy()
        assertTrue(binding.matches(named))
        assertEquals(named, local.visibleRoom(named))
        val unverified = roster.map { if (it.userId == peer) it.copy(verified = false) else it }
        val hidden = listOf(
            local.visibleRoom(named.copy(members = unverified)),
            local.phoneBlock(peer, false, true).visibleRoom(named),
            local.copy(accountBlocks = AccountBlocks(setOf(peer), emptySet())).visibleRoom(named),
        )
        for (item in hidden) {
            val paused = checkNotNull(item)
            assertEquals(PRIVATE_GROUP_NAME, paused.title)
            assertEquals(ids, paused.members.map { it.userId })
            assertEquals(roster.map { it.membershipEvent }, paused.members.map { it.membershipEvent })
            assertTrue(paused.members.all { it.label == null })
            assertTrue(visibleInboxRooms(listOf(paused), InboxView.Groups, emptySet(), "picnic").isEmpty())
            assertFalse(binding.matches(paused))
            assertFalse(paused.canUseConference())
            assertFalse(paused.permitsCallLink())
        }
        val waiting = roster.map { if (it.userId == peer) it.copy(membership = MessengerMembership.Invited) else it }
        val mixed = checkNotNull(local.visibleRoom(named.copy(members = waiting)))
        assertNull(mixed.members.single { it.userId == peer }.label)
        assertNotNull(mixed.members.single { it.userId == owner }.label)
    }

    @Test fun blockingAGroupDoesNotBlockDirectContact() {
        val policy = MessengerSafetyPolicy(phoneGroups = setOf(group.id))
        assertNull(policy.visibleRoom(group))
        assertFalse(policy.allows(group.id, peer, "id", 10L))
        assertEquals(dm, policy.visibleRoom(dm))
    }

    @Test fun olderHistoryRemainsHiddenAfterPagingRestartAndClockReversal() {
        val policy = MessengerSafetyPolicy().hide(dm.id, "later").clear(dm.id, 102).clear(dm.id, 75)
        val reload = MessengerSafetyPolicy.decode(policy.encode())
        assertEquals(policy, reload)
        assertFalse(reload.allows(dm.id, peer, "earlier", 10))
        assertFalse(reload.allows(dm.id, owner, "same-time", 102))
        assertFalse(reload.allows(dm.id, owner, "later", 110))
        assertTrue(reload.allows(dm.id, peer, "new", 103))
        assertTrue(reload.allows(group.id, peer, "later", 20))
    }

    @Test fun linkedDeletionIsOneExactMarkerInAnOwnerOnlyNotice() {
        val notes = dm.copy(id = "!personal:example.test", peerId = null, selfNotes = true, canReadHistory = true)
        val request = LinkedDeletion(dm.id, "\$event")
        val notice = request.notice(owner, notes)
        assertEquals(request, LinkedDeletion.read(notice, owner, owner, notes))
        assertEquals(3, notice.length())
        assertEquals("m.notice", notice.opt("msgtype"))
        assertFalse(notice.toString().contains(peer))
        assertFalse(request.toString().contains(request.event))
        val original = MessengerSafetyPolicy().phoneBlock(peer, false, true).clear(group.id, 100L).hide(dm.id, "\$local")
        val batch = setOf(request, LinkedDeletion(group.id, "\$different"), LinkedDeletion(dm.id, "\$second"))
        val applied = original.withLinkedDeletions(batch)
        assertSame(applied, applied.withLinkedDeletions(batch))
        assertEquals(applied, MessengerSafetyPolicy.decode(applied.encode()))
        assertTrue(applied.deleted(dm.id, "\$local", 101L))
        assertTrue(applied.deleted(dm.id, "\$second", 101L))
        assertTrue(applied.deleted(group.id, "\$different", 101L))
        assertEquals(original.blocked, applied.blocked)
        assertEquals(original.clearedThrough, applied.clearedThrough)
        assertTrue(applied.deleted(dm.id, request.event, 101L))
        assertFalse(applied.deleted(group.id, request.event, 101L))
        assertFalse(applied.deleted(dm.id, "\$earlier", 99L))
        assertFalse(applied.deleted(dm.id, "\$later", 102L))
    }

    @Test fun linkedDeletionRejectsForeignNotesWrongAccountsAndMalformedRequests() {
        val notes = dm.copy(id = "!personal:example.test", peerId = null, selfNotes = true, canReadHistory = true)
        val request = LinkedDeletion(dm.id, "\$event")
        val notice = request.notice(owner, notes)
        assertNull(LinkedDeletion.read(notice, owner, peer, notes))
        assertNull(LinkedDeletion.read(notice, peer, peer, notes))
        assertNull(LinkedDeletion.read(notice, owner, owner, notes.copy(id = "!else:example.test")))
        for (other in listOf(dm, group, notes.copy(selfNotes = false), notes.copy(isGroup = true),
            notes.copy(peerId = peer), notes.copy(members = group.members), notes.copy(encrypted = false),
            notes.copy(peerVerified = false), notes.copy(contactKeyChanged = true),
            notes.copy(canReadHistory = false), notes.copy(membership = MessengerMembership.Invited))) {
            assertNull(LinkedDeletion.read(notice, owner, owner, other))
            assertTrue(runCatching { request.notice(owner, other) }.isFailure)
        }
        for (entry in listOf("msgtype" to "m.text", "body" to "Different", "m.relates_to" to "edit",
            "com.vellivex.hide.v1" to 2, "com.vellivex.unexpected" to true)) {
            val changed = request.notice(owner, notes).put(entry.first, entry.second)
            assertNull(LinkedDeletion.read(changed, owner, owner, notes))
        }
        for (entry in listOf("room" to "not-a-room", "event" to "\$x\n", "event" to "local-id",
            "through" to 10, "owner" to peer, "notes" to dm.id, "event" to 42)) {
            val changed = request.notice(owner, notes)
            changed.getJSONObject("com.vellivex.hide.v1").put(entry.first, entry.second)
            assertNull(LinkedDeletion.read(changed, owner, owner, notes))
        }
    }

    @Test fun pendingMessagesAndCallControlsCannotRequestLinkedDeletion() {
        val delivered = MessengerMessage("\$event", peer, "Private", 100L, false, MessengerDelivery.Received)
        val own = delivered.copy(sender = owner, own = true, delivery = MessengerDelivery.Sent)
        assertTrue(delivered.mayHideOnLinkedDevices())
        assertTrue(own.mayHideOnLinkedDevices())
        assertFalse(own.copy(id = "local").mayHideOnLinkedDevices())
        assertFalse(own.copy(delivery = MessengerDelivery.Queued).mayHideOnLinkedDevices())
        assertFalse(own.copy(delivery = MessengerDelivery.Failed).mayHideOnLinkedDevices())
        assertFalse(delivered.copy(callRecord = true).mayHideOnLinkedDevices())
    }

    @Test fun retractOnlyOwnDeliveredMessageWithinTwentyFourHours() {
        val own = MessengerMessage("\$id", owner, "Hello", 5000L, true, MessengerDelivery.Sent)
        assertTrue(own.canRetract(5000L))
        assertTrue(own.canRetract(4999L + MESSAGE_RETRACTION_MILLIS))
        assertFalse(own.canRetract(5000L + MESSAGE_RETRACTION_MILLIS))
        assertFalse(own.canRetract(4999L))
        assertFalse(own.copy(own = false).canRetract(5000L))
        assertFalse(own.copy(id = "pending").canRetract(5000L))
        assertFalse(own.copy(delivery = MessengerDelivery.Queued).canRetract(5000L))
        assertFalse(own.copy(delivery = MessengerDelivery.Failed).canRetract(5000L))
    }

    @Test fun newServerEventCanWaitButCannotBeRetractedBeforeItsTimestamp() {
        val sent = MessengerMessage("\$id", owner, "Hello", 50_000L, true, MessengerDelivery.Sent)
        assertFalse(sent.canRequestRetraction(19_999L))
        assertTrue(sent.canRequestRetraction(20_000L))
        assertFalse(sent.canRetract(20_000L))
        assertTrue(sent.canRetract(50_000L))
        assertFalse(sent.canRequestRetraction(50_000L + MESSAGE_RETRACTION_MILLIS))
        assertFalse(sent.copy(own = false).canRequestRetraction(49_999L))
        assertFalse(sent.copy(delivery = MessengerDelivery.Queued).canRequestRetraction(49_999L))
        assertFalse(sent.copy(id = "local").canRequestRetraction(49_999L))
    }

    @Test fun redactionRequiresTheServerTimestampEvenWhenASelectedEchoHasTheSameId() {
        val server = MessengerMessage("\$event", owner, "Hello", 50_000L, true, MessengerDelivery.Sent)
        val echo = server.copy(timestampMillis = 50_120L)
        fun checkAt(now: Long, row: MessengerMessage? = server, selection: MessengerMessage = echo) =
            retractionWait(owner, server.id, selection, row, now)
        assertEquals(100L, checkAt(50_000L, null))
        assertEquals(0L, checkAt(50_000L))
        // Clock stepped backwards after the first check. The request must wait again.
        assertEquals(80L, checkAt(49_920L))
        assertEquals(500L, checkAt(20_000L))
        assertNull(checkAt(19_999L))
        assertNull(checkAt(50_000L + MESSAGE_RETRACTION_MILLIS))
        assertNull(checkAt(50_000L, server.copy(own = false)))
        assertNull(checkAt(50_000L, server.copy(sender = "other")))
        assertNull(checkAt(50_000L, server.copy(id = "\$different")))
        assertNull(checkAt(50_000L, selection = echo.copy(own = false)))
        assertNull(checkAt(50_000L, selection = echo.copy(delivery = MessengerDelivery.Queued)))
        assertNull(checkAt(50_000L, server.copy(timestampMillis = 49_000L), echo.copy(sender = "other")))
        assertNull(checkAt(50_000L, selection = echo.copy(id = "\$another")))
    }
}
