// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

internal enum class DaySection(val label: String) {
    All("My Day"), Today("Today"), Tasks("Tasks"), Shopping("Shopping"), Family("Family"), Memories("Memories")
}

internal data class DayCounts(
    val today: Int, val tasks: Int, val shopping: Int, val family: Int, val memories: Int,
)

internal fun DayItem.localDate(zone: ZoneId = ZoneId.systemDefault()): LocalDate =
    Instant.ofEpochMilli(time).atZone(zone).toLocalDate()

internal fun DayItem.onDate(date: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Boolean {
    if (kind.list) return false
    val origin = firstDay?.let(LocalDate::ofEpochDay) ?: localDate(zone)
    if (date == origin) return true
    if (kind == DayKind.Habit && (date.toEpochDay() in checkIns || !done && date >= origin)) return true
    if (date < origin || done) return false
    val gap = ChronoUnit.DAYS.between(origin, date)
    if (repeatDays > 0) return gap % repeatDays == 0L
    val months = repeatMonths.takeIf { it > 0 } ?: if (kind == DayKind.Birthday) 12 else return false
    val since = ChronoUnit.MONTHS.between(YearMonth.from(origin), YearMonth.from(date))
    val requested = monthDay.takeIf { it > 0 } ?: origin.dayOfMonth
    return since > 0 && since % months == 0L && date.dayOfMonth == minOf(requested, date.lengthOfMonth())
}

internal fun DayItem.inSection(section: DaySection, today: LocalDate, zone: ZoneId): Boolean = when (section) {
    DaySection.All -> true
    DaySection.Today -> onDate(today, zone)
    DaySection.Tasks -> kind == DayKind.Todo || kind == DayKind.Chore || kind == DayKind.Goal || kind == DayKind.Habit
    DaySection.Shopping -> kind == DayKind.Buy || kind == DayKind.Gifts || kind == DayKind.Wish || kind == DayKind.Packing
    DaySection.Family -> kind.family
    DaySection.Memories -> kind == DayKind.Memory
}

internal fun DayBook.dashboard(today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): DayCounts {
    fun pending(section: DaySection): Int = entries.filter { it.inSection(section, today, zone) && !it.complete }
        .sumOf { if (it.kind.list) it.rows.count { row -> !row.checked } else if (today.toEpochDay() in it.checkIns) 0 else 1 }
    return DayCounts(
        entries.count { it.onDate(today, zone) && !it.complete && today.toEpochDay() !in it.checkIns }, pending(DaySection.Tasks),
        pending(DaySection.Shopping), entries.count { it.kind.family }, entries.count { it.kind == DayKind.Memory }
    )
}

internal fun blankDay(
    kind: DayKind, date: LocalDate? = null, now: ZonedDateTime = ZonedDateTime.now(),
): DayItem {
    if (kind.list) return DayItem(kind)
    val base = now.plusMinutes(if (kind.canAlert && kind != DayKind.Diary) 30L else 0L).withSecond(0).withNano(0)
    val at = if (date != null) base.with(date) else base
    return DayItem(kind, time = at.toInstant().toEpochMilli())
}

// Only a caller-reviewed message may enter this path. Never schedule on import.
internal fun dayFromMessage(kind: DayKind, text: String): DayItem {
    val clean = text.replace("\r\n", "\n").filter {
        (!it.isISOControl() || it == '\n') && it !in "\u061c\u200e\u200f" &&
            it !in '\u2028'..'\u202e' && it !in '\u2066'..'\u2069' && it != '\uFFFD'
    }.trim()
    fun prefix(value: String, limit: Int): String {
        val part = value.take(limit)
        return (if (part.lastOrNull()?.isHighSurrogate() == true) part.dropLast(1) else part).trim()
    }
    val lines = clean.lines().map { it.replace('|', '·').trim() }.filter { it.isNotEmpty() }
    val title = prefix(lines.firstOrNull().orEmpty(), 100).takeIf { togetherLabel(it) } ?: kind.label
    return if (kind.list) blankDay(kind).copy(
        title = if (lines.size <= 1) title else kind.label,
        rows = lines.map { prefix(it.removePrefix("☐ ").removePrefix("☑ "), 100) }
            .filter { togetherLabel(it) && dayText(it) }.distinctBy { it.lowercase() }.take(40).map { DayRow(it) })
    else blankDay(kind).copy(title = title, note = if (title == clean) "" else prefix(clean, 2400))
}

internal fun DayItem.habitStreak(today: LocalDate): Int {
    if (kind != DayKind.Habit) return 0
    val end = today.toEpochDay()
    val eligible = checkIns.filter { it <= end }.asReversed()
    if (eligible.isEmpty() || end - eligible.first() > 1L) return 0
    var expected = eligible.first()
    return eligible.takeWhile { it == expected-- }.size
}

internal fun DayItem.toggleCheckIn(date: LocalDate): DayItem {
    require(kind == DayKind.Habit && !done)
    val stamp = date.toEpochDay()
    val marks = if (stamp in checkIns) checkIns - stamp else (checkIns + stamp).sorted().takeLast(366)
    return copy(checkIns = marks)
}

// Use the occurrence on the selected day (or the next calendar date) in
// agenda rows. The saved time may point at a future alert or a past start date.
internal fun DayItem.calendarTime(from: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long {
    if (!repeats || kind == DayKind.Habit || done) return time
    val origin = firstDay?.let(LocalDate::ofEpochDay) ?: localDate(zone)
    val date = maxOf(from, origin)
    val next = if (repeatDays > 0) {
        val elapsed = ChronoUnit.DAYS.between(origin, date)
        val count = (elapsed + repeatDays - 1L) / repeatDays
        origin.plusDays(count * repeatDays)
    } else {
        val start = YearMonth.from(origin)
        val elapsed = ChronoUnit.MONTHS.between(start, YearMonth.from(date))
        val requested = monthDay.takeIf { it > 0 } ?: origin.dayOfMonth
        fun candidate(n: Long): LocalDate {
            val month = start.plusMonths(n * repeatMonths)
            return month.atDay(requested.coerceAtMost(month.lengthOfMonth()))
        }
        val count = elapsed / repeatMonths
        candidate(count).takeIf { it >= date } ?: candidate(count + 1)
    }
    val clock = if (clockMinute < 0) Instant.ofEpochMilli(time).atZone(zone).toLocalTime()
        else LocalTime.of(clockMinute / 60, clockMinute % 60)
    return next.atTime(clock).atZone(zone).toInstant().toEpochMilli()
}

internal fun DayItem.agendaLine(
    today: LocalDate, zone: ZoneId = ZoneId.systemDefault(), selected: LocalDate? = null,
): String {
    if (kind.list) return summary
    val date = localDate(zone)
    return when (kind) {
        DayKind.Countdown, DayKind.Holiday, DayKind.Birthday -> {
            val event = if (kind == DayKind.Birthday && selected != null && onDate(selected, zone)) selected
            else if (kind == DayKind.Birthday && date < today && !done) {
                fun birthday(year: Int): LocalDate {
                    val month = YearMonth.of(year, date.month)
                    return month.atDay((monthDay.takeIf { it > 0 } ?: date.dayOfMonth).coerceAtMost(month.lengthOfMonth()))
                }
                val target = birthday(today.year)
                if (target >= today) target else birthday(today.year + 1)
            } else date
            val days = ChronoUnit.DAYS.between(today, event)
            val count = when {
                days == 0L -> "Today"
                days == 1L -> "Tomorrow"
                days > 1L -> "$days days to go"
                days == -1L -> "Yesterday"
                else -> (-days).toString() + " days ago"
            }
            count + " · " + event.format(DateTimeFormatter.ofPattern("d MMM yyyy"))
        }
        DayKind.Habit -> {
            val n = habitStreak(today)
            val status = if (today.toEpochDay() in checkIns) "Checked in" else "Check in"
            status + " · " + if (n == 1) "1 day in a row" else "$n days in a row"
        }
        DayKind.Notebook, DayKind.Recipe, DayKind.Memory -> date.format(DateTimeFormatter.ofPattern("d MMM yyyy"))
        else -> localStamp(calendarTime(selected ?: today, zone), zone)
    }
}

internal fun DayItem.repeatLabel(): String = when {
    repeatDays == 1 -> "Daily"
    repeatDays == 7 -> "Weekly"
    repeatDays > 0 -> "Every $repeatDays days"
    repeatMonths == 1 -> "Monthly"
    repeatMonths == 12 -> "Yearly"
    repeatMonths > 0 -> "Every $repeatMonths months"
    else -> "Once"
}

internal fun DayItem.withRepeat(days: Int = 0, months: Int = 0) =
    copy(repeatDays = days, repeatMonths = months, clockMinute = -1, monthDay = 0, firstDay = null)

// Saving a calendar series and requesting device notifications are independent.
// An imported card comes in without any alarm or repeat metadata. Reuse only the
// same item's job when its due time is unchanged.
internal fun DayItem.withSchedule(
    initial: DayItem, notify: Boolean, now: Long, zone: ZoneId = ZoneId.systemDefault(),
): DayItem {
    require(initial.id == id && initial.kind == kind)
    if (done || !kind.canAlert) return noAlarm()
    val whenDue = if (notify) nextBirthday(now, zone) else time
    val original = Instant.ofEpochMilli(time).atZone(zone)
    val months = if (kind == DayKind.Birthday) 12 else repeatMonths
    val days = if (kind == DayKind.Birthday) 0 else repeatDays
    val recurring = days != 0 || months != 0
    val workId = if (!notify) null else initial.alarm?.takeIf { initial.time == whenDue }
        ?: java.util.UUID.randomUUID().toString()
    return copy(
        alarm = workId, time = whenDue, repeatDays = days, repeatMonths = months,
        firstDay = if (recurring) firstDay ?: original.toLocalDate().toEpochDay() else null,
        monthDay = if (months == 0) 0 else monthDay.takeIf { it > 0 } ?: original.dayOfMonth,
        clockMinute = if (!recurring) -1 else clockMinute.takeIf { it >= 0 } ?: (original.hour * 60 + original.minute),
    )
}

// Suggest the next date without arming a job or changing the saved item.
internal fun DayItem.nextBirthday(now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
    if (kind != DayKind.Birthday || time > now) return time
    val origin = Instant.ofEpochMilli(time).atZone(zone)
    val year = Instant.ofEpochMilli(now).atZone(zone).year
    fun birthday(target: Int): ZonedDateTime {
        val month = YearMonth.of(target, origin.month)
        val day = (monthDay.takeIf { it > 0 } ?: origin.dayOfMonth).coerceAtMost(month.lengthOfMonth())
        return month.atDay(day).atTime(origin.toLocalTime()).atZone(zone)
    }
    val next = birthday(year)
    return (if (next.toInstant().toEpochMilli() > now) next else birthday(year + 1)).toInstant().toEpochMilli()
}

internal fun DayItem.cloneFor(target: DayKind, date: LocalDate = LocalDate.now()): DayItem? {
    if (kind.list && target == DayKind.Alert)
        return blankDay(target).copy(title = title)
    if (kind == DayKind.Recipe && target == DayKind.Buy) {
        val rows = note.lineSequence().takeWhile { it.isNotBlank() }
            .map { it.trim().removePrefix("• ").removePrefix("- ").trim() }
            .map { DayRow(it) }.toList()
        if (!validDayRows(rows)) return null
        return DayItem(kind = target, title = title, rows = rows)
    }
    val allowed = when (kind) {
        DayKind.Recipe -> target == DayKind.Meal
        DayKind.Holiday -> target == DayKind.Packing || target == DayKind.Countdown
        DayKind.Notebook -> target == DayKind.Notebook
        else -> false
    }
    if (!allowed) return null
    var item = blankDay(target, date).copy(title = title)
    if (target == DayKind.Countdown) item = item.copy(time = time)
    if (target == DayKind.Meal) item = item.copy(note = note, time = date.atTime(LocalTime.of(18, 0))
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
    return item
}

internal fun DayItem.matches(query: String): Boolean = title.contains(query, true) || note.contains(query, true) ||
    rows.any { it.label.contains(query, true) || it.assignee.contains(query, true) }

internal fun DayItem.reuseRows() = newCopy().copy(rows = rows.map { it.copy(checked = false, assignee = "") })

internal fun dayCalendarGrid(anchor: LocalDate, month: Boolean): List<List<LocalDate>> {
    val start = if (month) anchor.withDayOfMonth(1) else anchor
    val lead = start.dayOfWeek.value - 1
    val first = start.minusDays(lead.toLong())
    val weeks = if (month) (lead + start.lengthOfMonth() + 6) / 7 else 1
    return List(weeks) { week -> List(7) { day -> first.plusDays((7 * week + day).toLong()) } }
}

// Personal route validation is independent of the Android picker.
internal class DayPhotoTarget(
    private val owner: String, private val store: String, val existingId: String?,
    val date: Long, private val requested: Long,
) {
    fun accepts(currentOwner: String, currentStore: String?, now: Long): Boolean =
        currentOwner == owner && currentStore == store && now - requested in 0L..299_999L
    override fun toString() = "DayPhotoTarget(private)"
}
