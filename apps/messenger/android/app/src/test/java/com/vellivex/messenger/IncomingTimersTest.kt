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
