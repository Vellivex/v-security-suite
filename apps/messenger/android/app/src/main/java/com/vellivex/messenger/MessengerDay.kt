package com.vellivex.messenger

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal enum class DayKind(val label: String, val list: Boolean = false) {
    Todo("To-do", true), Buy("Shopping", true), Alert("Reminder"), Diary("Diary");
}
internal data class DayRow(val label: String, val checked: Boolean = false) {
    fun display() = (if (checked) "☑ " else "☐ ") + label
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
) {
    val complete get() = if (kind.list) rows.isNotEmpty() && rows.all { it.checked } else done
    val summary get() = if (kind.list) rows.count { it.checked }.toString() + " of " + rows.size + " done"
        else localStamp(time)
    fun valid(): Boolean = runCatching {
        UUID.fromString(id).toString() == id && togetherLabel(title) &&
            (repeatDays == 0 || (repeatDays in setOf(1, 7) && kind == DayKind.Alert && alarm != null)) &&
            (alarm == null || (UUID.fromString(alarm).toString() == alarm && !kind.list && !done)) &&
            if (kind.list) !done && time == 0L && note.isEmpty() && validDayRows(rows)
            else rows.isEmpty() && time in 1L..253402300799999L &&
                note.length <= 2400 && note == note.trim() && note.none {
                    (it.isISOControl() && it != '\n') || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
                }
    }.getOrDefault(false)
    fun newCopy() = copy(id = UUID.randomUUID().toString(), alarm = null, done = false, repeatDays = 0)
    override fun toString() = "DayItem(private)"
}

internal fun validDayRows(rows: List<DayRow>): Boolean = rows.size in 1..40 &&
    rows.all { togetherLabel(it.label) } && rows.map { it.label.lowercase() }.distinct().size == rows.size

internal data class DayBook(val entries: List<DayItem> = emptyList()) {
    init {
        require(entries.size <= 500 && entries.all { it.valid() })
        require(entries.distinctBy { it.id }.size == entries.size)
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
            item.rows.forEach { rows.put(JSONArray().put(it.label).put(it.checked)) }
            list.put(JSONObject().put("kind", item.kind.name).put("id", item.id).put("title", item.title)
                .put("rows", rows).put("note", item.note).put("time", item.time)
                .put("alarm", item.alarm.orEmpty()).put("done", item.done).put("repeat", item.repeatDays))
        }
        return JSONObject().put("version", 1).put("entries", list).toString().encodeToByteArray()
            .also { require(it.size <= 1024 * 1024) }
    }

    override fun toString() = "DayBook(private)"
    companion object {
        fun decode(data: ByteArray): DayBook {
            require(data.size in 1..1024 * 1024)
            val json = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
            require(json.getInt("version") == 1)
            val list = json.getJSONArray("entries")
            require(list.length() <= 500)
            return DayBook(List(list.length()) { i ->
                val v = list.getJSONObject(i)
                val rows = v.getJSONArray("rows")
                require(rows.length() <= 40)
                DayItem(DayKind.valueOf(v.getString("kind")), v.getString("id"), v.getString("title"),
                    List(rows.length()) { n ->
                        val r = rows.getJSONArray(n)
                        DayRow(r.getString(0), r.get(1) as Boolean)
                    }, v.getString("note"), v.getLong("time"), v.getString("alarm").ifEmpty { null },
                    v.get("done") as Boolean, v.optInt("repeat", 0))
            })
        }
    }
}

internal fun DayItem.shouldNotify(job: UUID, now: Long): Boolean =
    !kind.list && alarm == job.toString() && !done && time in 1..now

// Move forward by calendar days and skip missed occurrences instead of firing a backlog.
internal fun DayItem.nextOccurrence(now: Long, zone: ZoneId = ZoneId.systemDefault()): DayItem? {
    if (repeatDays !in setOf(1,7) || done || time > now || alarm == null || kind != DayKind.Alert) return null
    val previous = Instant.ofEpochMilli(time).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone)
    val gap = java.time.temporal.ChronoUnit.DAYS.between(previous.toLocalDate(), today.toLocalDate())
    val intervals = (gap / repeatDays).coerceAtLeast(1L)
    var next = previous.plusDays(intervals * repeatDays)
    if (next.toInstant().toEpochMilli() <= now) next = next.plusDays(repeatDays.toLong())
    return copy(time = next.toInstant().toEpochMilli(), alarm = UUID.randomUUID().toString()).takeIf { it.valid() }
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
    if (!valid()) return null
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
    if (!togetherLabel(title) || (update && !kind.list)) return null
    val raw = text.substringAfter('\n').substringBeforeLast("\nVP1 ")
    val post = if (kind.list) {
        val lines = raw.split('\n', limit = 41)
        if (lines.size > 40) return null
        val rows = lines.map { line ->
            if (!line.startsWith("☐ ") && !line.startsWith("☑ ")) return null
            DayRow(line.drop(2), line.startsWith("☑ "))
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
