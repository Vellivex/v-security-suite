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
