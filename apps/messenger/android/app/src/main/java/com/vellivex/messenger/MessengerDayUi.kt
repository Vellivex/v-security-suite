// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// A short-lived pointer carries no list or journal text across navigation.
// A fresh review inside the selected chat is still required before sharing.
internal class DayRoute(val id: String, val room: String, val store: String) {
    val until = android.os.SystemClock.elapsedRealtime() + 30_000L
}

private val sea = Color(0xFF73E5CC)
private val faint = Color(0xFFBAD4F0)

@Composable
private fun DayTime(value: Long, set: (Long) -> Unit) {
    val context = LocalContext.current
    val at = Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault())
    var picker by remember { mutableStateOf<android.app.Dialog?>(null) }
    fun open(dialog: android.app.Dialog) {
        picker?.dismiss()
        picker = dialog
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }
    DisposableEffect(Unit) { onDispose { picker?.dismiss() } }
    TogetherValue(localStamp(value))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = {
            open(DatePickerDialog(context, { _, y, m, d ->
                set(at.with(LocalDate.of(y, m + 1, d)).toInstant().toEpochMilli())
            }, at.year, at.monthValue - 1, at.dayOfMonth))
        }, modifier = Modifier.weight(1f)) { Text("Date") }
        OutlinedButton(onClick = {
            open(TimePickerDialog(context, { _, h, m ->
                set(at.withHour(h).withMinute(m).withSecond(0).withNano(0).toInstant().toEpochMilli())
            }, at.hour, at.minute, true))
        }, modifier = Modifier.weight(1f)) { Text("Time") }
    }
}

@Composable
private fun DayTick(label: String, selected: Boolean, action: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).toggleable(selected, role = Role.Checkbox, onValueChange = action),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(selected, onCheckedChange = null)
        Text(label, color = if (selected) sea else VxWhite, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun DayRows(rows: List<DayRow>, removable: Boolean, update: (List<DayRow>) -> Unit): String {
    var add by remember { mutableStateOf("") }
    var assigning by remember { mutableStateOf<String?>(null) }
    var assignee by remember { mutableStateOf("") }
    val next = rows + DayRow(add.trim())
    val ready = validDayRows(next)
    TogetherHint(rows.count { it.checked }.toString() + " of " + rows.size + " done")
    if (rows.isNotEmpty()) TogetherHint("Assign adds a name to this row. It doesn’t send the person a separate message.")
    rows.forEachIndexed { index, row ->
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                DayTick(row.label, row.checked) { checked ->
                    update(rows.toMutableList().apply { set(index, row.copy(checked = checked)) })
                }
                if (row.assignee.isNotEmpty()) TogetherHint("For " + row.assignee)
            }
            TextButton(onClick = {
                assigning = if (assigning == row.label) null else row.label
                assignee = row.assignee
            }, enabled = assigning == null || row.label == assigning) {
                Text(if (row.label == assigning) "Cancel" else if (row.assignee.isEmpty()) "Assign" else "Change")
            }
            if (removable) TextButton(enabled = assigning == null,
                onClick = { update(rows.filterIndexed { i, _ -> i != index }) }) { Text("Remove") }
        }
        if (assigning == row.label) {
            TogetherField("Name for this item", assignee, 40) { assignee = it }
            val newRow = row.copy(assignee = assignee.trim())
            val changed = rows.toMutableList().apply { set(index, newRow) }
            TextButton(enabled = validDayRows(changed), onClick = {
                update(changed)
                assigning = null
            }) { Text(if (newRow.assignee.isEmpty()) "Leave unassigned" else "Use this name") }
        }
    }
    if (rows.size < 40) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { TogetherField("Add an item", add) { add = it } }
            Button(onClick = { if (ready) { update(next); add = "" } }, enabled = ready) { Text("Add") }
        }
        if (add.isNotBlank() && !ready) TogetherHint("Use a different name for each item.")
    }
    return if (assigning != null) "Finish assigning the item or press Cancel."
        else if (add.isNotBlank()) "Press Add to include the last item." else ""
}

@Composable
private fun RepeatChoices(item: DayItem, update: (DayItem) -> Unit): Boolean {
    var custom by remember { mutableStateOf(item.repeatDays !in listOf(0, 1, 7) || item.repeatMonths !in listOf(0, 1, 12)) }
    var value by remember { mutableStateOf(maxOf(item.repeatDays, item.repeatMonths, 1).toString()) }
    var months by remember { mutableStateOf(item.repeatMonths > 0) }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        listOf(0 to 0, 1 to 0, 7 to 0, 0 to 1, 0 to 12).forEach { (days, span) ->
            val choice = item.withRepeat(days, span)
            FilterChip(selected = !custom && item.repeatDays == days && item.repeatMonths == span,
                onClick = { custom = false; update(choice) }, label = { Text(choice.repeatLabel()) })
        }
        FilterChip(selected = custom, onClick = {
            custom = true
            months = item.repeatMonths > 0
            value = maxOf(item.repeatDays, item.repeatMonths, 1).toString()
            if (!item.repeats) update(item.withRepeat(days = 1))
        }, label = { Text("Custom") })
    }
    if (!custom) return true
    fun change(text: String, useMonths: Boolean) {
        val n = text.toIntOrNull() ?: return
        if (n in 1..(if (useMonths) 120 else 3650)) update(if (useMonths) item.withRepeat(months = n) else item.withRepeat(days = n))
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.weight(1f)) {
            TogetherField("Every", value, 4) { text ->
                if (text.all { it in '0'..'9' }) {
                    value = text
                    change(text, months)
                }
            }
        }
        for ((flag, unit) in listOf(false to "Days", true to "Months")) {
            FilterChip(selected = months == flag, onClick = {
                months = flag
                change(value, flag)
            }, label = { Text(unit) })
        }
    }
    val max = if (months) 120 else 3650
    val valid = (value.toIntOrNull() ?: 0) in 1..max
    if (!valid) TogetherHint("Enter a number from 1 to $max.")
    return valid
}

private fun dayPrompt(kind: DayKind): String? = when (kind) {
    DayKind.Goal -> "Add one milestone at a time. Tick each one as you reach it."
    DayKind.Habit -> "Check in once a day to build a streak. Your last 366 check-ins stay private."
    DayKind.Notebook -> "Use the same title to group pages. Find any page by its title or text."
    DayKind.Birthday -> "Choose the date. Birthdays repeat each year. You can turn on a reminder below."
    DayKind.Holiday -> "Choose the departure date and add travel details. You can make a packing list after saving."
    DayKind.Meal -> "Choose when to eat. Add ingredients, preparation notes or a recipe."
    DayKind.Recipe -> "List one ingredient per line. Leave a blank line before the method to make a shopping list later."
    DayKind.Memory -> "Choose a favourite photo from this phone and add a date or a caption."
    DayKind.Packing -> "Add what to pack. You can reset the ticks for your next trip."
    DayKind.Gifts -> "For Christmas, birthdays and other occasions. Use Assign for the recipient’s name."
    DayKind.Wish -> "Keep a list of ideas. Mark an item when you have it."
    DayKind.Chore -> "Add the jobs and who’s doing them. Reset the ticks when the next round starts."
    DayKind.Countdown -> "Choose the date you’re looking forward to. Check My Day for how long is left."
    else -> null
}

@Composable
internal fun DayEditor(initial: DayItem, destination: String?, saving: Boolean = false, apply: (DayItem) -> Unit) {
    val context = LocalContext.current
    val shared = destination != null
    var item by remember(initial) { mutableStateOf(initial) }
    var notify by remember(initial) { mutableStateOf(!shared && initial.kind.canAlert && (initial.alarm != null ||
        (initial.kind == DayKind.Alert && initial.title.isEmpty()))) }
    val enabled = if (notify) remember(notify, context) { dayAlertsEnabled(context) } else true
    var pending = ""
    var intervalReady = true
    TogetherHeading(if (shared) "For $destination" else "Private on this phone")
    if (!shared) dayPrompt(item.kind)?.let { TogetherHint(it) }
    if (shared && item.kind == DayKind.Birthday)
        TogetherHint("The selected year is visible in the chat. Use this year or the next one to keep the birth year private.")
    if (shared && item.kind == DayKind.Goal) TogetherHint("Add one milestone per row. Everyone in the chat can update your progress.")
    if (item.kind == DayKind.Memory && !shared) {
        DayMemoryChooser(initial, item) { item = item.copy(photo = it) }
    }
    TogetherField("Title", item.title) { item = item.copy(title = it) }
    if (item.kind.list) {
        pending = DayRows(item.rows, true) { item = item.copy(rows = it) }
        if (item.rows.any { it.checked })
            TextButton(onClick = { item = item.copy(rows = item.rows.map { it.copy(checked = false) }) }) { Text("Reset ticks") }
    } else {
        DayTime(item.time) { item = item.copy(time = it, monthDay = 0, clockMinute = -1, firstDay = null) }
        OutlinedTextField(item.note, { if (it.length <= 2400) item = item.copy(note = it) },
            modifier = Modifier.fillMaxWidth().testTag("day_notes"), minLines = 3, maxLines = 9,
            label = { Text(if (item.kind == DayKind.Recipe) "Ingredients & method" else "Notes") },
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = VxWhite, unfocusedTextColor = VxWhite,
                focusedLabelColor = faint, unfocusedLabelColor = faint))
        if (!shared && !item.done && item.kind.canAlert) {
            DayTick("Remind me on this phone", notify) { on ->
                notify = on
                if (on && !item.repeats) {
                    if (item.kind == DayKind.Birthday) item = item.withRepeat(months = 12)
                    if (item.kind == DayKind.Habit) item = item.withRepeat(days = 1)
                }
            }
            if (item.kind.canRepeat && item.kind != DayKind.Birthday) {
                TogetherHint("Repeat on the calendar")
                intervalReady = RepeatChoices(item) { item = it }
            }
            if (notify) TogetherHint("Android may delay the alert. The notification hides the details.")
            if (notify && !enabled) {
                TogetherHint("Enable notifications first or save without an alert. Leaving closes unsaved edits.")
                TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }
                }) { Text("Notification settings") }
            }
        }
    }
    val now = System.currentTimeMillis()
    val time = if (item.done || !notify) item.time else item.nextBirthday(now)
    if (item.time != time) TogetherHint("Next birthday · " + localStamp(time))
    val readyTime = (!notify && !(shared && item.kind == DayKind.Alert)) || time > now
    if (!readyTime) TogetherHint("Pick a future time for an alert.")
    val clean = item.copy(title = item.title.trim(), note = item.note.trim())
        .let { if (shared) it.noAlarm() else it.withSchedule(initial, notify, now) }
    val valid = clean.valid() && pending.isBlank() && (!shared || clean.forChat("0".repeat(16)) != null)
    if (pending.isNotBlank()) TogetherHint(pending)
    if (clean.title.isNotBlank() && !valid && pending.isBlank()) TogetherHint(
        if (item.kind.list && item.rows.isEmpty()) "Add at least one item." else "Shorten the text or remove special formatting.")
    if (shared) TogetherHint(if (item.kind.list)
        "Everyone in this chat can see assigned names, tick rows and add items."
        else "This sends a dated copy. Personal reminders stay on each phone.")
    val ready = !saving && valid && readyTime && enabled && intervalReady
    Button(onClick = {
        if (ready) apply(clean)
    }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
        Text(if (shared) "Review in chat" else if (saving) "Saving…" else "Save to My Day")
    }
}

@Composable
internal fun DayBubble(day: SharedDay, body: String, open: () -> Unit) {
    val post = day.current
    Text(post.kind.label, fontWeight = FontWeight.Bold, color = sea)
    Text(post.title, fontWeight = FontWeight.SemiBold, color = VxWhite)
    if (post.kind.list) {
        Text(post.rows.count { it.checked }.toString() + " of " + post.rows.size + " done", color = faint)
        val shown = if (dayPost(body)?.update == true) dayPost(body)!!.rows else post.rows
        shown.take(3).forEach { Text(it.display(), color = VxWhite) }
        if (shown.size > 3) Text("+" + (shown.size - 3) + " more", color = faint)
    } else {
        Text(localStamp(post.localCopy().time), color = VxWhite)
        if (post.note.isNotEmpty()) Text(post.note, color = VxWhite, maxLines = 3)
    }
    TextButton(onClick = open) { Text(if (post.kind.list) "Open shared list" else "Open entry", color = sea) }
}

@Composable
internal fun SharedDayPage(session: TogetherSession, shared: SharedDay, destination: String) {
    val post = shared.current
    var baseline by remember { mutableStateOf(post) }
    var rows by remember { mutableStateOf(if (session.expectedDay == post) session.pendingRows ?: post.rows else post.rows) }
    val changed = baseline != post
    TogetherHeading("Shared in $destination")
    Text(post.title, fontSize = 21.sp, fontWeight = FontWeight.Bold, color = VxWhite)
    if (post.kind.list) {
        if (changed) {
            TogetherHint("The list changed while you were editing. Reload the current version before posting.")
            Button(onClick = { baseline = post; rows = post.rows }) { Text("Reload list") }
        } else {
            val pending = DayRows(rows, false) { rows = it }
            val update = shared.changes(rows)
            if (pending.isNotEmpty()) TogetherHint(pending)
            if (rows != post.rows && update == null) TogetherHint("This change is too large for one chat message. Try fewer rows.")
            Button(enabled = pending.isBlank() && update != null, onClick = {
                if (update != null) {
                    session.expectedDay = baseline
                    session.pendingRows = rows
                    session.review(update.text())
                }
            }, modifier = Modifier.fillMaxWidth()) { Text("Review changes") }
            TogetherHint("Updates use the messages visible here. The latest change to each item counts.")
        }
    } else {
        TogetherValue(localStamp(post.localCopy().time))
        if (post.note.isNotEmpty()) TogetherValue(post.note)
        TogetherHint("The time is shown in your local time zone.")
    }
    if (LocalInbox.current != null) TogetherTile(if (!post.kind.canAlert) "Keep a personal copy" else "Save or set my reminder",
        "One private copy. Later chat changes stay in the chat.") {
        session.dayImport = post.localCopy()
        session.page = TogetherPage.MyDay
    }
}

@Composable
private fun DayProgress(item: DayItem, busy: Boolean, update: (DayItem) -> Unit) {
    val count = item.rows.count { it.checked }
    LinearProgressIndicator(progress = { count.toFloat() / item.rows.size }, modifier = Modifier.fillMaxWidth(),
        color = sea, trackColor = VxRaised)
    item.rows.forEachIndexed { index, row ->
        DayTick(row.label, row.checked) { checked ->
            if (!busy) update(item.copy(rows = item.rows.toMutableList().apply { set(index, row.copy(checked = checked)) }))
        }
        if (row.assignee.isNotBlank()) TogetherHint("For " + row.assignee)
    }
}

@Composable
private fun DayHabit(item: DayItem, today: LocalDate, busy: Boolean, update: (DayItem) -> Unit) {
    TogetherHeading("Last 7 days")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        for (offset in 6L downTo 0L) {
            val date = today.minusDays(offset)
            val marked = date.toEpochDay() in item.checkIns
            val fill = if (marked) Color(0xFF175A56) else VxRaised
            Column(Modifier.width(42.dp).background(fill, RoundedCornerShape(12.dp))
                .toggleable(marked, enabled = !busy && !item.done, role = Role.Checkbox) { update(item.toggleCheckIn(date)) }
                .padding(vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(date.dayOfWeek.name.take(2), fontSize = 12.sp, color = faint)
                Text(date.dayOfMonth.toString(), color = VxWhite)
                Text(if (marked) "✓" else "·", color = sea, fontWeight = FontWeight.SemiBold)
            }
        }
    }
    TogetherHint("Tap a day to correct it. " + item.checkIns.size.toString() + " check-ins saved, up to 366.")
    if (!item.done) OutlinedButton(enabled = !busy, onClick = { update(item.toggleCheckIn(today)) }) {
        Text(if (today.toEpochDay() in item.checkIns) "Undo today’s check-in" else "Check in today")
    }
}

@Composable
private fun DayConnections(item: DayItem, book: DayBook, busy: Boolean, open: (String) -> Unit, create: (DayItem) -> Unit) {
    when (item.kind) {
        DayKind.Holiday -> {
            TogetherHeading("Plan the trip")
            OutlinedButton(enabled = !busy, onClick = { item.cloneFor(DayKind.Packing)?.let(create) }) { Text("Make a packing list") }
            OutlinedButton(enabled = !busy, onClick = { item.cloneFor(DayKind.Countdown)?.let(create) }) { Text("Make a countdown") }
            book.entries.filter { it.kind == DayKind.Packing && it.title == item.title }.take(6).forEach { list ->
                TogetherTile("Packing · " + list.title, list.summary) { if (!busy) open(list.id) }
            }
        }
        DayKind.Recipe -> {
            TogetherHeading("Cook this recipe")
            OutlinedButton(enabled = !busy, onClick = { item.cloneFor(DayKind.Meal)?.let(create) }) { Text("Plan a meal") }
            val proposed = remember(item) { item.cloneFor(DayKind.Buy) }
            OutlinedButton(enabled = !busy && proposed != null, onClick = { proposed?.let(create) }) { Text("Review shopping list") }
            if (proposed == null) TogetherHint("Put up to 40 distinct ingredients on separate lines before the first blank line.")
        }
        DayKind.Notebook -> {
            TogetherHeading("Pages in this notebook")
            OutlinedButton(enabled = !busy, onClick = { item.cloneFor(DayKind.Notebook)?.let(create) }) { Text("New page") }
            book.entries.filter { it.kind == DayKind.Notebook && it.title == item.title && it.id != item.id }
                .take(12).forEach { page ->
                    TogetherTile(page.note.substringBefore('\n').take(64).ifBlank { page.title }, page.summary) {
                        if (!busy) open(page.id)
                    }
                }
        }
        else -> Unit
    }
}

@Composable
internal fun PersonalDay(
    inbox: InboxController, direct: String? = null, seed: DayItem? = null, pick: String? = null,
    share: (DayItem) -> Unit, close: () -> Unit, section: DaySection = DaySection.All,
    photo: DayPhotoReturn? = null,
) {
    val repository = inbox.repository
    val owner = inbox.owner
    val store = repository.historyStoreId(owner)
    val scope = rememberCoroutineScope()
    var book by remember(owner, store) { mutableStateOf<DayBook?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var focus by remember { mutableStateOf(pick) }
    var edit by remember { mutableStateOf(seed) }
    var deleting by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf<DayKind?>(null) }
    var category by remember { mutableStateOf(if (section == DaySection.Today) DaySection.All else section) }
    var day by remember { mutableStateOf(if (section == DaySection.Today) LocalDate.now() else null) }
    var query by remember { mutableStateOf("") }
    var limit by remember { mutableIntStateOf(20) }
    val today = LocalDate.now()
    val zone = ZoneId.systemDefault()
    val top = remember { BringIntoViewRequester() }
    val context = LocalContext.current.applicationContext
    var openingPhoto by remember { mutableStateOf(photo?.available == true) }
    LaunchedEffect(store, owner) {
        book = if (store == null) null else repository.loadMyDay(owner, store)
        if (book == null) problem = "Couldn’t open My Day. Check the current sign-in and try again."
    }
    val loaded = book
    val selected = loaded?.entries?.firstOrNull { it.id == focus }
    LaunchedEffect(photo, loaded != null) {
        if (loaded == null || photo == null || !openingPhoto) return@LaunchedEffect
        try {
            val route = photo.target
            fun stillHere() = route.accepts(owner, repository.historyStoreId(owner), SystemClock.elapsedRealtime())
            check(direct == null && seed == null && section == DaySection.Memories && stillHere())
            val savedId = route.existingId
            val base = if (savedId == null) DayItem(DayKind.Memory, time = route.date)
                else loaded.entries.singleOrNull { it.id == savedId && it.kind == DayKind.Memory }
            if (base == null) {
                problem = "That memory is no longer available."
            } else {
                val uri = requireNotNull(photo.takeOnce())
                val preview = withContext(Dispatchers.IO) { pickMemory(context, uri) }
                check(stillHere())
                focus = savedId
                edit = base.copy(photo = preview)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { problem = "Couldn’t open this selection. Try a photo under 12 MiB and return within five minutes." }
        finally { photo.takeOnce(); openingPhoto = false }
    }
    fun create(item: DayItem) {
        if (busy) return
        focus = null
        edit = item
        deleting = false
        problem = null
    }
    fun update(before: DayItem?, after: DayItem?) {
        if (busy || store == null || loaded == null) return
        if (loaded.entries.size >= 500 && before == null) {
            problem = "My Day holds 500 entries. Remove an entry before saving another."
            return
        }
        if (after != null && loaded.entries.sumOf { it.photo.length } - (before?.photo?.length ?: 0) +
            after.photo.length > DAY_ALBUM_MAX) {
            problem = "The photo space is full. Remove an older preview first or save this memory without a photo."
            return
        }
        busy = true
        scope.launch {
            try {
                val fresh = repository.changeMyDay(owner, store, before, after)
                if (fresh == null) problem = "Couldn’t save. Check notification access and space in My Day, then reopen the item."
                else {
                    book = fresh
                    problem = null
                    focus = after?.id
                    deleting = false
                    edit = null
                }
            } finally { busy = false }
        }
    }
    if (loaded == null) {
        TogetherHint(problem ?: "Opening My Day…")
        return
    }
    if (openingPhoto) { TogetherHint("Opening the selected photo…"); return }
    val editing = edit
    val page = if (editing != null) "edit-" + editing.id else selected?.id
    Box(Modifier.fillMaxWidth().height(1.dp).bringIntoViewRequester(top))
    LaunchedEffect(page, problem) { withFrameNanos { }; top.bringIntoView() }
    problem?.let { TogetherHint(it) }
    if (editing != null) {
        TogetherHeading(editing.kind.actionLabel)
        if (editing.id == seed?.id && selected == null)
            TogetherHint("Review this copy before saving. Long messages and lists can be shortened.")
        DayEditor(editing, null, busy) { update(selected, it) }
        TextButton(onClick = {
            if (editing.id == seed?.id && selected == null) close() else { edit = null; problem = null }
        }, enabled = !busy) { Text("Cancel edit") }
    } else if (selected != null) {
        TextButton(onClick = { focus = null; deleting = false; problem = null }, enabled = !busy) { Text("Back to My Day") }
        TogetherHeading(selected.kind.label + " · Private")
        Text(selected.title, fontWeight = FontWeight.Bold, fontSize = 22.sp, color = VxWhite)
        TogetherHint(selected.agendaLine(today, zone, day))
        if (selected.kind.list) {
            DayProgress(selected, busy) { update(selected, it) }
            if (!selected.complete) OutlinedButton(enabled = !busy, onClick = {
                selected.cloneFor(DayKind.Alert)?.let(::create)
            }) { Text("Make a separate reminder") }
        } else {
            if (selected.photo.isNotEmpty()) DayPhoto(selected.photo)
            if (selected.note.isNotBlank()) TogetherValue(selected.note)
            if (selected.kind == DayKind.Habit && !selected.done) DayHabit(selected, today, busy) { update(selected, it) }
            if (selected.alarm != null) {
                TogetherHint(if (selected.time > System.currentTimeMillis())
                    "Next alert · " + selected.summary else "The alert time has passed.")
            }
            if (selected.repeats) TogetherHint(selected.repeatLabel() + " on this phone. Repeat settings stay private.")
            if (selected.kind == DayKind.Alert && !selected.done && !selected.repeats) {
                TextButton(enabled = !busy, onClick = {
                    edit = selected.copy(time = System.currentTimeMillis() + 600_000L, alarm = UUID.randomUUID().toString())
                }) { Text("Set for 10 minutes from now") }
            }
            if (selected.kind.canAlert) DayTick(if (selected.repeats) "Complete and stop repeats" else "Completed", selected.done) { checked ->
                update(selected, selected.copy(done = checked).noAlarm())
            }
        }
        if (deleting) {
            TogetherHint("Delete this personal item and cancel any alert? Copies you shared stay in their chats.")
            Row {
                Button(onClick = { update(selected, null) }, enabled = !busy) { Text("Delete now") }
                TextButton(onClick = { deleting = false }, enabled = !busy) { Text("Keep") }
            }
        } else {
            Button(onClick = { edit = selected }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Edit") }
            if (selected.kind.canShare) {
                val canShare = selected.forChat("0".repeat(16)) != null
                OutlinedButton(onClick = { share(selected) }, enabled = !busy && canShare, modifier = Modifier.fillMaxWidth()) {
                    Text(if (direct == null) "Share in a chat" else "Review for $direct")
                }
                if (!canShare) TogetherHint("Shorten this item or remove unsupported formatting before sharing.")
            } else TogetherHint("This entry stays private. It can’t be shared through Together.")
            if (selected.kind.list) TextButton(enabled = !busy, onClick = {
                create(selected.reuseRows())
            }) { Text("Reuse as a fresh list") }
            DayConnections(selected, loaded, busy, open = { focus = it }, create = ::create)
            TextButton(enabled = !busy, onClick = { deleting = true }) { Text("Delete", color = VxCoral) }
        }
    } else {
        if (focus != null) TogetherHint("That item is no longer available.")
        TogetherHint("Private on this phone. Signing out or deleting the app removes My Day and its reminders. Chat copies stay separate.")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            DaySection.entries.filter { it != DaySection.Today && (direct == null || it != DaySection.Memories) }.forEach { choice ->
                FilterChip(selected = category == choice, onClick = {
                    category = choice
                    day = null
                    filter = null
                    query = ""
                    limit = 20
                }, label = { Text(if (choice == DaySection.All) "Everything" else choice.label) })
            }
        }
        DayChoices(false, category) { kind -> create(blankDay(kind, day)) }
        val scoped = remember(loaded, category, zone, today, direct) {
            loaded.entries.filter { it.inSection(category, today, zone) && (direct == null || it.kind.canShare) }
        }
        if (category != DaySection.Shopping) {
            DayCalendar(scoped, day) { day = it; limit = 20; if (it != null) filter = null }
        }
        DayKinds(scoped.map { it.kind }.distinct(), filter) { filter = it; day = null; limit = 20 }
        TogetherField("Find in My Day", query, 80) { query = it; limit = 20 }
        val q = query.trim()
        val now = System.currentTimeMillis()
        val selectedDay = day
        val times = remember(scoped, selectedDay, today, zone) {
            scoped.associate { it.id to it.calendarTime(selectedDay ?: today, zone) }
        }
        val shown = scoped.filter { entry ->
            (filter == null || entry.kind == filter) && (selectedDay == null || entry.onDate(selectedDay, zone)) && entry.matches(q)
        }.sortedWith(compareBy<DayItem> { it.complete }.thenBy {
            when {
                it.kind == DayKind.Alert && times.getValue(it.id) <= now -> 0
                !it.kind.list && times.getValue(it.id) >= now -> 1
                it.kind.list -> 2
                else -> 3
            }
        }.thenBy { if (it.kind == DayKind.Diary && it.time < now) -it.time else times.getValue(it.id) })
        if (shown.isEmpty()) TogetherHint(if (day == null) "No matching entries yet." else "No entries on " + day + ".")
        shown.take(limit).forEach { entry ->
            val prefix = when {
                entry.complete -> "Done · "
                entry.kind == DayKind.Alert && times.getValue(entry.id) <= now -> "Due · "
                else -> ""
            }
            if (category == DaySection.Memories && entry.photo.isNotEmpty()) DayPhoto(entry.photo)
            val details = if (entry.kind == DayKind.Notebook && entry.note.isNotEmpty())
                entry.note.substringBefore('\n').take(60) + " · " else ""
            TogetherTile(entry.title, prefix + entry.kind.label + " · " + details + entry.agendaLine(today, zone, selectedDay)) { focus = entry.id }
        }
        if (shown.size > limit) TextButton(onClick = { limit += 20 }) { Text("Show more") }
    }
}

@Composable
internal fun MyDayDialog(
    inbox: InboxController, state: MessengerState, open: (String) -> Unit, close: () -> Unit,
    section: DaySection = DaySection.All, seed: DayItem? = null,
) {
    val store = inbox.repository.historyStoreId(inbox.owner)
    val picker = dayPicker()
    val activity = LocalActivity.current as? ComponentActivity
    val photo = remember(inbox.owner, store, section, seed) {
        if (section == DaySection.Memories && seed == null)
            picker?.result?.takeIf { it.target.accepts(inbox.owner, store, SystemClock.elapsedRealtime()) }
        else null
    }
    DisposableEffect(photo) {
        if (photo != null && picker?.result === photo) picker?.clear()
        onDispose { photo?.takeOnce() }
    }
    val choosePhoto: ((String?, Long) -> Boolean)? = if (picker == null || activity == null || store == null) null
        else { id, time ->
            val opened = inbox.repository.historyStoreId(inbox.owner) == store &&
                picker.open(activity, inbox.owner, store, id, time)
            if (opened) close()
            opened
        }
    var initial by remember(seed, store) { mutableStateOf(seed) }
    var choose by remember { mutableStateOf<String?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { close() }
    CompositionLocalProvider(LocalSaveableStateRegistry provides null, LocalDayPicker provides choosePhoto) {
        Dialog(onDismissRequest = close, properties = DialogProperties(
            usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false)) {
            PrivateClipboardProvider {
            Column(Modifier.fillMaxSize().background(VxInk).safeDrawingPadding().imePadding().padding(horizontal = 14.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(section.label, color = VxWhite, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = close) { Text("Close") }
                }
                key(choose, inbox.owner, store) {
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        val id = choose
                        if (id == null) PersonalDay(inbox, seed = initial, section = section, photo = photo, share = { initial = null; choose = it.id }, close = close)
                        else {
                            TogetherHeading("Choose a chat")
                            TogetherHint("You’ll review the selected item inside the chat. Nothing is sent yet.")
                            TextButton(onClick = { choose = null }) { Text("Cancel") }
                            val rooms = state.rooms.filter { r -> !r.selfNotes && !r.contactKeyChanged &&
                                !r.sharedTimerUnavailable && r.sharedTextMillis == 0L && state.copy(selectedRoomId = r.id).canSend }
                            if (rooms.isEmpty()) TogetherHint("Open and verify an untimed conversation first.")
                            rooms.forEach { r ->
                                TogetherTile(r.title, if (r.isGroup) "Group · " + r.members.size + " members" else "Direct chat") {
                                    inbox.repository.historyStoreId(inbox.owner)?.let { store ->
                                        inbox.dayRoute = DayRoute(id, r.id, store)
                                        close()
                                        open(r.id)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
internal fun SharedDayBoard(
    session: TogetherSession, days: List<SharedDay>,
    earlier: ((Boolean, (EarlierSearchResult) -> Unit) -> Unit)?, busy: Boolean,
) {
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var limit by remember { mutableIntStateOf(24) }
    var history by remember { mutableStateOf(EarlierSearchResult.More) }
    var kind by remember { mutableStateOf<DayKind?>(null) }
    var date by remember { mutableStateOf<LocalDate?>(null) }
    var showDates by remember { mutableStateOf(false) }
    val zone = ZoneId.systemDefault()
    val records = remember(days, zone) { days.map { it to it.current.localCopy() } }
    TogetherField("Find a list, item or date", query) { query = it; limit = 24 }
    OutlinedButton(onClick = {
        showDates = !showDates
        date = null
        limit = 24
    }) { Text(if (showDates) "Show all dates" else "Shared calendar") }
    if (showDates) {
        DayCalendar(records.map { it.second }, date) { date = it; limit = 24; kind = null }
        TogetherHint("Dates come from messages in this conversation. A saved personal copy won’t follow later chat changes.")
    }
    DayKinds(DayKind.entries.filter { it.canShare }, kind) { kind = it; date = null; limit = 24 }
    val shown = remember(records, kind, query, date, zone) {
        val search = query.trim()
        val selected = date
        records.filter { (_, item) ->
            (kind == null || item.kind == kind) &&
                (selected == null || item.onDate(selected, zone)) &&
                (item.matches(search) || (!item.kind.list && item.summary.contains(search, true)))
        }
    }
    TogetherHint(shown.size.toString() + " matches in loaded chat messages. Earlier pages may add missing lists and updates.")
    when {
        history == EarlierSearchResult.Start -> TogetherHint("Start of conversation reached.")
        history == EarlierSearchResult.Limit -> TogetherHint("Reached the chat search limit of 5,000 messages.")
        earlier != null -> OutlinedButton(enabled = !busy && !loading, onClick = {
            loading = true
            earlier(true) { result -> loading = false; history = result }
        }) {
            Text(when {
                loading -> "Looking back…"
                history == EarlierSearchResult.Retry -> "Try earlier messages again"
                else -> "Load up to 500 earlier messages"
            })
        }
    }
    shown.take(limit).forEach { (day, item) ->
        TogetherTile(item.title, item.kind.label + " · " + item.summary) { session.openDay(day) }
    }
    if (shown.size > limit) TextButton(onClick = { limit += 24 }) { Text("Show more") }
}
