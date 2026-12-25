// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val accent = Color(0xFF74E4D4)
private val subtle = Color(0xFFB4D3FA)

internal val DayKind.actionLabel: String get() = when (this) {
    DayKind.Todo -> "To-do list"
    DayKind.Buy -> "Shopping list"
    DayKind.Diary -> "Diary entry"
    DayKind.Chore -> "Household chores"
    DayKind.Packing -> "Packing list"
    DayKind.Goal -> "Goal & milestones"
    DayKind.Notebook -> "Notebook page"
    DayKind.Habit -> "Habit tracker"
    DayKind.Holiday -> "Holiday plan"
    DayKind.Gifts -> "Gift list"
    else -> label
}

@Composable
internal fun DayChoices(inChat: Boolean, section: DaySection = DaySection.All, choose: (DayKind) -> Unit) {
    TogetherHeading(if (inChat) "Start here in the chat" else "New in My Day")
    val main = when (section) {
        DaySection.All, DaySection.Today -> listOf(DayKind.Todo, DayKind.Buy, DayKind.Alert, DayKind.Diary)
        DaySection.Tasks -> listOf(DayKind.Todo, DayKind.Chore, DayKind.Goal, DayKind.Habit)
        DaySection.Shopping -> listOf(DayKind.Buy, DayKind.Wish, DayKind.Gifts, DayKind.Packing)
        DaySection.Family -> listOf(DayKind.Meal, DayKind.Chore, DayKind.Birthday, DayKind.Recipe)
        DaySection.Memories -> listOf(DayKind.Memory)
    }
    val allowPicker = LocalDayPicker.current != null
    fun available(kind: DayKind) = (!inChat || kind.canShare) && (kind != DayKind.Memory || allowPicker)
    DayActionGrid(main.filter(::available), choose)
    var more by remember(section, inChat) { mutableStateOf(false) }
    val rest = DayKind.entries.filter { it !in main && available(it) }
    if (section == DaySection.Family) {
        DayActionGrid(rest.filter { it.family }, choose)
        return
    }
    if (section == DaySection.Tasks || section == DaySection.Shopping || section == DaySection.Memories) return
    TextButton(onClick = { more = !more }, modifier = Modifier.testTag("day_tools")) {
        Text(if (more) "Fewer tools" else "More tools · dates, goals & family", color = accent)
    }
    if (more) {
        val planning = rest.filterNot { it.family }
        val family = rest.filter { it.family }
        if (planning.isNotEmpty()) {
            TogetherHeading("Plan & track")
            DayActionGrid(planning, choose)
        }
        if (family.isNotEmpty()) {
            TogetherHeading("Family & home")
            DayActionGrid(family, choose)
        }
    }
}

@Composable
private fun DayActionGrid(kinds: List<DayKind>, choose: (DayKind) -> Unit) {
    for (pair in kinds.chunked(2)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (kind in pair) {
                OutlinedButton(onClick = { choose(kind) }, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 50.dp).testTag("new_" + kind.name),
                    contentPadding = PaddingValues(8.dp)) {
                    Text(kind.actionLabel, color = VxWhite, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}


// Shared and private calendars use the same rules. No device calendar, location,
// contacts or background chat permissions are required.
@Composable
internal fun DayCalendar(records: List<DayItem>, selected: LocalDate?, select: (LocalDate?) -> Unit) {
    val today = LocalDate.now()
    val zone = ZoneId.systemDefault()
    var month by remember { mutableStateOf(false) }
    var cursor by remember { mutableStateOf(selected ?: today) }
    LaunchedEffect(selected) { if (selected != null) cursor = selected }
    val weeks = remember(cursor, month) { dayCalendarGrid(cursor, month) }
    val totals = remember(records, weeks, zone) {
        weeks.flatten().associateWith { date -> records.count { it.onDate(date, zone) } }
    }
    val label = if (month) "month" else "week"
    fun change(n: Long) {
        val next = if (month) cursor.plusMonths(n) else cursor.plusWeeks(n)
        if (next.year in 1971..9998) {
            cursor = next
            select(null)
        }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(cursor.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.UK)), fontWeight = FontWeight.Bold,
            fontSize = 18.sp, color = VxWhite)
        FilterChip(selected = month, onClick = { month = !month },
            label = { Text(if (month) "Week view" else "Month view") })
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(enabled = cursor.year >= 1972, onClick = { change(-1L) }) { Text("− $label") }
        TextButton(onClick = { cursor = today; select(today) }) { Text("Today") }
        TextButton(enabled = cursor.year < 9998, onClick = { change(1L) }) { Text("+ $label") }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxOf(40.dp, (maxWidth - 18.dp) / 7)
        Column(Modifier.horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((row, week) in weeks.withIndex()) {
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (date in week) {
                        val count = totals.getValue(date)
                        val fill = when {
                            date == selected -> Color(0xFF235694)
                            date == today -> Color(0xFF174857)
                            month && YearMonth.from(date) != YearMonth.from(cursor) -> Color(0xFF0B1B2C)
                            else -> VxRaised
                        }
                        val description = date.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.UK)) +
                            if (count == 1) ", 1 entry" else ", $count entries"
                        Column(Modifier.width(width).heightIn(min = 48.dp)
                            .background(fill, RoundedCornerShape(12.dp))
                            .semantics { contentDescription = description }
                            .testTag("day_" + date).clickable {
                                cursor = date
                                select(if (date == selected) null else date)
                            }.padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            if (row == 0) Text(date.dayOfWeek.name.take(2), color = subtle, fontSize = 11.sp)
                            Text(date.dayOfMonth.toString(), color = VxWhite, fontWeight = FontWeight.Bold)
                            Text(if (count > 0) "●" else " ", color = accent, fontSize = 10.sp, lineHeight = 10.sp)
                        }
                    }
                }
            }
        }
    }
    if (selected != null) {
        val count = totals[selected] ?: records.count { it.onDate(selected, zone) }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(selected.format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK)) + " · $count",
                color = accent, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = { select(null) }) { Text("All dates") }
        }
    }
}

@Composable
internal fun DayKinds(kinds: List<DayKind>, filter: DayKind?, change: (DayKind?) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        (listOf<DayKind?>(null) + kinds).forEach { kind ->
            FilterChip(selected = filter == kind, onClick = { change(kind) },
                label = { Text(kind?.label ?: "All types") })
        }
    }
}
