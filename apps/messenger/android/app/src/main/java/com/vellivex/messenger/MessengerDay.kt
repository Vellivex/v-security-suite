// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal enum class DayKind(val label: String, val list: Boolean = false) {
    Todo("To-do", true), Buy("Shopping", true), Alert("Reminder"), Diary("Diary"),
    Appointment("Appointment"), Birthday("Birthday"), Countdown("Countdown"),
    Habit("Habit"), Goal("Goal", true), Notebook("Notebook"),
    Chore("Chores", true), Meal("Meal plan"), Recipe("Recipe"), Holiday("Holiday"),
    Packing("Packing", true), Gifts("Gift list", true), Wish("Wish list", true), Memory("Photo memory");

    val family get() = this in setOf(Birthday, Chore, Meal, Recipe, Holiday, Packing, Gifts, Wish, Memory)
    val canRepeat get() = this == Alert || this == Appointment || this == Birthday || this == Habit || this == Meal
    val canAlert get() = !list && this != Memory && this != Notebook && this != Recipe
    val canShare get() = this != Memory && this != Habit
}

internal data class DayRow(val label: String, val checked: Boolean = false, val assignee: String = "") {
    fun display() = (if (checked) "☑ " else "☐ ") + label + if (assignee.isEmpty()) "" else "\n↳ For " + assignee
    override fun toString() = "DayRow(private)"
}

internal data class DayItem(
    val kind: DayKind,
    val id: String = UUID.randomUUID().toString(),
    val title: String = "",
    val rows: List<DayRow> = emptyList(),
    val note: String = "",
    val time: Long = 0L,
    val alarm: String? = null,
    val done: Boolean = false,
    val repeatDays: Int = 0,
    val repeatMonths: Int = 0,
    // Keep the requested day even when a February occurrence had to be clipped.
    val monthDay: Int = 0,
    val clockMinute: Int = -1,
    val checkIns: List<Long> = emptyList(),
    val photo: String = "",
    // The first date stays on the calendar as the next local alert advances.
    val firstDay: Long? = null,
) {
    val repeats get() = repeatDays > 0 || repeatMonths > 0
    val complete get() = if (kind.list) rows.isNotEmpty() && rows.all { it.checked } else done
    val summary get() = if (kind.list) rows.count { it.checked }.toString() + " of " + rows.size + " done"
        else localStamp(time)

    fun valid(): Boolean = runCatching {
        // A birthday can predate the Unix epoch. Allow the Android picker’s
        // full range back to 1900, with one day of offset at either edge.
        val firstAllowedDay = if (kind == DayKind.Birthday) -25_568L else -1L
        val firstAllowedTime = if (kind == DayKind.Birthday) firstAllowedDay * 86_400_000L else 1L
        UUID.fromString(id).toString() == id && togetherLabel(title) && dayText(title) &&
            repeatDays in 0..3650 && repeatMonths in 0..120 && (repeatDays == 0 || repeatMonths == 0) &&
            monthDay in 0..31 && (repeatMonths > 0 || monthDay == 0) &&
            clockMinute in -1..1439 && (repeats || clockMinute == -1) &&
            (!repeats || kind.canRepeat && !done) &&
            (firstDay == null || repeats && firstDay in firstAllowedDay..2_932_897L) &&
            (alarm == null || (UUID.fromString(alarm).toString() == alarm && kind.canAlert && !done && time > 0L)) &&
            (checkIns.isEmpty() || (kind == DayKind.Habit && checkIns.size <= 366 &&
                checkIns.all { it in -1..2_932_896 } && checkIns.zipWithNext().all { (a,b) -> a < b })) &&
            (photo.isEmpty() || (kind == DayKind.Memory && validDayPhoto(photo))) &&
            if (kind.list) !done && time == 0L && note.isEmpty() && validDayRows(rows)
            else rows.isEmpty() && time in firstAllowedTime..253402300799999L &&
                note.length <= 2400 && note == note.trim() && dayText(note) && note.none {
                    (it.isISOControl() && it != '\n') || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
                }
    }.getOrDefault(false)

    fun noAlarm() = copy(alarm = null, repeatDays = 0, repeatMonths = 0, monthDay = 0, clockMinute = -1, firstDay = null)
    fun newCopy() = noAlarm().copy(id = UUID.randomUUID().toString(), done = false, checkIns = emptyList())
    override fun toString() = "DayItem(private)"
}

// Never persist an unpaired surrogate or permit text encoding to change an accepted record.
internal fun dayText(value: String) = value.codePoints().noneMatch { it in 0xd800..0xdfff }

internal fun validDayRows(rows: List<DayRow>): Boolean = rows.size in 1..40 &&
    rows.all {
        togetherLabel(it.label) && dayText(it.label) &&
            (it.assignee.isEmpty() || it.assignee.length <= 40 && togetherLabel(it.assignee) && dayText(it.assignee))
    } && rows.map { it.label.lowercase() }.distinct().size == rows.size

// Local preview JPEGs are capped separately so dates and lists retain storage.
internal const val DAY_PHOTO_MAX = 32 * 1024
internal const val DAY_ALBUM_MAX = 512 * 1024
private fun validDayPhoto(value: String): Boolean {
    if (value.length !in 8..(DAY_PHOTO_MAX * 4 / 3 + 4)) return false
    val data = java.util.Base64.getDecoder().decode(value)
    return try {
        data.size in 4..DAY_PHOTO_MAX && data[0] == 0xff.toByte() && data[1] == 0xd8.toByte() &&
            data[data.size - 2] == 0xff.toByte() && data.last() == 0xd9.toByte()
    } finally { data.fill(0) }
}

internal data class DayBook(val entries: List<DayItem> = emptyList()) {
    init {
        require(entries.size <= 500 && entries.all { it.valid() })
        require(entries.distinctBy { it.id }.size == entries.size)
        require(entries.sumOf { it.photo.length } <= DAY_ALBUM_MAX)
        val alarms = entries.mapNotNull { it.alarm }
        require(alarms.toSet().size == alarms.size)
    }

    fun updating(before: DayItem?, after: DayItem?): DayBook {
        require(before != null || after != null)
        if (before != null) require(entries.single { it.id == before.id } == before)
        if (after != null) require(after.kind == (before?.kind ?: after.kind) && (before == null || before.id == after.id))
        return DayBook(listOfNotNull(after) + entries.filterNot { it.id == before?.id })
    }

    fun encode(): ByteArray {
        val list = JSONArray()
        entries.forEach { item ->
            val rows = JSONArray()
            item.rows.forEach { row ->
                rows.put(JSONArray().put(row.label).put(row.checked).also { if (row.assignee.isNotEmpty()) it.put(row.assignee) })
            }
            list.put(JSONObject().put("kind", item.kind.name).put("id", item.id).put("title", item.title)
                .put("rows", rows).put("note", item.note).put("time", item.time)
                .put("alarm", item.alarm.orEmpty()).put("done", item.done).put("repeat", item.repeatDays)
                .apply {
                    if (item.firstDay != null) put("firstDay", item.firstDay)
                    if (item.repeatMonths != 0) put("months", item.repeatMonths)
                    if (item.monthDay != 0) put("day", item.monthDay)
                    if (item.clockMinute >= 0) put("minute", item.clockMinute)
                    if (item.checkIns.isNotEmpty()) put("checks", JSONArray().also { a -> item.checkIns.forEach { a.put(it) } })
                    if (item.photo.isNotEmpty()) put("jpeg", item.photo)
                })
        }
        return JSONObject().put("version", 2).put("entries", list).toString().encodeToByteArray()
            .also { require(it.size <= 1024 * 1024) }
    }

    override fun toString() = "DayBook(private)"
    companion object {
        fun decode(data: ByteArray): DayBook {
            require(data.size in 1..1024 * 1024)
            val json = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
            require(json.getInt("version") in 1..2)
            val list = json.getJSONArray("entries")
            require(list.length() <= 500)
            return DayBook(List(list.length()) { i ->
                val v = list.getJSONObject(i)
                val rows = v.getJSONArray("rows")
                require(rows.length() <= 40)
                val days = if (v.has("checks")) v.getJSONArray("checks") else JSONArray()
                require(days.length() <= 366)
                DayItem(DayKind.valueOf(v.getString("kind")), v.getString("id"), v.getString("title"),
                    List(rows.length()) { n ->
                        val r = rows.getJSONArray(n)
                        require(r.length() in 2..3)
                        DayRow(r.get(0) as String, r.get(1) as Boolean, if (r.length() == 2) "" else r.get(2) as String)
                    }, v.getString("note"), v.getLong("time"), v.getString("alarm").ifEmpty { null },
                    v.get("done") as Boolean, v.optInt("repeat", 0), v.optInt("months", 0), v.optInt("day", 0),
                    v.optInt("minute", -1), List(days.length()) { n -> days.getLong(n) }, v.optString("jpeg", ""),
                    if (v.has("firstDay")) v.getLong("firstDay") else null)
            })
        }
    }
}

internal fun DayItem.shouldNotify(job: UUID, now: Long): Boolean =
    kind.canAlert && alarm == job.toString() && !done && time in 1..now

// Move forward by wall-clock dates. Skip missed alerts and never fire a backlog.
internal fun DayItem.nextOccurrence(now: Long, zone: ZoneId = ZoneId.systemDefault()): DayItem? {
    if (!valid() || alarm == null || !repeats || time > now || now > 253402300799999L) return null
    val at = Instant.ofEpochMilli(time).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val clock = if (clockMinute >= 0) java.time.LocalTime.of(clockMinute / 60, clockMinute % 60) else at.toLocalTime()
    val anchor = if (repeatMonths == 0) 0 else monthDay.takeIf { it > 0 } ?: at.dayOfMonth
    fun target(offset: Long): Long {
        val date = if (repeatDays > 0) at.toLocalDate().plusDays(offset * repeatDays) else {
            val month = java.time.YearMonth.from(at).plusMonths(offset * repeatMonths)
            month.atDay(anchor.coerceAtMost(month.lengthOfMonth()))
        }
        return date.atTime(clock).atZone(zone).toInstant().toEpochMilli()
    }
    val gap = if (repeatDays > 0) java.time.temporal.ChronoUnit.DAYS.between(at.toLocalDate(), today) / repeatDays
        else java.time.temporal.ChronoUnit.MONTHS.between(java.time.YearMonth.from(at), java.time.YearMonth.from(today)) / repeatMonths
    var count = gap.coerceAtLeast(1L)
    var next = target(count)
    while (next <= now) next = target(++count)
    return copy(time = next, alarm = UUID.randomUUID().toString(), monthDay = anchor,
        clockMinute = clock.hour * 60 + clock.minute, firstDay = firstDay ?: at.toLocalDate().toEpochDay()).takeIf { it.valid() }
}

// One public invitation ID per share. Never put the personal record or work ID on the wire.
internal data class DayPost(
    val kind: DayKind, val key: String, val title: String, val rows: List<DayRow> = emptyList(),
    val moment: String = "", val note: String = "", val update: Boolean = false,
) {
    fun text(): String {
        val first = kind.label + (if (update) " update · " else " · ") + title
        val middle = if (kind.list) rows.joinToString("\n") { it.display() }
            else moment + if (note.isEmpty()) "" else "\n" + note
        return first + "\n" + middle + "\nVP1 " + key
    }
    fun localCopy() = DayItem(kind, title = title, rows = rows, note = note,
        time = if (kind.list) 0L else OffsetDateTime.parse(moment).toInstant().toEpochMilli())
    override fun toString() = "DayPost(private)"
}

internal fun DayItem.forChat(key: String, zone: ZoneId = ZoneId.systemDefault()): DayPost? {
    if (!kind.canShare || !valid()) return null
    val moment = if (kind.list) "" else Instant.ofEpochMilli(time).atZone(zone).toOffsetDateTime()
        .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    val post = DayPost(kind, key, title, rows, moment, note)
    return post.takeIf { dayPost(it.text()) == it }
}

internal fun dayPost(text: String): DayPost? {
    if (text.length !in 26..4096 || "\nVP1 " !in text || text.encodeToByteArray().size > 4096 || "||" in text) return null
    val header = text.substringBefore('\n')
    val key = text.substringAfterLast("\nVP1 ")
    if (!key.matches(Regex("[a-f0-9]{16}"))) return null
    val prefix = header.substringBefore(" · ")
    val update = prefix.endsWith(" update")
    val kind = DayKind.entries.firstOrNull { it.label == prefix.removeSuffix(" update") } ?: return null
    val title = header.substringAfter(" · ", "")
    if (!kind.canShare || !togetherLabel(title) || !dayText(title) || (update && !kind.list)) return null
    val raw = text.substringAfter('\n').substringBeforeLast("\nVP1 ")
    if ("\nVP1 " in raw) return null
    val post = if (kind.list) {
        val lines = raw.split('\n', limit = 81)
        if (lines.size > 80) return null
        val rows = mutableListOf<DayRow>()
        var n = 0
        while (n < lines.size) {
            val line = lines[n++]
            if (!line.startsWith("☐ ") && !line.startsWith("☑ ")) return null
            val assignee = if (n < lines.size && lines[n].startsWith("↳ For ")) lines[n++].drop(6) else ""
            rows.add(DayRow(line.drop(2), line.startsWith("☑ "), assignee))
        }
        if (!validDayRows(rows)) return null
        DayPost(kind,key,title,rows,update = update)
    } else {
        val whenAt = raw.substringBefore('\n')
        if (whenAt.length > 42) return null
        val row = DayPost(kind,key,title,moment = whenAt,note = raw.substringAfter('\n', ""))
        if (!runCatching { row.localCopy().valid() }.getOrDefault(false)) return null
        row
    }
    return post.takeIf { it.text() == text }
}

internal data class SharedDay(val original: String, val current: DayPost, val events: Set<String>) {
    override fun toString() = "SharedDay(private)"
    fun changes(edited: List<DayRow>): DayPost? {
        if (!current.kind.list || !validDayRows(edited)) return null
        val previous = current.rows.associateBy { it.label }
        if (!edited.map { it.label }.containsAll(previous.keys)) return null
        val diff = edited.filter { previous[it.label] != it }
        if (diff.isEmpty()) return null
        return current.copy(rows = diff, update = true).takeIf { dayPost(it.text()) == it }
    }
}

// Never create automatic alarms or personal notes from a message. Collaboration
// replays only the changed rows in this chat, so independent ticks can co-exist.
internal fun sharedDays(messages: List<MessengerMessage>): List<SharedDay> {
    val entries = messages.asSequence().filter { "\nVP1 " in it.text && it.togetherVisible() }
        .mapNotNull { m -> dayPost(m.text)?.let { m.id to it } }.distinctBy { it.first }.toList()
    return entries.groupBy { it.second.key }.values.mapNotNull { rows ->
        val root = rows.singleOrNull { !it.second.update } ?: return@mapNotNull null
        val source = root.second
        val known = source.rows.associateByTo(linkedMapOf()) { it.label }
        val seen = mutableSetOf(root.first)
        for ((event, delta) in rows.dropWhile { it.first != root.first }.drop(1)) {
            if (!delta.update || source.kind != delta.kind || source.title != delta.title) continue
            val changed = LinkedHashMap(known)
            delta.rows.forEach { changed[it.label] = it }
            if (!validDayRows(changed.values.toList())) continue
            known.putAll(changed)
            seen.add(event)
        }
        SharedDay(root.first, source.copy(rows = known.values.toList()), seen)
    }.asReversed()
}
