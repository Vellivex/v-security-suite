// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerDayPlannerTest {
    private val zone = ZoneId.of("Europe/London")
    private val key = "ab00112233445566"
    private val day = LocalDate.of(2027, 1, 31)
    private val rows = listOf(DayRow("Flowers", true, "Ari"), DayRow("Table"))
    private fun millis(date: LocalDate, hour: Int = 9, minute: Int = 0) =
        date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    private fun dateAt(ms: Long) = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), zone)
    private fun entry(kind: DayKind, date: LocalDate = day) = DayItem(kind,
        title = kind.label, rows = if (kind.list) rows else emptyList(), time = if (kind.list) 0L else millis(date))
    private fun series(kind: DayKind, date: LocalDate, days: Int = 0, months: Int = 0): DayItem {
        val item = entry(kind, date).withRepeat(days, months)
        return item.withSchedule(item, true, millis(date.minusDays(1)), zone)
    }

    @Test fun eachTypeRoundTripsWithExplicitSharingRules() {
        val entries = DayKind.entries.map { entry(it) }
        val book = DayBook(entries)
        assertEquals(book, DayBook.decode(book.encode()))
        for (item in entries) {
            val post = item.forChat(key, zone)
            if (item.kind == DayKind.Habit || item.kind == DayKind.Memory) {
                assertNull(post)
                assertNull(dayPost(DayPost(item.kind, key, item.title, moment = "2027-01-31T09:00:00Z").text()))
            } else {
                val wire = requireNotNull(post).text()
                assertEquals(item.kind, dayPost(wire)?.kind)
                val local = requireNotNull(dayPost(wire)).localCopy()
                assertNotEquals(item.id, local.id)
                assertEquals(item, local.copy(id = item.id))
            }
        }
    }

    @Test fun oldTwoColumnRowsStillOpenAndInvalidDataFailsClosed() {
        val old = DayBook(listOf(entry(DayKind.Todo).copy(rows = listOf(DayRow("Call", true)))))
        val v1 = JSONObject(old.encode().decodeToString()).put("version", 1)
        assertEquals(old, DayBook.decode(v1.toString().encodeToByteArray()))
        val rows = v1.getJSONArray("entries").getJSONObject(0).getJSONArray("rows")
        rows.getJSONArray(0).put("Ari").put("extra")
        assertTrue(runCatching { DayBook.decode(v1.toString().encodeToByteArray()) }.isFailure)
        assertTrue(runCatching { DayBook(List(501) { entry(DayKind.Meal) }) }.isFailure)
        assertFalse(entry(DayKind.Appointment).copy(title = "Bad\ud800").valid())
        assertFalse(entry(DayKind.Appointment).copy(note = "Bad\udfff").valid())
        assertFalse(entry(DayKind.Notebook).copy(alarm = UUID.randomUUID().toString()).valid())
        assertFalse(entry(DayKind.Meal).copy(checkIns = listOf(1L)).valid())
        assertFalse(entry(DayKind.Todo).copy(firstDay = 1L).valid())
    }

    @Test fun assignmentsAreVisibleReviewedAndMergeOneRowAtATime() {
        val item = entry(DayKind.Chore)
        val post = requireNotNull(item.forChat(key))
        assertTrue(post.text().contains("☑ Flowers\n↳ For Ari"))
        assertTrue(item.matches("ari"))
        assertFalse(item.toString().contains("Flowers"))
        assertFalse(item.rows.toString().contains("Ari"))
        val original = SharedDay("one", post, setOf("one"))
        val tick = requireNotNull(original.changes(listOf(rows[0], rows[1].copy(checked = true))))
        val assign = requireNotNull(original.changes(listOf(rows[0].copy(assignee = "Rowan"), rows[1])))
        assertFalse(tick.text().contains("Ari"))
        assertFalse(assign.text().contains("Table"))
        val messages = listOf(post, tick, assign).mapIndexed { i, card ->
            MessengerMessage("id$i", "author$i", card.text(), i.toLong(), false, MessengerDelivery.Received)
        }
        val final = sharedDays(messages).single().current
        assertEquals(listOf(rows[0].copy(assignee = "Rowan"), rows[1].copy(checked = true)), final.rows)
        assertEquals("Ari", item.rows[0].assignee)
        val recycled = item.reuseRows()
        assertNotEquals(item.id, recycled.id)
        assertTrue(recycled.rows.all { !it.checked && it.assignee.isEmpty() })
        assertNull(dayPost(post.text().replace("For Ari", "For Ari\n↳ For X")))
        assertNull(dayPost(post.text().replace("For Ari", "For ")))
        for (bad in listOf("A\nB", "A\u202eB", "A|B", "A".repeat(41), " A", "\ud800")) {
            assertFalse(validDayRows(listOf(rows.first().copy(assignee = bad))))
        }
        assertNull(entry(DayKind.Diary).copy(note = "Entry\nVP1 ab00112233445566").forChat(key))
    }

    @Test fun monthlyRecurrenceClipsTemporarilyAndSkipsMissedAlerts() {
        val jan = series(DayKind.Appointment, day, months = 1)
        val feb = requireNotNull(jan.nextOccurrence(jan.time, zone))
        val march = requireNotNull(feb.nextOccurrence(feb.time, zone))
        assertEquals(day.plusMonths(1), feb.localDate(zone))
        assertEquals(day.plusMonths(2), march.localDate(zone))
        assertEquals(31, march.monthDay)
        assertTrue(march.onDate(day, zone))
        assertTrue(march.onDate(day.plusMonths(1), zone))
        assertTrue(march.onDate(day.plusMonths(13), zone))
        assertFalse(march.onDate(day.plusMonths(13).minusDays(1), zone))
        val late = requireNotNull(march.nextOccurrence(millis(day.plusMonths(121)), zone))
        assertEquals(day.plusMonths(122), late.localDate(zone))
        assertNotEquals(march.alarm, late.alarm)
        assertNull(march.nextOccurrence(march.time - 1, zone))
        assertFalse(march.shouldNotify(UUID.fromString(requireNotNull(jan.alarm)), march.time))
        val local = requireNotNull(march.forChat(key, zone)).localCopy()
        assertNull(local.firstDay)
        assertFalse(local.repeats)
        assertNull(local.alarm)
        assertEquals(march, DayBook.decode(DayBook(listOf(march)).encode()).entries.single())
    }

    @Test fun leapDayReturnsAfterNonLeapBirthday() {
        val leap = LocalDate.of(2024, 2, 29)
        val item = entry(DayKind.Birthday, leap)
        val next = item.withSchedule(item, true, millis(day), zone)
        assertEquals(LocalDate.of(2027, 2, 28), next.localDate(zone))
        val later = requireNotNull(next.nextOccurrence(next.time, zone))
        assertEquals(LocalDate.of(2028, 2, 29), later.localDate(zone))
        assertTrue(next.onDate(leap.plusYears(4), zone))
        assertTrue(next.agendaLine(leap.plusYears(4).minusDays(1), zone).startsWith("Tomorrow"))
        assertFalse(next.onDate(leap.plusYears(4).minusDays(1), zone))
        assertEquals(12, next.repeatMonths)
    }

    @Test fun skippedLocalHourDoesNotPermanentlyMoveReminder() {
        val start = LocalDate.of(2027, 3, 27)
        val initial = entry(DayKind.Alert, start).copy(time = millis(start, 1, 30)).withRepeat(days = 1)
        val scheduled = initial.withSchedule(initial, true, millis(day), zone)
        val spring = requireNotNull(scheduled.nextOccurrence(scheduled.time, zone))
        val after = requireNotNull(spring.nextOccurrence(spring.time, zone))
        assertEquals(start.plusDays(1).atTime(2, 30), dateAt(spring.time))
        assertEquals(start.plusDays(2).atTime(1, 30), dateAt(after.time))
    }

    @Test fun repeatingCalendarDatesDoNotNeedNotifications() {
        val initial = entry(DayKind.Meal).withRepeat(days = 10)
        val calendar = initial.withSchedule(initial, false, millis(day), zone)
        assertTrue(calendar.valid())
        assertNull(calendar.alarm)
        assertNull(calendar.nextOccurrence(calendar.time, zone))
        assertTrue(calendar.onDate(day.plusDays(30), zone))
        assertFalse(calendar.onDate(day.plusDays(31), zone))
        assertFalse(calendar.onDate(day.minusDays(10), zone))
        val alert = calendar.withSchedule(calendar, true, millis(day.minusDays(1)), zone)
        assertNotNull(alert.alarm)
        assertEquals(alert.alarm, alert.withSchedule(alert, true, millis(day.minusDays(1)), zone).alarm)
        assertNotEquals(alert.alarm, alert.copy(time = alert.time + 1L).withSchedule(alert, true, millis(day), zone).alarm)
        assertEquals(calendar, alert.withSchedule(alert, false, millis(day), zone))
        assertFalse(calendar.copy(repeatMonths = 2).valid())
        assertFalse(calendar.copy(clockMinute = 1440).valid())
        assertFalse(calendar.withRepeat(months = 121).valid())
        assertFalse(calendar.withRepeat(days = 3651).valid())
        assertFalse(calendar.copy(done = true).valid())
    }

    @Test fun calendarStartsOnMondayAndCoversEveryMonthCompletely() {
        for (n in 0..60) {
            val date = day.plusMonths(n.toLong())
            val month = YearMonth.from(date)
            val grid = dayCalendarGrid(date, true)
            assertTrue(grid.size in 4..6)
            assertTrue(grid.all { it.size == 7 && it.first().dayOfWeek == DayOfWeek.MONDAY })
            assertEquals(month.lengthOfMonth(), grid.flatten().count { YearMonth.from(it) == month })
            assertTrue(dayCalendarGrid(date, false).single().contains(date))
        }
    }

    @Test fun habitStreakIsCorrectedAndBounded() {
        val start = day.minusDays(400)
        var item = entry(DayKind.Habit, start)
        for (n in 0..400) item = item.toggleCheckIn(start.plusDays(n.toLong()))
        assertEquals(366, item.checkIns.size)
        assertEquals(366, item.habitStreak(day))
        assertEquals(366, item.habitStreak(day.plusDays(1)))
        assertEquals(0, item.habitStreak(day.plusDays(2)))
        assertEquals(1, item.toggleCheckIn(day.minusDays(1)).habitStreak(day))
        assertEquals(item, item.toggleCheckIn(day).toggleCheckIn(day))
        assertTrue(item.newCopy().checkIns.isEmpty())
        assertFalse(item.copy(checkIns = listOf(0L,0L)).valid())
        assertFalse(item.copy(checkIns = listOf(3L,2L)).valid())
        assertFalse(item.copy(checkIns = List(367) { it.toLong() }).valid())
        assertEquals(item, DayBook.decode(DayBook(listOf(item)).encode()).entries.single())
    }

    @Test fun dashboardCountsOutstandingRowsAndDailyCheckIns() {
        val habit = series(DayKind.Habit, day, days = 1)
        val tomorrow = requireNotNull(habit.nextOccurrence(habit.time, zone))
        assertTrue(tomorrow.onDate(day, zone))
        val book = DayBook(listOf(entry(DayKind.Todo), entry(DayKind.Buy), entry(DayKind.Appointment),
            entry(DayKind.Chore), entry(DayKind.Holiday,day.plusDays(2)), entry(DayKind.Memory, day.minusDays(2)), tomorrow))
        assertEquals(DayCounts(2,3,1,3,1), book.dashboard(day, zone))
        val checked = book.updating(tomorrow, tomorrow.toggleCheckIn(day))
        assertEquals(DayCounts(1,2,1,3,1), checked.dashboard(day, zone))
    }

    @Test fun messageCopiesAreCleanBoundedAndHaveNoJobs() {
        val task = dayFromMessage(DayKind.Todo, "☐ Tea\r\nTEA\n\u202eToast\nCoffee|Milk")
        assertEquals(listOf("Tea", "Toast", "Coffee·Milk"), task.rows.map { it.label })
        assertTrue(task.valid())
        assertNull(task.alarm)
        val reminder = dayFromMessage(DayKind.Alert, "x".repeat(99) + "🌿\nSecond line")
        assertEquals("x".repeat(99), reminder.title)
        assertTrue(reminder.note.contains("Second line"))
        assertTrue(reminder.valid())
        assertNull(reminder.alarm)
        assertEquals(40,dayFromMessage(DayKind.Buy,(1..60).joinToString("\n")).rows.size)
    }

    @Test fun privateRecipeAndTripActionsCreateReviewableIndependentDrafts() {
        val recipe = entry(DayKind.Recipe).copy(note = "• Rice\n- Water\n\nBoil until ready")
        val buy = requireNotNull(recipe.cloneFor(DayKind.Buy))
        assertEquals(listOf("Rice", "Water"), buy.rows.map { it.label })
        assertTrue(buy.valid())
        assertNotEquals(recipe.id, buy.id)
        val meal = requireNotNull(recipe.cloneFor(DayKind.Meal, day))
        assertEquals(day, meal.localDate())
        assertEquals(recipe.note, meal.note)
        assertNull(meal.alarm)
        assertNull(recipe.copy(note = "Milk\nmilk").cloneFor(DayKind.Buy))
        val trip = entry(DayKind.Holiday).copy(note = "Private itinerary")
        val countdown = requireNotNull(trip.cloneFor(DayKind.Countdown))
        assertEquals(trip.time, countdown.time)
        assertTrue(countdown.note.isEmpty())
        assertTrue(countdown.agendaLine(day.minusDays(5), zone).startsWith("5 days"))
        assertEquals(trip.title, trip.cloneFor(DayKind.Packing)?.title)
        val notebook = entry(DayKind.Notebook).copy(note = "First page")
        val page = requireNotNull(notebook.cloneFor(DayKind.Notebook))
        assertEquals(notebook.title, page.title)
        assertTrue(page.note.isEmpty())
        assertNull(notebook.cloneFor(DayKind.Buy))
    }

    @Test fun memoryPreviewsHaveIndependentSizeAndTypeLimits() {
        val data = ByteArray(DAY_PHOTO_MAX)
        data[0] = -1
        data[1] = 0xd8.toByte()
        data[data.lastIndex - 1] = -1
        data[data.lastIndex] = 0xd9.toByte()
        val preview = Base64.getEncoder().encodeToString(data)
        val item = entry(DayKind.Memory).copy(photo = preview)
        assertTrue(item.valid())
        assertNull(item.forChat(key))
        assertFalse(item.toString().contains(preview))
        assertEquals(item, DayBook.decode(DayBook(listOf(item)).encode()).entries.single())
        assertFalse(entry(DayKind.Appointment).copy(photo = preview).valid())
        assertFalse(item.copy(photo = "not an image").valid())
        assertFalse(item.copy(photo = preview + preview).valid())
        assertTrue(runCatching { DayBook(List(14) { item.newCopy() }) }.isFailure)
    }

    @Test fun pickerTargetExpiresAndRejectsAnotherAccountOrStore() {
        val route = DayPhotoTarget("owner", "store", "entry", millis(day), 600L)
        assertTrue(route.accepts("owner", "store", 600L))
        assertTrue(route.accepts("owner", "store", 300_599L))
        assertFalse(route.accepts("owner", "store", 300_600L))
        assertFalse(route.accepts("owner", "store", 599L))
        assertFalse(route.accepts("other", "store", 605L))
        assertFalse(route.accepts("owner", "other", 605L))
        assertFalse(route.accepts("owner", null, 605L))
        assertFalse(route.toString().contains("owner"))
    }

    @Test fun agendaUsesVisibleDateForAlertsAndCalendarOnlyRepeats() {
        val january = series(DayKind.Appointment,day,months = 1)
        val february = requireNotNull(january.nextOccurrence(january.time,zone))
        assertEquals(millis(day), february.calendarTime(day, zone))
        assertEquals("Sun 31 Jan 2027, 09:00 +00:00", february.agendaLine(day, zone, day))
        val spring = january.copy(alarm = null)
        assertEquals(millis(day.plusMonths(2)), spring.calendarTime(day.plusMonths(1).plusDays(1),zone))
        val meal = series(DayKind.Meal, day, days = 14).copy(alarm = null)
        assertEquals(millis(day.plusDays(28)), meal.calendarTime(day.plusDays(15), zone))
        val list = entry(DayKind.Todo)
        val prompt = requireNotNull(list.cloneFor(DayKind.Alert))
        assertEquals(list.title, prompt.title)
        assertTrue(prompt.rows.isEmpty() && prompt.note.isEmpty())
        assertNull(prompt.alarm)
        assertNotEquals(list.id, prompt.id)
    }

    @Test fun historicalBirthdayCanBeSavedWithoutArmingAnOldDate() {
        val original = entry(DayKind.Birthday, LocalDate.of(1952, 2, 29))
        val birthday = original.withSchedule(original, false, millis(day), zone)
        assertTrue(birthday.valid())
        assertNull(birthday.alarm)
        assertTrue(birthday.onDate(LocalDate.of(2027, 2, 28), zone))
        assertTrue(birthday.onDate(LocalDate.of(2028, 2, 29), zone))
        assertEquals(birthday, DayBook.decode(DayBook(listOf(birthday)).encode()).entries.single())
        val reminder = birthday.withSchedule(birthday, true, millis(day), zone)
        assertTrue(reminder.valid())
        assertEquals(LocalDate.of(2027, 2, 28), reminder.localDate(zone))
        assertTrue(reminder.time > millis(day))
        assertFalse(original.copy(alarm = UUID.randomUUID().toString()).valid())
        assertFalse(original.copy(kind = DayKind.Alert).valid())
        assertTrue(entry(DayKind.Birthday, LocalDate.of(1900, 1, 1)).valid())
    }
}
