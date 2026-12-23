package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IncomingReadingTimerTest {
    private val owner = "@reader:example.test"
    private val peer = "@contact:example.test"
    private val room = MessengerRoom("!chat:example.test", "Contact", peer, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("key"))
    private val window = requireNotNull(ChatExpiry.fromMillis(5_000L))
    private val timers = IncomingTimers().change(room.id, null, 100L, afterReading = window)
    private val text = MessengerMessage("\$first", peer, "New first message", 200L, false, MessengerDelivery.Received,
        replyToId = "\$earlier", forwarded = true)
    private val other = text.copy(id = "\$other", text = "New other message")
    private val last = text.copy(id = "\$last", text = "New last message", timestampMillis = 300L)

    @Test fun unreadRowsStayCoveredAndOutsidePublicReceiptsPreviewsAndHistory() {
        val now = 50_000L
        val marker = timers.applyTo(room, text, now)
        val policy = MessengerSafetyPolicy(incomingTimers = timers)
        assertTrue(marker.waitingForRead)
        assertEquals("", marker.text)
        assertNull(marker.replyToId)
        assertNull(marker.sitePreview)
        assertFalse(marker.toString().contains(text.text))
        assertFalse(marker.canForward() || marker.canPinMessage() || marker.eligibleForHistory())
        assertFalse(marker.isReplyTargetAt(now))
        assertNull(visibleReadTarget(listOf(marker), setOf(marker.id)))
        assertNull(inboxProjection(owner, room, text, policy, false, now))
        assertEquals("", requireNotNull(inboxProjection(owner, room, text, policy, true, now)).text)
        assertTrue(searchChatMessages(listOf(marker), peer).isEmpty())
        assertEquals(listOf(marker), MessengerState(messages = listOf(marker)).withoutExpiredTexts(now).messages)
        assertSame(timers, timers.startReading(room, listOf(marker), now))
    }

    @Test fun allVisibleRowsStartOnceAndOffscreenRowsWaitEvenAtIdenticalSendTimes() {
        val rows = listOf(text, other, last)
        val covered = rows.map { timers.applyTo(room, it, 50_000L) }
        val visible = visibleTimedTexts(covered, setOf(text.id, last.id, "\$unrelated"))
        assertEquals(listOf(text.id, last.id), visible.map { it.id })
        val seen = timers.startReading(room, rows.filter { row -> visible.any { it.id == row.id } }, 50_000L)
        assertSame(seen, seen.startReading(room, listOf(text, last), 53_000L))
        val first = seen.applyTo(room, text, 51_000L)
        assertFalse(first.waitingForRead)
        assertEquals(text.text, first.text)
        assertEquals(55_000L, first.expiresAt)
        assertEquals(55_000L, seen.applyTo(room, last, 51_000L).expiresAt)
        assertEquals(first.id, visibleReadTarget(listOf(first), setOf(first.id)))
        assertTrue(visibleTimedTexts(listOf(first), setOf(first.id)).isEmpty())
        assertTrue(seen.applyTo(room, other, 65_000L).waitingForRead)
        val all = seen.startReading(room, rows, 65_000L)
        assertEquals(70_000L, all.applyTo(room, other, 65_000L).expiresAt)
        assertEquals(55_000L, all.applyTo(room, text.copy(edited = true), 65_000L).expiresAt)
        val state = MessengerState(messages = rows.map { all.applyTo(room, it, 65_000L) })
        assertEquals(listOf(other.id), state.withoutExpiredTexts(65_000L).messages.map { it.id })
        assertTrue(state.withoutExpiredTexts(70_000L).messages.isEmpty())
    }

    @Test fun encryptedPolicyPayloadContainsOnlyMetadataAndReopeningNeverRestartsCountdown() {
        val saved = timers.startReading(room, listOf(text), 1_000L)
            .change(room.id, null, 1_500L)
        val policy = MessengerSafetyPolicy(incomingTimers = saved).hide(room.id, last.id)
        val bytes = policy.encode()
        assertFalse(bytes.decodeToString().contains(text.text))
        val restored = MessengerSafetyPolicy.decode(bytes)
        assertEquals(policy, restored)
        val reloaded = restored.incomingTimers
        assertNull(reloaded.afterReading(room.id))
        assertEquals(6_000L, reloaded.applyTo(room, text, 2_000L).expiresAt)
        assertTrue(reloaded.applyTo(room, other, 20_000L).waitingForRead)
        assertNull(reloaded.applyTo(room, text.copy(id = "\$new", timestampMillis = 1_501L), 2_000L).expiresAt)
        assertEquals(0L, reloaded.applyTo(room, text, 999L).expiresAt)
        assertEquals(0L, reloaded.applyTo(room, text.copy(timestampMillis = 201L), 2_000L).expiresAt)
        assertNull(inboxProjection(owner, room, text, restored, true, 6_000L))
        assertEquals("", requireNotNull(inboxProjection(owner, room, text, restored, true, 5_900L)).text)
        assertSame(text, reloaded.applyTo(room.copy(id = "!other:example.test"), text, 2_000L))
    }

    @Test fun fixedAndSenderDeadlinesAlwaysWinIncludingWhileUnread() {
        val cap = requireNotNull(ChatExpiry.fromMillis(10_000L))
        val limited = IncomingTimers().change(room.id, cap, 100L, afterReading = window)
        val earlier = text.copy(expiresAt = 600L)
        assertSame(limited, limited.startReading(room, listOf(earlier), 601L))
        assertEquals(600L, limited.applyTo(room, earlier, 501L).expiresAt)
        assertEquals(600L, limited.startReading(room, listOf(earlier), 500L).applyTo(room, earlier, 501L).expiresAt)
        assertSame(limited, limited.startReading(room, listOf(text), 10_200L))
        assertEquals(10_200L, limited.startReading(room, listOf(text), 9_000L).applyTo(room, text, 9_001L).expiresAt)
        assertEquals(5_500L, limited.startReading(room, listOf(text), 500L).applyTo(room, text, 501L).expiresAt)
        assertEquals(0L, timers.startReading(room, listOf(text), Long.MAX_VALUE - 1L)
            .applyTo(room, text, Long.MAX_VALUE - 1L).expiresAt)
        val original = IncomingTimers().change(room.id, cap, 100L, afterOpening = window)
        val changed = original.change(room.id, null, 250L, afterReading = window)
        assertEquals(original.applyTo(room, text), changed.applyTo(room, text))
        assertTrue(changed.applyTo(room, last).waitingForRead)
        assertTrue(runCatching { original.change(room.id, cap, 300L, afterOpening = window, afterReading = window) }.isFailure)
    }

    @Test fun staleNonTextAndWrongRoomRowsCannotTriggerReads() {
        val invalid = listOf(text.copy(sender = owner), text.copy(own = true), text.copy(callRecord = true),
            text.copy(attachment = MessengerAttachment(MessengerAttachmentKind.Image, "image", "image/jpeg", 32)),
            text.copy(delivery = MessengerDelivery.Queued), text.copy(id = "local"), text.copy(timestampMillis = 99))
        assertSame(timers, timers.startReading(room, invalid, 1_000L))
        assertSame(timers, timers.startReading(room.copy(isGroup = true), listOf(text), 1_000L))
        assertSame(timers, timers.startReading(room.copy(selfNotes = true), listOf(text), 1_000L))
        assertFalse(readableRow(99, 40, 0, 100))
        assertFalse(readableRow(-21, 40, 0, 100))
        assertFalse(readableRow(0, 0, 0, 100))
        assertTrue(readableRow(-20, 40, 0, 100))
        assertTrue(readableRow(80, 40, 0, 100))
        assertTrue(readableRow(-50, 200, 0, 100))
    }

    @Test fun malformedReadRulesAndUnboundStartsAreRejected() {
        val policy = MessengerSafetyPolicy(incomingTimers = timers.startReading(room, listOf(text), 1_000L))
        fun altered() = JSONObject(policy.encode().decodeToString())
        for (bad in listOf("[[101,5000]]", "[[100,0]]", "[[100,999]]", "[[100,5000],[100,5000]]", "[[100,\"5000\"]]")) {
            val json = altered()
            json.getJSONObject("incomingReadWindows").put(room.id, JSONArray(bad))
            assertTrue(runCatching { IncomingTimers.decode(json) }.isFailure)
        }
        for (bad in listOf("[99,1000]", "[200,0]", "[200,\"1000\"]", "[200,1000,10]")) {
            val json = altered()
            json.getJSONObject("incomingReadStarts").getJSONObject(room.id).put(text.id, JSONArray(bad))
            assertTrue(runCatching { IncomingTimers.decode(json) }.isFailure)
        }
        assertTrue(runCatching { IncomingTimers.decode(altered().apply { remove("incomingReadWindows") }) }.isFailure)
    }

    private fun verifiedGroup() = room.copy(peerId = null, contactKeyRevision = null, isGroup = true,
        canReadHistory = true, canPost = false, members = (listOf(owner, peer) +
            (3..GROUP_MAX_MEMBERS).map { "@reader$it:example.test" }).map {
            MessengerGroupMember(it, MessengerMembership.Joined, true, "joined-$it")
        })

    @Test fun verifiedGroupReadersCanReadLocallyWithoutAuthorityToPostOrShareActivity() {
        val group = verifiedGroup()
        val state = MessengerState(userId = owner, selectedRoomId = group.id, rooms = listOf(group),
            recovery = MessengerRecovery.Ready, connection = MessengerConnection.Synced)
        assertEquals(100, group.members.size)
        assertTrue(state.canStartIncomingReading())
        assertFalse(state.canSend)
        assertFalse(state.copy(busy = true).canStartIncomingReading())
        assertFalse(state.copy(userId = "@other:example.test").canStartIncomingReading())
        assertFalse(state.copy(connection = MessengerConnection.SignedOut).canStartIncomingReading())
        assertFalse(state.copy(recovery = MessengerRecovery.Checking).canStartIncomingReading())
        val me = group.members.first()
        val invalid = listOf(group.copy(members = group.members + me.copy(userId = "@extra:example.test")),
            group.copy(members = listOf(me, me)), group.copy(members = group.members.drop(1)),
            group.copy(members = listOf(me.copy(membership = MessengerMembership.Invited), group.members.last())),
            group.copy(members = listOf(me, group.members.last().copy(verified = false))),
            group.copy(membership = MessengerMembership.Invited), group.copy(encrypted = false),
            group.copy(peerVerified = false), group.copy(canReadHistory = false), group.copy(selfNotes = true))
        for (bad in invalid) assertFalse(state.copy(rooms = listOf(bad)).canStartIncomingReading())
    }

    @Test fun groupTextTimersFollowOriginalEventsAcrossReadsEditsSettingsAndRosterChanges() {
        val group = verifiedGroup()
        val second = other.copy(sender = group.members.last().userId, expiresAt = 2_000L)
        val mine = last.copy(own = true, sender = owner, delivery = MessengerDelivery.Sent)
        val rows = listOf(text, second, mine)
        val before = rows.map { timers.applyTo(group, it, 900L) }
        assertEquals(listOf("", "", mine.text), before.map { it.text })
        assertSame(mine, before.last())
        assertSame(text, IncomingTimers().applyTo(group, text))
        assertSame(text, timers.applyTo(group.copy(id = "!unrelated:example.test"), text))
        val started = timers.startReading(group, rows, 1_000L)
        val disabled = started.change(group.id, null, 1_500L)
        val saved = MessengerSafetyPolicy(incomingTimers = disabled)
        val restored = MessengerSafetyPolicy.decode(saved.encode()).incomingTimers
        assertFalse(restored.applyTo(group, text, 1_600L).waitingForRead)
        assertEquals(6_000L, restored.applyTo(group, text.copy(edited = true), 1_600L).expiresAt)
        assertEquals(2_000L, restored.applyTo(group, second, 1_600L).expiresAt)
        assertEquals(0L, restored.applyTo(group, text, 999L).expiresAt)
        assertNull(restored.applyTo(group, last.copy(timestampMillis = 1_501L), 1_600L).expiresAt)
        val left = group.copy(members = group.members.filter { it.userId != peer })
        val covered = restored.applyTo(left, text, 1_600L)
        assertEquals("", covered.text)
        assertTrue(covered.waitingForRead)
        assertEquals(6_000L, covered.expiresAt)
        assertSame(timers, timers.startReading(left, listOf(text), 1_000L))
        val invited = left.copy(members = left.members +
            MessengerGroupMember(peer, MessengerMembership.Invited, true))
        assertSame(timers, timers.startReading(invited, listOf(text), 1_000L))
    }

    @Test fun independentGroupFileAndTextLimitsNeverExtendOrReplaceSenderLimits() {
        val group = verifiedGroup()
        val cap = requireNotNull(ChatExpiry.fromMillis(10_000L))
        val config = IncomingTimers().change(group.id, cap, 110L, afterReading = window)
            .changeMedia(group.id, window, 125L).changeMedia(group.id, null, 300L)
        assertEquals(10_200L, config.applyTo(group, text, 5_000L).expiresAt)
        val file = text.copy(text = "", attachment = MessengerAttachment(MessengerAttachmentKind.File,
            "private.bin", "application/octet-stream", 99L))
        assertNull(config.applyTo(group, file.copy(timestampMillis = 124L)).expiresAt)
        assertNull(config.applyTo(group, file.copy(timestampMillis = 301L)).expiresAt)
        assertNull(config.applyTo(group, file.copy(own = true, sender = owner)).expiresAt)
        for (kind in MessengerAttachmentKind.entries) {
            val row = file.copy(attachment = requireNotNull(file.attachment).copy(kind = kind))
            val capped = config.applyTo(group, row, 1_000L)
            assertEquals(5_200L, capped.expiresAt)
            assertFalse(capped.canExportAttachment() || capped.canForward() || capped.eligibleForHistory() || capped.waitingForRead)
            assertFalse(capped.liveAttachment(5_200L))
            assertEquals(1_200L, config.applyTo(group, row.copy(expiresAt = 1_200L), 1_000L).expiresAt)
        }
        val privateFile = config.applyTo(group, file, 1_000L)
        assertFalse(privateFile.canPreviewTimedFile())
        assertFalse(group.timerIncoming(owner, owner))
        assertTrue(group.timerIncoming(owner, peer))
    }
}
