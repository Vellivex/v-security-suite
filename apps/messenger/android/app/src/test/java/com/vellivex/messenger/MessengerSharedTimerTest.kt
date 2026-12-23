package com.vellivex.messenger

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerSharedTimerTest {
    private val room = "!chat:example.test"
    private val creator = "@owner:example.test"
    private val ref = "\$first"
    private val second = "\$next"
    private val short = checkNotNull(ChatExpiry.fromMillis(3_000L))
    private val original = SharedTextTimer(ref, 100L, short)

    @Test fun roomStateMustBindTheCreatorRoomAndReference() {
        fun event() = JSONObject().put("type", SHARED_TIMER_STATE).put("state_key", "").put("sender", creator)
            .put("room_id", room).put("content", JSONObject().put("reference", ref))
        assertEquals(ref, sharedTimerReference(event(), room, creator))
        assertFalse(event().toString().contains("duration"))
        for (bad in listOf(event().put("sender", "@other:example.test"), event().put("room_id", "!other"),
            event().put("type", "m.room.message"), event().put("state_key", "other"),
            event().put("content", JSONObject().put("reference", "not an event"))))
            assertTrue(runCatching { sharedTimerReference(bad, room, creator) }.isFailure)
    }

    @Test fun noticeCannotBeAnEditForwardOrInvalidValueDisguisedAsOff() {
        fun notice() = sharedTimerNotice(room, short)
        fun parse(content: JSONObject) = readSharedTimer(room, ref, 100, content)
        assertEquals(original, parse(notice()))
        assertNull(parse(sharedTimerNotice(room, null)).duration)
        assertEquals(ChatExpiry.Week, parse(sharedTimerNotice(room, ChatExpiry.Week)).duration)
        for (value in listOf("0", 0.0, false, 1, 1001, -1000, 2_419_201_000L, JSONObject.NULL)) {
            val changed = notice().apply { getJSONObject(SHARED_TIMER_FIELD).put("duration_ms", value) }
            assertTrue(runCatching { parse(changed) }.isFailure)
        }
        for (bad in listOf(sharedTimerNotice("!other", short), notice().put("msgtype", "m.text"),
            notice().put(FORWARDED_FIELD, true), notice().put("m.new_content", JSONObject()),
            notice().put("m.relates_to", JSONObject()), notice().put(EXPIRY_FIELD, JSONObject())))
            assertTrue(runCatching { parse(bad) }.isFailure)
    }

    @Test fun personalTimerInheritanceOptOutAndOneOffChoicesAlwaysRespectTheSharedLimit() {
        val off = ChatTimerChoice(null)
        val hour = ChatTimerChoice(ChatExpiry.Hour)
        val day = ChatTimerChoice(ChatExpiry.Day)
        val inherited = PersonalTextTimers(day, null)
        val optedOut = PersonalTextTimers(day, off)
        val custom = PersonalTextTimers(day, hour)
        assertEquals(day, inherited.effective)
        assertEquals(off, optedOut.effective)
        assertEquals(hour, custom.effective)
        assertEquals(day, inherited.review(null, null).selected)
        assertEquals(hour, custom.review(null, ChatExpiry.Day).selected)
        assertEquals(off, inherited.review(off, null).selected)
        assertEquals(hour, optedOut.review(hour, null).selected)
        assertEquals(day, inherited.review(null, null).selected)
        for (timer in listOf(inherited, optedOut, custom)) {
            assertEquals(short, timer.review(null, short).selected.duration)
            assertEquals(short, timer.review(off, short).selected.duration)
            assertEquals(short, timer.review(day, short).selected.duration)
        }
    }

    @Test fun reviewedTimerCannotSilentlyBecomePermanentWhenAccountOrSharedSettingsChange() {
        val day = ChatTimerChoice(ChatExpiry.Day)
        val off = ChatTimerChoice(null)
        val personal = PersonalTextTimers(day, null)
        val once = personal.review(off, null)
        assertEquals(off, once.checked(day, null))
        assertEquals(ChatTimerChoice(short), once.checked(day, short))
        assertNull(once.checked(null, null))
        assertNull(once.checked(off, null))
        assertNull(once.checked(ChatTimerChoice(ChatExpiry.Hour), null))
        assertEquals(ChatTimerChoice(short), personal.review(null, short).checked(day, null))
        val queued = ScheduledText(UUID.randomUUID(), room, 1000L, "fixture", "members", once.selected.duration,
            requireNotNull(once.expected.duration).millis)
        assertEquals(ScheduleAction.Send, queued.action(1000L, true, ChatExpiry.Day.millis))
        assertEquals(ScheduleAction.Hold, queued.action(1000L, true, null))
        assertEquals(ScheduleAction.Hold, queued.action(1000L, true, 0L))
        assertEquals(ScheduleAction.Hold, queued.action(1000L, true, ChatExpiry.Week.millis))
    }

    @Test fun absentOrOlderSettingsNeverDisableAnActiveTimer() {
        assertNull(checkedTimerUpdate(null, null))
        assertEquals(original, checkedTimerUpdate(null, original))
        assertEquals(original, checkedTimerUpdate(original, original))
        val off = SharedTextTimer(second, 101, null)
        assertEquals(off, checkedTimerUpdate(original, off))
        for (invalid in listOf(null, off.copy(sentAt = 99L), off.copy(sentAt = 100L)))
            assertTrue(runCatching { checkedTimerUpdate(original, invalid) }.isFailure)
        assertTrue(runCatching { checkedTimerUpdate(off, original) }.isFailure)
    }

    @Test fun shorterDurationWinsAndAppliesToTheMessageItself() {
        assertEquals(short, earlierTextTimer(null, short))
        assertEquals(short, earlierTextTimer(short, null))
        assertEquals(short, earlierTextTimer(short, ChatExpiry.Day))
        assertEquals(short, earlierTextTimer(ChatExpiry.Day, short))
        assertNull(earlierTextTimer(null, null))
        val content = timedTextContent("fixture", short)
        assertFalse(content.getString("body").contains("fixture"))
        assertEquals(3100L, parseTimedText(content, 100L)?.expiresAt)
    }

    @Test fun localDeletionAndAuthenticatedCacheSurviveSessionReopenAndLegacyPolicies() {
        val policy = MessengerSafetyPolicy(sharedTimers = mapOf(room to original))
            .hide(room, "\$hidden").clear(room, 50L)
        val restored = MessengerSafetyPolicy.decode(policy.encode())
        assertEquals(policy, restored)
        assertTrue(restored.deleted(room, "\$hidden", 101L))
        assertTrue(restored.deleted(room, "\$old", 50L))
        assertFalse(restored.deleted(room, "\$new", 51L))
        assertFalse(restored.deleted("!other", "\$hidden", 49L))
        val legacy = JSONObject(policy.encode().decodeToString()).apply { remove("sharedTimers") }
        assertEquals(policy.copy(sharedTimers = emptyMap()), MessengerSafetyPolicy.decode(legacy.toString().encodeToByteArray()))
    }

    @Test fun verifiedPeriodsSurviveOffGapsLongerLimitsAndReopen() {
        val installed = MessengerSafetyPolicy().withSharedTimer(room, original)
        assertSame(installed, installed.withSharedTimer(room, original))
        val longer = installed.withSharedTimer(room, SharedTextTimer(second, 200L, ChatExpiry.Hour))
        val off = longer.withSharedTimer(room, SharedTextTimer("\$end", 300L, null))
        val next = off.withSharedTimer(room, SharedTextTimer("\$again", 500L, ChatExpiry.Day))
        val restored = MessengerSafetyPolicy.decode(next.encode())
        assertEquals(next, restored)
        assertNull(restored.sharedDeadline(room, 99))
        assertEquals(3_100L, restored.sharedDeadline(room, 100))
        assertEquals(3_199L, restored.sharedDeadline(room, 199))
        assertEquals(200L + ChatExpiry.Hour.millis, restored.sharedDeadline(room, 200))
        assertEquals(299L + ChatExpiry.Hour.millis, restored.sharedDeadline(room, 299))
        assertNull(restored.sharedDeadline(room, 300))
        assertNull(restored.sharedDeadline(room, 499))
        assertEquals(500L + ChatExpiry.Day.millis, restored.sharedDeadline(room, 500))
        assertNull(restored.sharedDeadline("!different:example.test", 110))
        assertEquals(0L, restored.sharedDeadline(room, Long.MAX_VALUE))
        assertThrows(IllegalArgumentException::class.java) { restored.withSharedTimer(room, original) }
        val priorFormat = MessengerSafetyPolicy.decode(installed.encode())
        assertEquals(3_198L, priorFormat.sharedDeadline(room, 198))
        assertNull(priorFormat.sharedDeadline(room, 99))
    }

    @Test fun malformedStoredPeriodsCannotEraseTimedRowsOrRestorePermanence() {
        val off = MessengerSafetyPolicy().withSharedTimer(room, original)
            .withSharedTimer(room, SharedTextTimer(second, 200L, null))
        for (value in listOf("[]", "[[100,201,3000]]", "[[100,100,3000]]", "[[100,200,0]]",
            "[[100,200,3001]]", "[[100,198,3000],[197,200,3000]]", "[[100,200,\"3000\"]]")) {
            val json = JSONObject(off.encode().decodeToString())
            json.getJSONObject("sharedPeriods").put(room, org.json.JSONArray(value))
            assertTrue(runCatching { MessengerSafetyPolicy.decode(json.toString().encodeToByteArray()) }.isFailure)
        }
    }

    @Test fun olderSendersAreCappedInBothDirectionsIncludingFilesAndLocalPrivateTimers() {
        val own = "@member:example.test"
        val direct = MessengerRoom(room, "Verified contact", creator, MessengerMembership.Joined, true, true)
        val group = direct.copy(isGroup = true, canReadHistory = true, peerId = null,
            members = listOf(creator, own).map { MessengerGroupMember(it, MessengerMembership.Joined, true) })
        val capped = MessengerSafetyPolicy().withSharedTimer(room, original)
            .withSharedTimer(room, SharedTextTimer(second, 200L, null))
        val local = requireNotNull(ChatExpiry.fromMillis(1_000L))
        val timers = IncomingTimers().change(room, local, 50).changeMedia(room, local, 50)
        val preexisting = MessengerMessage("\$message", creator, "Legacy reply", 110L, false,
            MessengerDelivery.Received, replyToId = "\$reply", edited = true)
        val media = MessengerAttachment(MessengerAttachmentKind.Image, "pic.jpg", "image/jpeg", 145L)
        for (chat in listOf(direct, group)) {
            for (row in listOf(preexisting, preexisting.copy(text = "", attachment = media))) {
                val sender = row.copy(own = true, sender = own, delivery = MessengerDelivery.Sent)
                for (copy in listOf(row, sender)) {
                    val limited = capped.messageDeadline(chat, copy, 1_200L)
                    assertEquals(3_110L, limited.expiresAt)
                    assertFalse(limited.canExportAttachment() || limited.canForward() || limited.eligibleForHistory())
                    assertEquals(1_110L, capped.messageDeadline(chat, copy.copy(expiresAt = 1_110L), 1_200L).expiresAt)
                    assertEquals(3_110L, capped.messageDeadline(chat, copy.copy(expiresAt = 5_110L), 1_200L).expiresAt)
                    assertTrue(MessengerState(messages = listOf(limited)).withoutExpiredTexts(3_110L).messages.isEmpty())
                }
                val stricter = capped.copy(incomingTimers = timers)
                assertEquals(1_110L, stricter.messageDeadline(chat, row, 1_200L).expiresAt)
                assertEquals(3_110L, stricter.messageDeadline(chat, sender, 1_200L).expiresAt)
            }
            val read = IncomingTimers().change(room, null, 50, afterReading = ChatExpiry.Hour)
            val waiting = capped.copy(incomingTimers = read).messageDeadline(chat, preexisting, 150)
            assertTrue(waiting.waitingForRead)
            assertEquals("", waiting.withoutPrivateBody().text)
            assertEquals(3_110L, waiting.expiresAt)
            val started = read.startReading(chat, listOf(waiting), 160L)
            assertEquals(3_110L, capped.copy(incomingTimers = started).messageDeadline(chat, waiting, 170L).expiresAt)
            assertNull(capped.messageDeadline(chat, preexisting.copy(callRecord = true), 150).expiresAt)
            assertNull(capped.messageDeadline(chat, preexisting.copy(timestampMillis = 200L), 500).expiresAt)
        }
    }

    @Test fun outboxHoldsOnAnySharedSettingChangeEvenIfThePersonalTimerIsTheSame() {
        val item = ScheduledText(UUID.randomUUID(), room, 1000L, "fixture", "members", short, 0L, sharedTimerId = ref)
        val bundled = unpackScheduled(packScheduled(listOf(item))).single()
        assertEquals(item, bundled)
        assertEquals(ScheduleAction.Send, bundled.action(1000L, true, 0L, ref))
        assertEquals(ScheduleAction.Hold, bundled.action(1000L, true, 0L, second))
        assertEquals(ScheduleAction.Hold, bundled.action(1000L, true, 0L, null))
        val earlier = item.copy(sharedTimerId = null)
        assertEquals(ScheduleAction.Hold, earlier.action(1000L, true, 0L, ref))
        assertEquals(ScheduleAction.Send, earlier.action(1000L, true, 0L))
    }
}
