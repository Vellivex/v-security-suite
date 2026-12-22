package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerOpeningTextTest {
    private val owner = "@reader:example.test"
    private val peer = "@contact:example.test"
    private val room = MessengerRoom("!chat:example.test", "Contact", peer, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("key"))
    private val cap = requireNotNull(ChatExpiry.fromMillis(60_000L))
    private val short = requireNotNull(ChatExpiry.fromMillis(5_000L))
    private val timers = IncomingTimers().change(room.id, cap, 100L).change(room.id, cap, 150L, 170L, short)
    private val policy = MessengerSafetyPolicy(incomingTimers = timers)
    private val message = MessengerMessage("\$event", peer, "Clear text before display", 200L, false,
        MessengerDelivery.Received, replyToId = "\$earlier", forwarded = true)
    private val original = timers.applyDeadline(room, message)
    private val marker = timers.applyTo(room, message)
    private val screen = MessengerState(userId = owner, rooms = listOf(room), selectedRoomId = room.id,
        connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready, messages = listOf(marker))

    @Test fun unreadTextIsCoveredOnAllSurfacesWithoutExtendingAnOlderDeadline() {
        assertEquals(60_200L, marker.expiresAt)
        assertEquals(5_000L, marker.openWindowMillis)
        assertEquals("", marker.text)
        assertNull(marker.replyToId)
        assertNull(marker.sitePreview)
        assertFalse(marker.toString().contains(message.text))
        assertFalse(marker.canForward() || marker.canPinMessage() || marker.eligibleForHistory())
        assertFalse(marker.isReplyTargetAt(300L))
        assertFalse(screen.allowsMessageActions(marker))
        assertNull(visibleReadTarget(listOf(marker), setOf(marker.id)))
        assertNull(inboxProjection(owner, room, original, policy, false, 500L))
        assertEquals("", requireNotNull(inboxProjection(owner, room, original, policy, true, 500L)).text)
        assertTrue(searchChatMessages(listOf(marker), "Clear").isEmpty())
        assertTrue(screen.withoutExpiredTexts(60_200L).messages.isEmpty())
        assertEquals(320L, timers.applyTo(room, message.copy(expiresAt = 320L)).expiresAt)
    }

    @Test fun onlyNewDirectIncomingTextsAreEligibleAndOldAppsKeepTheAbsoluteCap() {
        val before = message.copy(timestampMillis = 170L)
        assertEquals(before.text, timers.applyTo(room, before).text)
        assertEquals(0L, timers.applyTo(room, before).openWindowMillis)
        val disabled = timers.change(room.id, cap, 500L)
        assertNull(disabled.afterOpening(room.id))
        assertEquals(marker, disabled.applyTo(room, message))
        assertEquals(0L, disabled.applyTo(room, message.copy(timestampMillis = 501L)).openWindowMillis)
        for (bad in listOf(message.copy(own = true), message.copy(sender = owner), message.copy(callRecord = true),
            message.copy(attachment = MessengerAttachment(MessengerAttachmentKind.Audio, "clip", "audio/ogg", 123)),
            message.copy(poll = MessengerPoll("Poll", listOf("Yes", "No"), false)),
            message.copy(delivery = MessengerDelivery.Queued))) assertSame(bad, timers.applyTo(room, bad))
        assertSame(message, timers.applyTo(room.copy(isGroup = true), message))
        assertSame(message, timers.applyTo(room.copy(selfNotes = true), message))
        assertEquals(policy, MessengerSafetyPolicy.decode(policy.encode()))
        val legacy = JSONObject(policy.encode().decodeToString()).apply { remove("incomingOpenWindows") }
        val earlier = MessengerSafetyPolicy.decode(legacy.toString().encodeToByteArray())
        assertEquals(60_200L, earlier.incomingTimers.applyTo(room, message).expiresAt)
        assertEquals(2, legacy.getJSONObject("incomingTimers").getJSONArray(room.id).getJSONArray(1).length())
    }

    @Test fun hideMustBeDurableBeforeOpeningAndSurvivesOlderReadersAndRestart() {
        var disk = policy.encode()
        val view = requireNotNull(OpenedLocalText.consume(owner, room, original, 1_000L, 50L) {
            disk = policy.hide(room.id, original.id).encode()
        })
        val reopened = MessengerSafetyPolicy.decode(disk)
        assertTrue(reopened.deleted(room.id, message.id, message.timestampMillis))
        assertFalse(disk.decodeToString().contains(message.text))
        val old = JSONObject(disk.decodeToString()).apply { remove("incomingOpenWindows") }
        assertTrue(MessengerSafetyPolicy.decode(old.toString().encodeToByteArray())
            .deleted(room.id, message.id, message.timestampMillis))
        assertEquals(message.text, view.read(1_001L, 51L))
        assertFalse(view.toString().contains(message.text))
        assertEquals(1L, view.remaining(5_999L, 52L))
        assertEquals(1L, view.remaining(2_000L, 53L))
        assertNull(view.read(2_000L, 5_050L))
        assertNull(view.read(1_000L, 50L))
        assertTrue(view.closed.value)
        assertThrows(IllegalStateException::class.java) {
            OpenedLocalText.consume(owner, room, original, 1_000L, 50L) { error("Could not save") }
        }
    }

    @Test fun timerEndsAtEarlierDeadlineOrOnLossOfAccessAndCannotReopen() {
        val earlier = original.copy(expiresAt = 1_300L)
        val view = requireNotNull(OpenedLocalText.consume(owner, room, earlier, 1_000L, 50L) {})
        assertEquals(300L, view.duration)
        assertEquals(message.text, view.read(1_299L, 100L))
        assertNull(view.read(1_300L, 101L))
        val open = requireNotNull(OpenedLocalText.consume(owner, room, original, 1_000L, 50L) {})
        assertTrue(open.permitted(screen))
        for (bad in listOf(screen.copy(userId = peer), screen.copy(selectedRoomId = null),
            screen.copy(connection = MessengerConnection.Offline),
            screen.copy(verification = MessengerVerification(peer, MessengerVerificationStage.Waiting))))
            assertFalse(open.permitted(bad))
        for (changed in listOf(room.copy(encrypted = false), room.copy(peerVerified = false),
            room.copy(contactKeyChanged = true), room.copy(contactKeyRevision = ContactKeyRevision("different")),
            room.copy(peerId = owner), room.copy(membership = MessengerMembership.Invited),
            room.copy(contactComparison = ContactComparison.Disagreement), room.copy(isGroup = true)))
            assertFalse(open.permitted(screen.copy(rooms = listOf(changed))))
        open.close()
        assertNull(open.read(1_001L, 51L))
        val rollback = requireNotNull(OpenedLocalText.consume(owner, room, original, 1_000L, 50L) {})
        assertNull(rollback.read(900L, 51L))
    }

    @Test fun malformedWindowsAndIneligibleBodiesNeverStartAViewer() {
        for (invalid in listOf(marker, original.copy(expiresAt = 300L), original.copy(openWindowMillis = 50L),
            original.copy(text = "x".repeat(4097)), original.copy(own = true), original.copy(id = "local"),
            original.copy(attachment = MessengerAttachment(MessengerAttachmentKind.Image, "image", "image/jpeg", 32)),
            original.copy(callRecord = true), original.copy(sender = owner), original.copy(expiresAt = null))) {
            assertNull(OpenedLocalText.consume(owner, room, invalid, 1_000L, 50L) { error("Must not consume") })
        }
        assertThrows(IllegalArgumentException::class.java) { timers.change(room.id, short, 900L, afterOpening = short) }
        assertThrows(IllegalArgumentException::class.java) { timers.change(room.id, null, 900L, afterOpening = short) }
        for (bad in listOf("[[171,5000],[171,5000]]", "[[171,999]]", "[[180,5000]]",
            "[[171,\"5000\"]]", "[[171,60000]]", "[[171,5000,1]]")) {
            val altered = JSONObject(policy.encode().decodeToString())
            altered.getJSONObject("incomingOpenWindows").put(room.id, JSONArray(bad))
            assertTrue(runCatching { MessengerSafetyPolicy.decode(altered.toString().encodeToByteArray()) }.isFailure)
        }
    }
}
