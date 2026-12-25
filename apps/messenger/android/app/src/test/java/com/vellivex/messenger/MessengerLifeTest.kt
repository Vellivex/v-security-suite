package com.vellivex.messenger

import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class MessengerLifeTest {
    private val now = ZonedDateTime.parse("2026-12-25T10:00Z[Europe/London]")
    private val sample = MessengerMessage("event", "@friend:example.test", "Meet tomorrow at 4pm?",
        now.toInstant().toEpochMilli(), false, MessengerDelivery.Received)

    @Test fun allTenSwitchesRoundTripWithoutChangingOriginalOrder() {
        assertEquals(10, LifeModule.entries.size)
        var settings = LifeOptions()
        for (entry in LifeModule.entries.reversed()) {
            val changed = settings.toggle(entry)
            assertEquals(changed, LifeOptions.decode(changed.encode()))
            assertEquals(settings, changed.toggle(entry))
            settings = changed
        }
        assertEquals(10, settings.hidden.size)
        for (bad in listOf("", "1", "0|", "2|Today", "1|Today,Today", "1|Unknown", "1|Games,Tasks"))
            assertTrue(runCatching { LifeOptions.decode(bad.encodeToByteArray()) }.isFailure)
    }

    @Test fun suggestionRespectsRelativeDayAndLocalTimeAndNeverSetsAlarm() {
        assertEquals(DaySuggestion(DayKind.Appointment, now.plusDays(1).withHour(16).toInstant().toEpochMilli()),
            daySuggestion(sample.text, now))
        assertEquals(now.plusDays(3).withHour(0).toInstant().toEpochMilli(),
            daySuggestion("Monday at 12am", now)?.time)
        assertEquals(now.plusDays(1).withHour(12).toInstant().toEpochMilli(),
            daySuggestion("Tomorrow at 12pm", now)?.time)
        assertEquals(DayKind.Buy, daySuggestion("Buy bread please", now)?.kind)
        assertEquals(DayKind.Todo, daySuggestion("Remember to call", now)?.kind)
        assertEquals(DayKind.Alert, daySuggestion("Tuesday 16:30", now)?.kind)
        assertNull(daySuggestion("Hello", now))
        assertNull(dayFromMessage(DayKind.Alert, sample.text).alarm)
    }

    @Test fun pastMixedOrAmbiguousTimesRequireReview() {
        for (msg in listOf("tomorrow 8pm or 9pm", "meet 10am", "today 7am", "tomorrow at 16pm",
            "today or tomorrow at 11am", "tomorrow at 7", "Friday 24:00"))
            assertNull(msg, daySuggestion(msg, now)?.time)
        for (date in listOf("2026-03-28T12:00Z[Europe/London]", "2026-10-24T12:00+01:00[Europe/London]"))
            assertNull(daySuggestion("Meet tomorrow 01:30", ZonedDateTime.parse(date))?.time)
    }

    @Test fun privateEphemeralRemovedOrStructuredTextDoesNotBecomeAPlan() {
        assertTrue(sample.canBecomeDayItem())
        val card = TogetherCard(TogetherKind.Arm, "aa00112233445566", value = "150").body()
        assertTrue(isLifeActivity(card))
        assertFalse(isLifeActivity("Ordinary\nVX1 conversation"))
        listOf(sample.copy(text = card), sample.copy(text = "||secret||"), sample.copy(edited = true),
            sample.copy(expiresAt = 987654321L), sample.copy(waitingForRead = true), sample.copy(openedHere = true),
            sample.copy(forwarded = true), sample.copy(callRecord = true), sample.copy(text = "VCQR1|secret"),
            sample.copy(text = ""), sample.copy(openWindowMillis = 60L)).forEach { assertFalse(it.canBecomeDayItem()) }
    }

    @Test fun inactiveOrUnverifiedChatsStayOutsideThePicker() {
        val owner = "@me:example.test"
        val visible = MessengerRoom("!chat:example.test", "Day", sample.sender, MessengerMembership.Joined, true, true)
        val state = MessengerState(userId = owner, recovery = MessengerRecovery.Ready, rooms = listOf(visible,
            visible.copy(id = "a", archived = true), visible.copy(id = "b", encrypted = false),
            visible.copy(id = "c", contactKeyChanged = true), visible.copy(id = "d", peerVerified = false),
            visible.copy(id = "e", canPost = false), visible.copy(id = "f", selfNotes = true)))
        assertEquals(listOf(visible), state.lifeChats(owner))
        assertTrue(state.lifeChats("different").isEmpty())
        assertTrue(state.copy(recovery = MessengerRecovery.Checking).lifeChats(owner).isEmpty())
    }
}
