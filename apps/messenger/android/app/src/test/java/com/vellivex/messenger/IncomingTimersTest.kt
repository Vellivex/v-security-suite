package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IncomingTimersTest {
    private val contact = "@bob:example.test"
    private val room = MessengerRoom("!conversation:example.test", "Bob", contact,
        MessengerMembership.Joined, encrypted = true, peerVerified = true)
    private val text = MessengerMessage("\$event", contact, "Hidden at expiry", 1_100, false, MessengerDelivery.Received)
    private val timer = checkNotNull(ChatExpiry.fromMillis(5_000))
    private val active = IncomingTimers().change(room.id, timer, 1_000)

    @Test fun adjacentReadAndFixedChangesNeedDistinctBoundariesWhenTheServerClockLeads() {
        val reading = active.change(room.id, timer, 1_010L, afterReading = timer)
        val fixed = reading.change(room.id, timer, 1_050L, newestSeen = 1_100L)
        assertNull(fixed.afterReading(room.id))
        for (now in listOf(1_050L, 1_078L, 1_101L)) {
            assertThrows(IllegalArgumentException::class.java) {
                fixed.change(room.id, null, now, newestSeen = 1_100L)
            }
        }
        val disabled = fixed.change(room.id, null, 1_102L, newestSeen = 1_100L)
        assertEquals(6_100L, disabled.deadline(room.id, 1_100L))
        assertEquals(6_101L, disabled.deadline(room.id, 1_101L))
        assertNull(disabled.deadline(room.id, 1_102L))
    }

    @Test fun rulesAreProspectiveAndTurningOffKeepsOlderDeadlinesAfterRestore() {
        val changes = active.change(room.id, ChatExpiry.Day, 2_000).change(room.id, null, 3_000)
        assertNull(changes.active(room.id))
        val policy = MessengerSafetyPolicy(incomingTimers = changes).hide(room.id, "\$hidden")
        val restored = MessengerSafetyPolicy.decode(policy.encode())
        assertEquals(policy, restored)
        val reloaded = restored.incomingTimers
        assertNull(reloaded.deadline(room.id, 999))
        assertEquals(6_000L, reloaded.deadline(room.id, 1_000))
        assertEquals(6_999L, reloaded.deadline(room.id, 1_999))
        assertEquals(2_000L + ChatExpiry.Day.millis, reloaded.deadline(room.id, 2_000))
        assertNull(reloaded.deadline(room.id, 3_000))
        assertNull(reloaded.deadline("!elsewhere:example.test", 1_100))
        assertFalse(restored.allows(room.id, contact, "\$hidden", 1_100))
        assertEquals(6_100L, reloaded.applyTo(room, text).expiresAt)
        assertEquals(timer, active.active(room.id))
        assertSame(active, active.change(room.id, timer, 1_200))
    }

    @Test fun deadlinesApplyToIncomingTextsAndKeepTheShorterSenderTimer() {
        assertSame(text, active.applyTo(room.copy(selfNotes = true), text))
        assertSame(text, active.applyTo(room.copy(isGroup = true), text))
        for (other in listOf(text.copy(sender = "@other:example.test"), text.copy(own = true),
            text.copy(callRecord = true), text.copy(delivery = MessengerDelivery.Queued),
            text.copy(attachment = MessengerAttachment(MessengerAttachmentKind.Image, "a.jpg", "image/jpeg", 512)),
            text.copy(poll = MessengerPoll("When?", listOf("Now", "Later"), false)))) {
            assertSame(other, active.applyTo(room, other))
        }
        val shorter = text.copy(expiresAt = 5_000)
        assertSame(shorter, active.applyTo(room, shorter))
        val timed = active.applyTo(room, text.copy(edited = true, replyToId = "\$target", expiresAt = 51_000))
        assertEquals(6_100L, timed.expiresAt)
        assertEquals(6_100L, active.applyTo(room, text.copy(forwarded = true)).expiresAt)
        assertFalse(timed.canForward())
        assertFalse(timed.canPinMessage())
        assertFalse(timed.eligibleForHistory())
        assertTrue(searchChatMessages(listOf(timed), contact).isEmpty())
        val state = MessengerState(messages = listOf(timed))
        assertEquals(listOf(timed), state.withoutExpiredTexts(6_099).messages)
        assertTrue(state.withoutExpiredTexts(6_100).messages.isEmpty())
    }

    @Test fun mediaRulesAreIndependentProspectiveAndKeepOlderDeadlinesWhenDisabled() {
        val reading = active.change(room.id, ChatExpiry.Hour, 1_010L, afterReading = timer)
        val enabled = reading.changeMedia(room.id, timer, 1_010L, newestSeen = 1_080L)
        assertSame(enabled, enabled.changeMedia(room.id, timer, 1_200L))
        assertEquals(timer, enabled.activeMedia(room.id))
        assertNull(enabled.mediaDeadline(room.id, 1_080L))
        assertEquals(6_081L, enabled.mediaDeadline(room.id, 1_081L))
        assertNull(enabled.mediaDeadline("!other:example.test", 1_081L))
        val off = enabled.changeMedia(room.id, null, 1_200L)
        val policy = MessengerSafetyPolicy(incomingTimers = off).phoneBlock(contact, group = false, block = true)
        val restored = MessengerSafetyPolicy.decode(policy.encode())
        assertEquals(policy, restored)
        assertNull(restored.visibleRoom(room))
        val timers = restored.incomingTimers
        assertNull(timers.activeMedia(room.id))
        assertEquals(6_100L, timers.mediaDeadline(room.id, text.timestampMillis))
        assertNull(timers.mediaDeadline(room.id, 1_200L))
        assertEquals(timer, timers.afterReading(room.id))
        assertEquals(ChatExpiry.Hour, timers.active(room.id))
        assertTrue(timers.applyTo(room, text).waitingForRead)
        assertTrue(timers.protectedAt(room.id, 1_200L, attachment = false))
        assertFalse(timers.protectedAt(room.id, 1_200L, attachment = true))
        assertEquals(0L, enabled.mediaDeadline(room.id, Long.MAX_VALUE))
        assertTrue(runCatching { enabled.changeMedia(room.id, null, 1_080L) }.isFailure)
        assertTrue(runCatching { enabled.changeMedia(room.id, null, 1_100L, newestSeen = 50_000L) }.isFailure)
        for (rows in listOf("[[1000,5000],[900,0]]", "[[1000,5001]]", "[[1000,-1]]", "[]", "[[1000,0,1]]")) {
            val invalid = JSONObject("""{"incomingMediaTimers":{"chat":$rows}}""")
            assertTrue(runCatching { IncomingTimers.decode(invalid) }.isFailure)
        }
    }

    @Test fun cappedAttachmentsKeepSenderLimitsAndOneUseProtectionAcrossChatAndHistory() {
        val timers = IncomingTimers().changeMedia(room.id, timer, 1_000)
        val media = text.copy(text = "", attachment = MessengerAttachment(MessengerAttachmentKind.Image,
            "photo.png", "image/png", 512))
        assertSame(text, timers.applyTo(room, text))
        assertSame(media, timers.applyTo(room.copy(isGroup = true), media))
        assertSame(media, timers.applyTo(room.copy(selfNotes = true), media))
        for (other in listOf(media.copy(own = true), media.copy(sender = "@other:example.test"),
            media.copy(delivery = MessengerDelivery.Queued))) assertSame(other, timers.applyTo(room, other))
        val earlier = media.copy(expiresAt = 5_000L)
        assertSame(earlier, timers.applyTo(room, earlier))
        for (kind in MessengerAttachmentKind.entries) {
            val file = requireNotNull(media.attachment).copy(kind = kind)
            val capped = timers.applyTo(room, media.copy(attachment = file, expiresAt = 50_000L), now = 2_000L)
            assertEquals(6_100L, capped.expiresAt)
            assertFalse(capped.waitingForRead)
            assertEquals(0L, capped.openWindowMillis)
            assertFalse(capped.canExportAttachment())
            assertFalse(capped.canForward())
            assertFalse(capped.canPinMessage())
            assertFalse(capped.eligibleForHistory())
            assertTrue(capped.liveAttachment(6_099L))
            assertFalse(capped.liveAttachment(6_100L))
            assertTrue(MessengerState(messages = listOf(capped)).withoutExpiredTexts(6_100L).messages.isEmpty())
        }
        val once = media.copy(attachment = requireNotNull(media.attachment).copy(viewOnce = true), openedHere = true)
        val cappedOnce = timers.applyTo(room, once)
        assertTrue(cappedOnce.attachment?.viewOnce == true && cappedOnce.openedHere)
        assertEquals(6_100L, cappedOnce.expiresAt)
        val file = MessengerAttachment(MessengerAttachmentKind.File, "data.bin", "application/octet-stream", 42)
        val ordinary = media.copy(text = "Caption", attachment = file)
        assertTrue(ordinary.canExportAttachment())
        val cappedFile = timers.applyTo(room, ordinary)
        assertFalse(cappedFile.canPreviewTimedFile())
        assertFalse(cappedFile.canExportAttachment())
        assertTrue(searchChatMessages(listOf(cappedFile), "Caption").isEmpty())
        assertTrue(cappedFile.copy(attachment = file.copy(name = "data.txt", mimeType = "text/plain")).canPreviewTimedFile())
    }

    @Test fun acceptsPreviousPoliciesWithoutTimersAndRejectsCorruptOrReversedRules() {
        val old = JSONObject(MessengerSafetyPolicy().encode().decodeToString())
        old.remove("incomingTimers")
        old.put("version", 1)
        assertEquals(IncomingTimers(), MessengerSafetyPolicy.decode(old.toString().encodeToByteArray()).incomingTimers)
        assertTrue(runCatching { active.change(room.id, null, 999) }.isFailure)
        assertTrue(runCatching { active.change(room.id, null, 1_100, newestSeen = 99_999) }.isFailure)
        val skew = active.change(room.id, null, 1_050, newestSeen = 1_100)
        assertEquals(6_100L, skew.deadline(room.id, 1_100))
        assertNull(skew.deadline(room.id, 1_101))
        assertEquals(0L, active.deadline(room.id, Long.MAX_VALUE))
        for (rows in listOf("[[1000,5000],[900,0]]", "[[1000,5001]]", "[[1000,-1]]", "[]")) {
            val invalid = JSONObject("""{"incomingTimers":{"chat":$rows}}""")
            assertTrue(runCatching { IncomingTimers.decode(invalid) }.isFailure)
        }
    }
}
