package com.vellivex.messenger

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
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
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.coroutines.launch

// A short-lived pointer carries no list or journal text across navigation.
// A fresh review inside the selected chat is still required before sharing.
internal class DayRoute(val id: String, val room: String, val store: String) {
    val until = android.os.SystemClock.elapsedRealtime() + 30_000L
}

private val sea = Color(0xFF73E5CC)
private val faint = Color(0xFFBAD4F0)

@Composable
internal fun DayChoices(inChat: Boolean, choose: (DayKind) -> Unit) {
    TogetherHeading(if (inChat) "Start here in the chat" else "New in My Day")
    listOf(DayKind.Todo to DayKind.Buy, DayKind.Alert to DayKind.Diary).forEach { pair ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (kind in listOf(pair.first, pair.second))
                OutlinedButton(onClick = { choose(kind) }, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 54.dp).testTag("new_" + kind.name),
                    contentPadding = PaddingValues(8.dp)) {
                    Text(when (kind) {
                        DayKind.Todo -> "To-do list"
                        DayKind.Buy -> "Shopping list"
                        DayKind.Alert -> "Reminder"
                        DayKind.Diary -> "Diary entry"
                    }, color = VxWhite, fontWeight = FontWeight.SemiBold)
                }
        }
    }
}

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
    Row(Modifier.fillMaxWidth().toggleable(selected, role = Role.Checkbox, onValueChange = action),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(selected, onCheckedChange = null)
        Text(label, color = if (selected) sea else VxWhite, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun DayRows(rows: List<DayRow>, removable: Boolean, update: (List<DayRow>) -> Unit): String {
    var add by remember { mutableStateOf("") }
    val next = rows + DayRow(add.trim())
    val ready = validDayRows(next)
    TogetherHint(rows.count { it.checked }.toString() + " of " + rows.size + " done")
    rows.forEachIndexed { index, row ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                DayTick(row.label, row.checked) { checked ->
                    update(rows.toMutableList().apply { set(index, row.copy(checked = checked)) })
                }
            }
            if (removable) TextButton(onClick = { update(rows.filterIndexed { i, _ -> i != index }) }) {
                Text("Remove")
            }
        }
    }
    if (rows.size < 40) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { TogetherField("Add an item", add) { add = it } }
            Button(onClick = { if (ready) { update(next); add = "" } }, enabled = ready) { Text("Add") }
        }
        if (add.isNotBlank() && !ready) TogetherHint("Use a different name for each item.")
    }
    return add
}

internal fun blankDay(kind: DayKind) = DayItem(kind, time = if (kind.list) 0 else
    ZonedDateTime.now().plusMinutes(if (kind == DayKind.Alert) 30L else 0L).withSecond(0).withNano(0)
        .toInstant().toEpochMilli())

@Composable
internal fun DayEditor(initial: DayItem, destination: String?, saving: Boolean = false, apply: (DayItem) -> Unit) {
    val context = LocalContext.current
    val shared = destination != null
    var item by remember(initial) { mutableStateOf(initial) }
    var notify by remember(initial) { mutableStateOf(!shared && (initial.alarm != null ||
        (initial.kind == DayKind.Alert && initial.title.isEmpty()))) }
    var pending = ""
    val enabled = if (notify) remember(notify, context) { dayAlertsEnabled(context) } else true
    TogetherHeading(if (shared) "For $destination" else "Private on this phone")
    TogetherField("Title", item.title) { item = item.copy(title = it) }
    if (item.kind.list) {
        pending = DayRows(item.rows, true) { item = item.copy(rows = it) }
        if (item.rows.isNotEmpty() && item.rows.any { it.checked }) {
            TextButton(onClick = { item = item.copy(rows = item.rows.map { it.copy(checked = false) }) }) { Text("Reset ticks") }
        }
    } else {
        DayTime(item.time) { item = item.copy(time = it) }
        OutlinedTextField(item.note, { if (it.length <= 2400) item = item.copy(note = it) },
            modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 9, label = { Text("Notes") },
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = VxWhite, unfocusedTextColor = VxWhite,
                focusedLabelColor = faint, unfocusedLabelColor = faint))
        if (!shared && !item.done) {
            DayTick("Remind me on this phone", notify) { notify = it }
            if (notify && item.kind == DayKind.Alert) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "Once", 1 to "Daily", 7 to "Weekly").forEach { (days, title) ->
                        FilterChip(selected = item.repeatDays == days,
                            onClick = { item = item.copy(repeatDays = days) }, label = { Text(title) })
                    }
                }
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
    val readyTime = (!notify && !(shared && item.kind == DayKind.Alert)) || item.time > System.currentTimeMillis()
    if (!readyTime) TogetherHint("Pick a future time for an alert.")
    val cleaned = item.copy(title = item.title.trim(), note = item.note.trim(), alarm = null, repeatDays = 0)
    val valid = cleaned.valid() && pending.isBlank() && (!shared || cleaned.forChat("0".repeat(16)) != null)
    if (pending.isNotBlank()) TogetherHint("Press Add to include the last item.")
    if (cleaned.title.isNotBlank() && !valid && pending.isBlank()) TogetherHint(
        if (item.kind.list && item.rows.isEmpty()) "Add at least one item." else "Shorten the text or remove special formatting.")
    if (shared) TogetherHint(if (item.kind.list)
        "Everyone in this chat can tick and add items. Only this chat gets the list."
        else "This sends one entry. Each person can choose a reminder for themselves after it’s sent.")
    Button(onClick = {
        if (readyTime && valid && !saving) {
            val job = if (!notify || item.done) null else if (initial.alarm != null && initial.time == item.time)
                initial.alarm else UUID.randomUUID().toString()
            apply(cleaned.copy(alarm = job, repeatDays = if (job != null) item.repeatDays else 0))
        }
    }, enabled = !saving && valid && readyTime && enabled, modifier = Modifier.fillMaxWidth()) {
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
    if (LocalInbox.current != null) TogetherTile(if (post.kind.list) "Keep a personal copy" else "Save or set my reminder",
        "One private copy. Later chat changes stay in the chat.") {
        session.dayImport = post.localCopy()
        session.page = TogetherPage.MyDay
    }
}

@Composable
internal fun PersonalDay(
    inbox: InboxController, direct: String? = null, seed: DayItem? = null, pick: String? = null,
    share: (DayItem) -> Unit, close: () -> Unit,
) {
    val repository = inbox.repository
    val owner = inbox.owner
    val store = repository.historyStoreId(owner)
    val scope = rememberCoroutineScope()
    var book by remember(owner, store) { mutableStateOf<DayBook?>(null) }
    var problem by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var focus by remember { mutableStateOf(pick) }
    var edit by remember { mutableStateOf(seed) }
    var deleting by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf<DayKind?>(null) }
    var day by remember { mutableStateOf<LocalDate?>(null) }
    var query by remember { mutableStateOf("") }
    var limit by remember { mutableIntStateOf(24) }
    LaunchedEffect(store, owner) {
        book = if (store == null) null else repository.loadMyDay(owner, store)
        problem = book == null
    }
    val loaded = book
    val selected = loaded?.entries?.firstOrNull { it.id == focus }
    fun update(before: DayItem?, after: DayItem?) {
        if (busy || store == null || loaded == null) return
        busy = true
        scope.launch {
            try {
                val fresh = repository.changeMyDay(owner, store, before, after)
                if (fresh == null) problem = true else {
                    book = fresh
                    problem = false
                    focus = after?.id
                    deleting = false
                    edit = null
                }
            } finally { busy = false }
        }
    }
    if (problem) TogetherHint("Couldn’t load or update this item. Reopen My Day and check your notification settings.")
    if (loaded == null) {
        if (!problem) TogetherHint("Opening My Day…")
        return
    }
    val editing = edit
    if (editing != null) {
        TogetherHeading(editing.kind.label)
        DayEditor(editing, null, busy) { update(selected, it) }
        TextButton(onClick = { if (seed != null && selected == null) close() else edit = null }, enabled = !busy) { Text("Cancel edit") }
    } else if (selected != null) {
        TextButton(onClick = { focus = null; deleting = false }, enabled = !busy) { Text("All of My Day") }
        TogetherHeading(selected.kind.label + " · Private")
        Text(selected.title, fontWeight = FontWeight.Bold, fontSize = 22.sp, color = VxWhite)
        TogetherHint(selected.summary)
        if (selected.kind.list) {
            selected.rows.forEachIndexed { i, row ->
                DayTick(row.label, row.checked) { checked ->
                    if (!busy) update(selected, selected.copy(rows = selected.rows.toMutableList().apply {
                        set(i, row.copy(checked = checked))
                    }))
                }
            }
        } else {
            if (selected.note.isNotBlank()) TogetherValue(selected.note)
            if (selected.alarm != null) TogetherHint(if (selected.time > System.currentTimeMillis())
                "An alert is scheduled on this phone." else "The alert time has passed.")
            if (selected.repeatDays > 0) TogetherHint(if (selected.repeatDays == 1)
                "Repeats daily on this phone. Sharing sends just the next date."
                else "Repeats weekly on this phone. Sharing sends just the next date.")
            if (selected.kind == DayKind.Alert && !selected.done && selected.repeatDays == 0) {
                TextButton(enabled = !busy, onClick = {
                    edit = selected.copy(time = System.currentTimeMillis() + 600_000L, alarm = UUID.randomUUID().toString())
                }) { Text("Set for 10 minutes from now") }
            }
            DayTick(if (selected.repeatDays > 0) "Complete and stop repeats" else "Completed", selected.done) { checked ->
                update(selected, selected.copy(done = checked, alarm = null, repeatDays = 0))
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
            val canShare = selected.forChat("0".repeat(16)) != null
            OutlinedButton(onClick = { share(selected) }, enabled = !busy && canShare, modifier = Modifier.fillMaxWidth()) {
                Text(if (direct == null) "Share in a chat" else "Review for $direct")
            }
            if (!canShare) TogetherHint("This item is too large or uses unsupported formatting. Shorten it before sharing.")
            if (selected.kind.list) TextButton(enabled = !busy, onClick = {
                focus = null
                edit = selected.newCopy().copy(rows = selected.rows.map { it.copy(checked = false) })
            }) { Text("Reuse as a fresh list") }
            TextButton(enabled = !busy, onClick = { deleting = true }) { Text("Delete", color = VxCoral) }
        }
    } else {
        if (focus != null) TogetherHint("That item is no longer available.")
        TogetherHint("Private on this phone. Signing out or deleting the app removes My Day and its reminders. Chat copies stay separate.")
        val today = LocalDate.now()
        DayChoices(false) { kind ->
            focus = null
            val fresh = blankDay(kind)
            edit = if (kind.list || day == null) fresh else fresh.copy(time = Instant.ofEpochMilli(fresh.time)
                .atZone(ZoneId.systemDefault()).with(checkNotNull(day)).toInstant().toEpochMilli())
        }
        val anchor = day ?: today
        val zone = ZoneId.systemDefault()
        fun localDate(item: DayItem) = Instant.ofEpochMilli(item.time).atZone(zone).toLocalDate()
        val dates = loaded.entries.filterNot { it.kind.list }.groupBy { localDate(it) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { day = anchor.minusWeeks(1) }) { Text("− week") }
            TextButton(onClick = { day = today; filter = null }) { Text("Today") }
            TextButton(onClick = { day = anchor.plusWeeks(1) }) { Text("+ week") }
        }
        val monday = anchor.minusDays((anchor.dayOfWeek.value - 1).toLong())
        TogetherHeading(anchor.month.name.lowercase().replaceFirstChar { it.uppercase() } + " " + anchor.year)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            repeat(7) { n ->
                val date = monday.plusDays(n.toLong())
                Column(Modifier.width(44.dp).background(if (date == day) Color(0xFF24518B) else VxRaised,
                    RoundedCornerShape(13.dp)).clickable { day = if (day == date) null else date; filter = null }
                    .padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(date.dayOfWeek.name.take(2), color = faint, fontSize = 12.sp)
                    Text(date.dayOfMonth.toString(), color = VxWhite, fontWeight = FontWeight.Bold)
                    Text(if (dates[date] != null) "●" else " ", color = sea, fontSize = 11.sp)
                }
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (listOf<DayKind?>(null) + DayKind.entries).forEach { kind ->
                FilterChip(selected = filter == kind && day == null, onClick = {
                    filter = kind; day = null; limit = 24
                }, label = { Text(kind?.label ?: "All") })
            }
        }
        TogetherField("Find in My Day", query, 80) { query = it; limit = 24 }
        val q = query.trim()
        val now = System.currentTimeMillis()
        val shown = loaded.entries.filter { entry ->
            (filter == null || entry.kind == filter) && (day == null || (!entry.kind.list && localDate(entry) == day)) &&
                (entry.title.contains(q, true) || entry.note.contains(q, true) || entry.rows.any { it.label.contains(q, true) })
        }.sortedWith(compareBy<DayItem> { it.complete }.thenBy {
            when {
                it.kind == DayKind.Alert && it.time <= now -> 0
                !it.kind.list && it.time >= now -> 1
                it.kind.list -> 2
                else -> 3
            }
        }.thenBy { if (it.kind == DayKind.Diary && it.time < now) -it.time else it.time })
        if (shown.isEmpty()) TogetherHint(if (day == null) "No matching entries yet." else "No entries on " + anchor.toString() + ".")
        shown.take(limit).forEach { entry ->
            val prefix = when {
                entry.complete -> "Done · "
                entry.kind == DayKind.Alert && entry.time <= now -> "Due · "
                else -> ""
            }
            TogetherTile(entry.title, prefix + entry.kind.label + " · " + entry.summary) { focus = entry.id }
        }
        if (shown.size > limit) TextButton(onClick = { limit += 24 }) { Text("Show more") }
    }
}

@Composable
internal fun MyDayDialog(inbox: InboxController, state: MessengerState, open: (String) -> Unit, close: () -> Unit) {
    var choose by remember { mutableStateOf<String?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { close() }
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        Dialog(onDismissRequest = close, properties = DialogProperties(
            usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false)) {
            Column(Modifier.fillMaxSize().background(VxInk).safeDrawingPadding().imePadding().padding(horizontal = 14.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("My Day", color = VxWhite, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = close) { Text("Close") }
                }
                key(choose) {
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        val id = choose
                        if (id == null) PersonalDay(inbox, share = { choose = it.id }, close = close)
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
    TogetherField("Find a list, item or date", query) { query = it; limit = 24 }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (listOf<DayKind?>(null) + DayKind.entries).forEach { k ->
            FilterChip(selected = kind == k, onClick = { kind = k; limit = 24 }, label = { Text(k?.label ?: "All") })
        }
    }
    val shown = remember(days, kind, query) {
        val search = query.trim()
        days.filter { day ->
            val post = day.current
            (kind == null || post.kind == kind) && (post.title.contains(search,true) ||
                post.rows.any { it.label.contains(search,true) } || post.note.contains(search,true) ||
                (!post.kind.list && localStamp(post.localCopy().time).contains(search,true)))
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
    shown.take(limit).forEach { day ->
        val current = day.current
        TogetherTile(current.title, current.kind.label + " · " + current.localCopy().summary) { session.openDay(day) }
    }
    if (shown.size > limit) TextButton(onClick = { limit += 24 }) { Text("Show more") }
}
