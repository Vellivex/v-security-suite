package com.vellivex.messenger

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

internal data class DaySuggestion(val kind: DayKind, val time: Long?)

private val dayWord = Regex("""\b(today|tomorrow|monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b""")
private val clockWord = Regex("""(?<![\d:/])([01]?\d|2[0-3])(?::([0-5]\d))?\s*(am|pm)?\b""")
private val actionWord = Regex("""\b(remember|remind|need to|don’t forget|don't forget|pay|collect|call|bring|deadline|due)\b""")
private val eventWord = Regex("""\b(meet|meeting|appointment|lunch|dinner|doctor|dentist|booked|booking)\b""")
private val shoppingWord = Regex("""\b(buy|shopping|groceries|pick up)\b""")

// This runs only on eligible text in the open chat. There is no background message index.
// Ambiguous or past times are deliberately left for the user. A suggestion never sets an alarm.
internal fun daySuggestion(body: String, now: ZonedDateTime = ZonedDateTime.now()): DaySuggestion? {
    if (body.length !in 1..4096) return null
    val text = body.lowercase()
    val day = dayWord.findAll(text).take(2).toList()
    val time = clockWord.findAll(text).filter { it.groupValues[2].isNotEmpty() || it.groupValues[3].isNotEmpty() }
        .take(2).toList()
    val kind = when {
        eventWord.containsMatchIn(text) -> DayKind.Appointment
        shoppingWord.containsMatchIn(text) -> DayKind.Buy
        day.isNotEmpty() || time.isNotEmpty() -> DayKind.Alert
        actionWord.containsMatchIn(text) -> DayKind.Todo
        else -> return null
    }
    val base = DaySuggestion(kind, null)
    if (kind.list || time.size != 1 || day.size > 1) return base
    val fields = time.single().groupValues
    val hour = fields[1].toInt()
    if (fields[3].isNotEmpty() && hour !in 1..12) return base
    val local = LocalTime.of(when (fields[3]) {
        "am" -> hour % 12
        "pm" -> hour % 12 + 12
        else -> hour
    }, fields[2].toIntOrNull() ?: 0)
    val date = when (val value = day.singleOrNull()?.value) {
        "today" -> now.toLocalDate()
        "tomorrow" -> now.toLocalDate().plusDays(1)
        null -> return base
        else -> now.toLocalDate().with(TemporalAdjusters.next(DayOfWeek.valueOf(value.uppercase())))
    }
    val stamp = date.atTime(local)
    if (now.zone.rules.getValidOffsets(stamp).size != 1) return base
    val instant = stamp.atZone(now.zone)
    return if (instant.isAfter(now)) DaySuggestion(kind, instant.toInstant().toEpochMilli()) else base
}

@Composable
internal fun MessageToDay(inbox: InboxController, state: MessengerState, message: MessengerMessage, close: () -> Unit) {
    val suggestion = remember(message.id, message.text) { daySuggestion(message.text) }
    var seed by remember { mutableStateOf<DayItem?>(null) }
    if (seed != null) {
        MyDayDialog(inbox, state, open = { close() }, close = close, seed = seed)
    } else {
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { close() }
        LifeSheet("Add to My Day", close) {
            TogetherHint("Review a private copy on this phone. It will stay here if the message is deleted. Long text may be shortened.")
            TogetherValue(message.text.take(350))
            if (suggestion != null) {
                val at = suggestion.time
                TogetherHeading("On-device suggestion")
                TogetherTile("Suggested " + suggestion.kind.label, if (at == null) "Check the details before saving"
                    else localStamp(at) + " · check local time", true) {
                    val draft = dayFromMessage(suggestion.kind, message.text)
                    seed = if (at != null) draft.copy(time = at) else draft
                }
            }
            TogetherHeading("Choose an entry")
            listOf(DayKind.Todo, DayKind.Buy, DayKind.Alert, DayKind.Appointment, DayKind.Diary,
                DayKind.Notebook, DayKind.Recipe).forEach { kind ->
                TogetherTile(kind.label, if (kind.list) "Each line becomes a list item" else "Edit before saving") {
                    seed = dayFromMessage(kind, message.text)
                }
            }
        }
    }
}
