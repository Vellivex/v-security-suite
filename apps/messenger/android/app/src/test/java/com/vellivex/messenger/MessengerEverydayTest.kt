package com.vellivex.messenger

import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerEverydayTest {
    @Test fun timedMutesExpirePreciselyWithoutChangingPermanentMutes() {
        val now = 1_800_000_000_000L
        val expected = listOf(3_600_000L, 28_800_000L, 86_400_000L, 604_800_000L)
        assertEquals(expected, MutePeriod.entries.map { it.deadline(now) - now })
        MutePeriod.entries.forEach {
            val end = it.deadline(now)
            assertEquals(ChatSilence.Until(end), ChatSilence.read(true, end, end - 1))
            assertEquals(ChatSilence.Off, ChatSilence.read(true, end, end))
            assertEquals(ChatSilence.Off, ChatSilence.read(true, end, end + 1))
            assertEquals(ChatSilence.Permanent, ChatSilence.read(true, null, end + 1))
            assertEquals(ChatSilence.Off, ChatSilence.read(false, end, now))
        }
    }

    @Test fun muteTimingRejectsInvalidClockOverflowAndDamagedState() {
        assertTrue(runCatching { MutePeriod.Day.deadline(0) }.isFailure)
        assertTrue(runCatching { MutePeriod.Week.deadline(Long.MAX_VALUE) }.isFailure)
        assertEquals(ChatSilence.Unavailable, ChatSilence.read(true, 0L, 100L))
        assertEquals(ChatSilence.Unavailable, ChatSilence.read(true, 100L, -1L))
    }

    private val text = MessengerMessage("\$test", "@peer:test", "Look here", 50L, false, MessengerDelivery.Received)
    private val plan = ScheduledText(UUID.randomUUID(), "!test:local", 1000L, "Coffee?", "fingerprint", ChatExpiry.Day, 0L)

    @Test fun delayedSendsRespectRecipientsExpiryAndUncertainDelivery() {
        assertEquals(ScheduleAction.Wait, plan.action(999, true, 0L))
        assertEquals(ScheduleAction.Send, plan.action(1000, true, 0L))
        assertEquals(ScheduleAction.Hold, plan.action(1000, false, 0L))
        assertEquals(ScheduleAction.Hold, plan.action(1000, true, null))
        assertEquals(ScheduleAction.Hold, plan.action(1000, true, 3600_000))
        assertEquals(ScheduleAction.Hold, plan.action(1000 + 86_400_000L, true, 0L))
        for (status in listOf(OutboxStatus.Held, OutboxStatus.Unconfirmed))
            assertEquals(ScheduleAction.Stop, plan.copy(status = status).action(1100, true, 0L))
    }

    @Test fun queueRoundTripPreservesTimersAndAttemptStateAndRejectsDuplicates() {
        val pending = plan.copy(id = UUID.randomUUID(), expiry = null)
        val rows = listOf(pending, plan.copy(status = OutboxStatus.Unconfirmed))
        assertEquals(rows, unpackScheduled(packScheduled(rows)))
        assertFalse(plan.toString().contains("Coffee"))
        assertTrue(runCatching { unpackScheduled(packScheduled(listOf(plan, plan))) }.isFailure)
        assertTrue(runCatching { packScheduled(List(SCHEDULE_LIMIT + 1) { plan }) }.isFailure)
    }

    @Test fun rescheduleRotatesTheWorkerIdAndPreservesDeliveryChecksEvenAtCapacity() {
        val old = plan.copy(defaultDuration = ChatExpiry.Hour.millis, sharedTimerId = "\$timer")
        val other = List(SCHEDULE_LIMIT - 1) { plan.copy(id = UUID.randomUUID()) }
        var stored = other + old
        val workers = mutableListOf(old.id)
        assertTrue(replaceScheduledTime(stored, old, 5_000L, 900L, enqueue = {
            assertEquals(old, stored.last())
            assertNotEquals(old.id, it.id)
            assertEquals(old.copy(id = it.id, whenMillis = 5_000L), it)
            workers.add(it.id)
        }, save = { items ->
            assertEquals(items.last().id, workers.last())
            stored = unpackScheduled(packScheduled(items))
        }))
        assertEquals(other, stored.dropLast(1))
        assertFalse(stored.any { it.id == old.id })
        val current = stored.single { it.id in workers }
        assertEquals(ScheduleAction.Wait, current.action(1_000, true, old.defaultDuration, old.sharedTimerId))
        assertEquals(ScheduleAction.Send, current.action(5_000, true, old.defaultDuration, old.sharedTimerId))
        assertEquals(ScheduleAction.Hold, current.action(5_000, false, old.defaultDuration, old.sharedTimerId))
        assertEquals(ScheduleAction.Hold, current.action(5_000, true, 0L, old.sharedTimerId))
        assertEquals(ScheduleAction.Hold, current.action(5_000, true, old.defaultDuration, "\$next"))
        assertFalse(replaceScheduledTime(stored, old, 6_000, 900, { fail("Stale edit") }, { fail("Stale write") }))
    }

    @Test fun rescheduleRefusesStaleAttemptsHeldMessagesAndInvalidTimesBeforeEnqueue() {
        fun rejected(items: List<ScheduledText>, expected: ScheduledText = plan, next: Long = 4_000, now: Long = 900) {
            assertFalse(replaceScheduledTime(items, expected, next, now, { fail("Enqueued") }, { fail("Saved") }))
        }
        rejected(emptyList())
        rejected(listOf(plan, plan))
        for (status in listOf(OutboxStatus.Held, OutboxStatus.Unconfirmed)) {
            val finished = plan.copy(status = status)
            rejected(listOf(finished))
            rejected(listOf(finished), finished)
        }
        for (changed in listOf(plan.copy(room = "!other:local"), plan.copy(audience = "changed"),
            plan.copy(body = "different"), plan.copy(expiry = null), plan.copy(defaultDuration = 1_000),
            plan.copy(sharedTimerId = "\$timer"), plan.copy(whenMillis = 1_100)))
            rejected(listOf(plan), changed)
        for (next in listOf(0L, 899L, 900L, plan.whenMillis)) rejected(listOf(plan), next = next)
        rejected(listOf(plan), next = 90_000_000, now = plan.whenMillis + 86_400_000)
    }

    @Test fun failedRescheduleLeavesOnlyOneWorkerWithAuthority() {
        val workers = mutableListOf(plan.id)
        var stored = listOf(plan)
        assertTrue(runCatching {
            replaceScheduledTime(stored, plan, 2_000, 500, { error("No work slot") }, { stored = it })
        }.isFailure)
        assertEquals(listOf(plan), stored)
        for (committed in listOf(false, true)) {
            assertTrue(runCatching {
                replaceScheduledTime(stored, plan, 2_000, 500, { workers.add(it.id) }, {
                    if (committed) stored = it
                    error("Storage acknowledgement lost")
                })
            }.isFailure)
            assertEquals(if (committed) workers.last() else plan.id, stored.single().id)
            assertEquals(1, workers.count { worker -> stored.any { it.id == worker } })
        }
    }

    @Test fun skipInvalidOrAmbiguousLocalClockTimes() {
        val london = ZoneId.of("Europe/London")
        assertNull(scheduledInstant("2026-02-30", "10:00", london))
        assertNull(scheduledInstant("2026-03-29", "01:15", london))
        assertNull(scheduledInstant("2026-10-25", "01:15", london))
        assertNull(scheduledInstant("2026-04-01", "25:96", london))
        assertEquals(Instant.parse("2026-04-01T11:15:00Z"), scheduledInstant("2026-04-01", "12:15", london))
    }

    @Test fun endEventsMustComeFromPollOwnerAndFreezeExistingVotes() {
        val poll = requireNotNull(newMessengerPoll("Where?", listOf("Here", "There"), false))
        val tally = MessengerPollTally(poll, "@creator:test")
        tally.end("@other:test")
        tally.submitEvent("@one:test", listOf(1), 1L, "\$one")
        assertFalse(tally.result("@one:test").closed)
        tally.end("@creator:test")
        tally.submitEvent("@one:test", emptyList(), 2L, "\$two")
        tally.submitEvent("@late:test", listOf(0), 3L, "\$three")
        val ended = tally.result("@one:test")
        assertTrue(ended.closed)
        assertEquals(listOf(0, 1), ended.totals)
        assertFalse(ended.accepts(listOf(1)))
        val end = pollEndContent(text.id)
        assertEquals(text.id, readPollEnd(JSONObject(end.toString())))
        assertNull(readPollVote(end))
        assertNull(readPollStart(end))
        end.getJSONObject(POLL_FIELD).put("creator", "@creator:test")
        assertNull(readPollEnd(end))
        assertNull(readPollEnd(pollEndContent(text.id).put("m.new_content", JSONObject())))
    }

    @Test fun messagePinsStayBoundedAndRejectDisappearingAndControlMessages() {
        val pin = MessagePin(text.id, true)
        assertEquals(pin, readPin(JSONObject(pin.content().toString())))
        assertNull(readPin(pin.content().put("m.relates_to", JSONObject())))
        assertNull(readPin(pin.content().put(EXPIRY_FIELD, JSONObject())))
        assertNull(readPin(MessagePin("invalid", true).content()))
        assertTrue(text.canPinMessage())
        assertFalse(text.copy(expiresAt = 100L).canPinMessage())
        assertFalse(text.copy(groupRequest = MessengerGroupRequest("a".repeat(32))).canPinMessage())
        assertFalse(text.copy(delivery = MessengerDelivery.Queued).canPinMessage())
        assertFalse(text.copy(attachment = MessengerAttachment(MessengerAttachmentKind.Image, "test",
            "image/jpeg", 50, viewOnce = true)).canPinMessage())
        val pins = MessagePins()
        listOf("a", "b", "c", "a", "d").forEach { pins.apply(MessagePin(it, true)) }
        assertFalse(pins.contains("b"))
        assertTrue(pins.contains("a"))
        pins.apply(MessagePin("a", false))
        assertFalse(pins.contains("a"))
        assertTrue(pins.contains("d"))
        val pin24 = MessagePin(text.id, true, ChatExpiry.Day.millis)
        assertEquals(pin24, readPin(pin24.content()))
        pins.apply(pin24, 3_000L)
        assertEquals(2, pins.rank(text.id))
        assertEquals(3_000L + ChatExpiry.Day.millis, pins.nextExpiry())
        pins.expire(3_000L + ChatExpiry.Day.millis)
        assertFalse(pins.contains(text.id))
        assertNull(pins.nextExpiry())
    }

    @Test fun acceptsCompoundEmojiAndRejectsTextOrMultipleSymbols() {
        for (item in MESSENGER_REACTIONS + listOf("👌🏽", "🇬🇧", "👨‍👩‍👧", "1️⃣", "🏳️‍🌈", "😎", "🧑🏽‍🚀"))
            assertTrue(item, validChatReaction(item))
        for (item in listOf("a", "", "🌹🌹", "1", "🇬", "👍\u202e", "👩‍", "x1️⃣", "🏾", "🇬🇧🇬🇧", "👨".repeat(40)))
            assertFalse(item, validChatReaction(item))
    }

    @Test fun customTimersAreWholeSecondsWithFourWeekMaximum() {
        for (value in listOf(1_000L, 79_000L, 2_419_200_000L)) {
            val timer = requireNotNull(ChatExpiry.fromMillis(value))
            val event = timedTextContent("Private", timer)
            assertEquals(10L + value, parseTimedText(event, 10L)?.expiresAt)
            event.getJSONObject(EXPIRY_FIELD).put("duration_ms", 1000.1)
            assertNull(parseTimedText(event, 10L))
        }
        for (value in listOf(0L, 999L, 1001L, 2_419_201_000L, Long.MAX_VALUE))
            assertNull(ChatExpiry.fromMillis(value))
    }

    @Test fun formattingKeepsUnbalancedMarkupAndOmitsConcealedTextFromRenderedValue() {
        val body = "**hello** _world_ ~~old~~ `code` ||secret||"
        assertEquals("hello world old code [Spoiler]", parseChatDisplay(body).text)
        assertEquals("hello world old code secret", parseChatDisplay(body, true).text)
        assertEquals(ChatStyle.entries.toList(), parseChatDisplay(body).spans.map { it.style })
        for (case in listOf("this_is_a_file", "**not closed", "2 ** 4", "hello _world", "||"))
            assertEquals(case, parseChatDisplay(case).text)
    }

    @Test fun wrappingOrCrossingAnotherStyleCannotExposeSpoilers() {
        for (style in ChatStyle.entries.filterNot { it == ChatStyle.Spoiler }) {
            val m = style.marker
            for (raw in listOf("${m}||secret||$m", "||${m}secret${m}||", "${m}||secret${m}||")) {
                val hidden = parseChatDisplay(raw)
                assertEquals(raw, "[Spoiler]", hidden.text)
                assertTrue(hidden.spans.any { it.style == ChatStyle.Spoiler })
                assertTrue(hidden.spans.all { it.start >= 0 && it.end <= hidden.text.length && it.start < it.end })
                assertEquals(raw, "secret", parseChatDisplay(raw, reveal = true).text)
            }
        }
        val raw = "**first ||one|| then `||two||`** and ||three||"
        assertEquals("first [Spoiler] then [Spoiler] and [Spoiler]", parseChatDisplay(raw).text)
        assertEquals("first one then two and three", parseChatDisplay(raw, reveal = true).text)
    }
}
