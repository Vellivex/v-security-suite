// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal val officeMint = Color(0xFF80E5C5)
internal val officeCaption = Color(0xFFC2D7E3)
internal val officeMonthLabel = DateTimeFormatter.ofPattern("MMMM uuuu", Locale.UK)

internal enum class OfficePage {
    Home, Create, Details, Edit, Delete, MarkPaid, Review, Export, Discard,
}

@Stable
internal class OfficeState(
    val access: OfficeStorage,
    private val scope: CoroutineScope,
    initialBusiness: Boolean,
    val close: () -> Unit,
    private val review: ((String) -> Unit)?,
) {
    val canReview get() = review != null
    var business by mutableStateOf(initialBusiness)
    var screen by mutableStateOf(OfficePage.Home)
    var book by mutableStateOf(OfficeBook())
    var loaded by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var message by mutableStateOf("")
    var error by mutableStateOf("")
    var selected by mutableStateOf<OfficeEntry?>(null)
    var form by mutableStateOf<OfficeForm?>(null)
    var month by mutableStateOf(YearMonth.now())
    var scopeMonth by mutableStateOf(false)
    var query by mutableStateOf("")
    var filter by mutableStateOf<OfficeKind?>(null)
    var dueOnly by mutableStateOf(false)
    var shown by mutableIntStateOf(24)
    private var returnTo by mutableStateOf(OfficePage.Home)

    fun page(target: OfficePage) {
        screen = target
        error = ""
        message = ""
    }

    fun back() {
        if (busy) return
        when (screen) {
            OfficePage.Home -> close()
            OfficePage.Edit -> page(OfficePage.Discard)
            OfficePage.Discard -> page(OfficePage.Edit)
            OfficePage.Details, OfficePage.Create -> home()
            else -> page(OfficePage.Details)
        }
    }

    fun home() {
        selected = null
        form = null
        page(OfficePage.Home)
    }

    fun discard() {
        form = null
        page(returnTo)
    }

    fun details(row: OfficeEntry) {
        if (!busy && row in book.rows) {
            form = null
            selected = row
            business = row.kind.business
            page(OfficePage.Details)
        }
    }

    fun edit(row: OfficeEntry) {
        returnTo = screen
        form = OfficeForm(row.kind, row)
        page(OfficePage.Edit)
    }

    fun create(kind: OfficeKind, basedOn: OfficeEntry? = null) {
        returnTo = screen
        form = newOfficeForm(kind, book, basedOn)
        page(OfficePage.Edit)
    }

    suspend fun load() {
        try {
            book = access.read()
            loaded = true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "Couldn’t unlock these records. Reopen from the signed-in inbox." }
    }

    private fun perform(failure: String, block: suspend () -> Unit) {
        if (busy || !loaded) return
        error = ""
        message = ""
        busy = true
        scope.launch {
            try {
                check(access.active())
                block()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = failure }
            finally { busy = false }
        }
    }

    fun persist(before: OfficeEntry?, after: OfficeEntry?, payBill: Boolean = false) {
        val initial = book
        perform("Couldn’t save. Check reminder permissions and storage space. Reopen if a record changed.") {
            val next = if (payBill) initial.markBillPaid(checkNotNull(before), System.currentTimeMillis())
                else initial.change(before, after)
            access.save(initial, next)
            book = next
            form = null
            selected = if (payBill) next.rows.single { it.id == before?.id } else after
            if (selected != null) {
                page(OfficePage.Details)
                if (payBill) message = "Payment recorded as a personal expense."
            } else home()
        }
    }

    fun stage(row: OfficeEntry, preview: String) {
        val handler = review ?: return
        val period = month
        perform("The record or chat changed. Reopen and review the latest version.") {
            check(access.read().draft(row, period) == preview && access.active())
            handler(preview)
        }
    }

    fun write(context: Context, row: OfficeEntry, target: OfficePdfTarget) {
        perform("Couldn’t write this PDF. Check the selected file and choose a new location.") {
            exportOfficePdf(context.applicationContext, access, target, row)
            OfficePdfPicker.forget()
            page(OfficePage.Details)
            message = "PDF saved. The exported copy is outside Messenger."
        }
    }
}

@Composable
internal fun MessengerOfficeDialog(
    inbox: InboxController, business: Boolean, close: () -> Unit, review: ((String) -> Unit)? = null,
) {
    val app = LocalContext.current.applicationContext
    val store = inbox.repository.historyStoreId(inbox.owner)
    if (store == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val latestClose by rememberUpdatedState(close)
    val latestReview by rememberUpdatedState(review)
    val hasReview = review != null
    val scope = rememberCoroutineScope()
    val state = remember(inbox.owner, store, inbox, hasReview) {
        OfficeState(OfficeAccess(app, inbox, store), scope, business, { latestClose() },
            if (hasReview) ({ body: String -> checkNotNull(latestReview).invoke(body) }) else null)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { latestClose() }
    OfficeDialogBody(state)
}

@Composable
internal fun OfficeDialogBody(state: OfficeState) {
    LaunchedEffect(state) { state.load() }
    Dialog(onDismissRequest = { state.back() }, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false,
    )) {
        val holder = LocalView.current.parent as? DialogWindowProvider
        DisposableEffect(holder) { holder?.window?.protectVellivexContent(); onDispose {} }
        CompositionLocalProvider(LocalSaveableStateRegistry provides null, *privateClipboardValues()) {
            Surface(color = VxInk, contentColor = VxWhite) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 16.dp)
                    .testTag("office_root")) {
                    OfficeTop(state)
                    if (state.busy || !state.loaded && state.error.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (state.error.isNotEmpty()) Text(state.error, color = VxCoral, modifier = Modifier.padding(vertical = 8.dp))
                    if (state.message.isNotEmpty()) Text(state.message, color = officeMint, modifier = Modifier.padding(vertical = 8.dp))
                    if (state.loaded && !state.busy) key(state.screen, state.selected?.id, state.business) {
                        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 30.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            val selected = state.selected
                            when (state.screen) {
                                OfficePage.Home -> OfficeHome(state)
                                OfficePage.Create -> OfficeTypes(state)
                                OfficePage.Edit -> if (state.form != null) OfficeEditor(state)
                                OfficePage.Discard -> {
                                    OfficeHeading("Discard unsaved changes?")
                                    OfficeHint("Saved records will stay on this phone.")
                                    OfficeAction("Keep editing") { state.back() }
                                    OfficeAction("Discard changes", primary = false) { state.discard() }
                                }
                                else -> if (selected != null) OfficeDetails(state, selected)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OfficeTop(state: OfficeState) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (state.screen != OfficePage.Home && state.screen != OfficePage.Discard)
            TextButton(onClick = { state.back() }, enabled = !state.busy) { Text("Back") }
        Text(if (state.business) "Business" else "Money", fontSize = 23.sp, color = VxWhite,
            fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        if (state.screen != OfficePage.Edit) TextButton(onClick = state.close,
            enabled = !state.busy, modifier = Modifier.testTag("office_close")) { Text("Close") }
    }
}

@Composable
internal fun OfficeHeading(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = VxWhite)
}

@Composable
internal fun OfficeHint(text: String) {
    Text(text, color = officeCaption, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun OfficeAction(text: String, primary: Boolean = true, enabled: Boolean = true, tag: String = "",
    action: () -> Unit) {
    val modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).then(if (tag.isEmpty()) Modifier else Modifier.testTag(tag))
    if (primary) Button(onClick = action, enabled = enabled, modifier = modifier) { Text(text) }
    else OutlinedButton(onClick = action, enabled = enabled, modifier = modifier) { Text(text) }
}

@Composable
internal fun OfficeBox(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(VxPanel).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp), content = content)
}

@Composable
internal fun OfficeTile(title: String, body: String, tag: String = "", action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(VxPanel)
        .clickable(onClick = action).then(if (tag.isBlank()) Modifier else Modifier.testTag(tag))
        .padding(vertical = 13.dp, horizontal = 15.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = VxWhite, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(body, color = officeCaption, style = MaterialTheme.typography.bodyMedium)
        }
        Text("›", color = VxBlue, fontSize = 23.sp, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
internal fun OfficeChips(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
private fun OfficeTypes(state: OfficeState) {
    OfficeHeading(if (state.business) "Add a business record" else "Add a money record")
    OfficeKind.entries.filter { it.business == state.business }.forEach { choice ->
        OfficeTile(choice.label, choice.tip, "office_add_" + choice.name) { state.create(choice) }
    }
}

internal fun officeDuration(minutes: Int) = (minutes / 60).toString() + "h " + (minutes % 60) + "m"

internal fun OfficeEntry.subtitle(book: OfficeBook, month: YearMonth): String {
    val amount = officePounds(total)
    return when (kind) {
        OfficeKind.Budget -> officeBalance(pence - book.spent(this, month))
        OfficeKind.Expense, OfficeKind.Cost -> amount + " · " + officeDate(at, zone = zone)
        OfficeKind.Split -> officePounds(remaining) + " to collect · " + members.size + " people"
        OfficeKind.Bill -> amount + " · " + if (done) "Paid" else officeDate(at, true, zone)
        OfficeKind.Debt -> (if (receivable) "Owes you " else "You owe ") + officePounds(remaining)
        OfficeKind.Saving -> officePounds(progress) + " of " + amount
        OfficeKind.Customer -> "Private contact"
        OfficeKind.Quote -> reference + " · " + customer.substringBefore('\n') + " · " + amount
        OfficeKind.Invoice -> reference + " · " + amount + if (done) " · Paid" else " · Due " + officeDate(at, zone = zone)
        OfficeKind.Appointment, OfficeKind.FollowUp -> if (done) "Complete" else officeDate(at, true, zone)
        OfficeKind.Hours -> officeDuration(minutes) + " · " + amount
        OfficeKind.Price -> amount
        OfficeKind.Reply -> "Saved wording"
    }
}

@Composable
private fun OfficeSummary(state: OfficeState, rows: List<OfficeEntry>) {
    val period = rows.filter { it.at > 0 && officeMonth(it.at, it.zone) == state.month }
    val spending = period.filter { it.kind == if (state.business) OfficeKind.Cost else OfficeKind.Expense }.sumOf { it.pence }
    val times = period.filter { it.kind == OfficeKind.Hours }
    val open = rows.filter { it.kind == OfficeKind.Invoice && !it.done }
    val owed = rows.filter { it.kind == OfficeKind.Debt }
    val tone = if (state.business) VxSky else officeMint
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(23.dp))
        .background(Brush.linearGradient(listOf(if (state.business) Color(0xFF1B415E) else Color(0xFF16484B), VxPanel)))
        .padding(horizontal = 17.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { state.month = state.month.minusMonths(1) },
                enabled = state.month.year > 1970, contentPadding = PaddingValues(0.dp)) { Text("Prev") }
            Text(state.month.format(officeMonthLabel), color = tone, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            TextButton(onClick = { state.month = state.month.plusMonths(1) },
                enabled = state.month.year < 2199, contentPadding = PaddingValues(0.dp)) { Text("Next") }
        }
        Text(if (state.business) "Business expenses" else "Personal spending", color = officeCaption)
        Text(officePounds(spending), fontWeight = FontWeight.Bold, fontSize = 30.sp, lineHeight = 36.sp, color = VxWhite)
        if (state.business) {
            Text("Time logged   " + officeDuration(times.sumOf { it.minutes }) + " · " + officePounds(times.sumOf { it.total }), color = VxWhite)
            HorizontalDivider(color = VxRaised)
            Text("All unpaid invoices   " + officePounds(open.sumOf { it.total }), color = tone)
        } else {
            val planned = rows.filter { it.kind == OfficeKind.Budget }.sumOf { it.pence }
            if (planned > 0) {
                val budgeted = period.filter { it.kind == OfficeKind.Expense && it.budget.isNotEmpty() }.sumOf { it.pence }
                Text(officeBalance(planned - budgeted) + " across budgets", color = tone)
                if (spending > budgeted) OfficeHint(officePounds(spending - budgeted) + " outside budgets")
            }
            if (owed.isNotEmpty()) {
                HorizontalDivider(color = VxRaised)
                Text("Open IOUs", color = officeCaption)
                Text("You owe   " + officePounds(owed.filterNot { it.receivable }.sumOf { it.remaining }), color = VxWhite)
                Text("Owed to you   " + officePounds(owed.filter { it.receivable }.sumOf { it.remaining }), color = VxWhite)
            }
        }
        if (state.month != YearMonth.now()) TextButton(onClick = { state.month = YearMonth.now() }) { Text("This month") }
    }
}

@Composable
private fun OfficeHome(state: OfficeState) {
    val rows = state.book.rows.filter { it.kind.business == state.business }
    val target by OfficePdfPicker.selected.collectAsState()
    val ready = target?.takeIf { state.access.store == it.store && OfficePdfPicker.valid(it) }
    if (ready != null) {
        val doc = rows.singleOrNull { it.id == ready.row && it.kind.document }
        if (doc != null) {
            OfficeTile("Finish saving PDF", "Review " + doc.reference + " and confirm the selected file.") {
                state.details(doc)
                state.page(OfficePage.Export)
            }
            TextButton(onClick = { OfficePdfPicker.forget() }) { Text("Cancel PDF export") }
        }
    }
    OfficeSummary(state, rows)
    OfficeAction(if (state.business) "New business record" else "New money record", tag = "office_new") { state.page(OfficePage.Create) }
    OfficeChips {
        val options = if (state.business) listOf(OfficeKind.Customer, OfficeKind.Quote, OfficeKind.Invoice, OfficeKind.Hours)
            else listOf(OfficeKind.Expense, OfficeKind.Bill, OfficeKind.Split, OfficeKind.Budget)
        options.forEach { option ->
            AssistChip(onClick = { state.create(option) }, label = { Text("+ " + option.label) },
                modifier = Modifier.testTag("office_quick_" + option.name))
        }
    }
    OfficeHint("Private to this sign-in on this phone. Signing out removes these records. Changes stay here unless you share a copy.")
    if (rows.isEmpty()) {
        OfficeBox {
            OfficeHeading(if (state.business) "Start with a customer or quote" else "Set your first monthly budget")
            OfficeHint(if (state.business) "Keep a price list, draft an estimate and turn it into a numbered PDF."
                else "Choose a category and monthly limit. Link expenses to see how much is left. All amounts are entered manually in GBP.")
        }
        return
    }
    val now = System.currentTimeMillis()
    val due = rows.count { it.isDue(now) }
    OfficeHeading(if (state.business) "Your business records" else "Your money records")
    OfficeInput("Find a record", state.query, 100, tag = "office_search") { state.query = it; state.shown = 24 }
    OfficeChips {
        FilterChip(selected = !state.dueOnly && state.filter == null && !state.scopeMonth, onClick = {
            state.dueOnly = false; state.filter = null; state.scopeMonth = false
        }, label = { Text("All") })
        FilterChip(selected = state.dueOnly, onClick = { state.dueOnly = !state.dueOnly },
            label = { Text("Due now · " + due) })
        FilterChip(selected = state.scopeMonth, onClick = { state.scopeMonth = !state.scopeMonth },
            label = { Text(state.month.format(officeMonthLabel)) })
        OfficeKind.entries.filter { k -> rows.any { it.kind == k } }.forEach { k ->
            FilterChip(selected = state.filter == k, onClick = { state.filter = if (state.filter == k) null else k },
                label = { Text(k.label) })
        }
    }
    val query = state.query.trim()
    val filtered = rows.filter { r ->
        (!state.dueOnly || r.isDue(now)) && (state.filter == null || state.filter == r.kind) &&
            (!state.scopeMonth || (r.at > 0 && officeMonth(r.at, r.zone) == state.month)) &&
            (query.isBlank() || listOf(r.title, r.note, r.message, r.customer, if (r.kind.document) r.reference else "")
                .any { it.contains(query, true) } || r.members.any { it.name.contains(query, true) } ||
                r.lines.any { it.label.contains(query, true) })
    }.sortedBy { if (it.kind.canRemind && !it.done) it.at else Long.MAX_VALUE }
    if (filtered.isEmpty()) OfficeHint("No matches. Clear the search or choose All.")
    filtered.take(state.shown).forEach { row ->
        OfficeTile(row.title, (if (row.isDue(now)) "Due · " else "") + row.kind.label + " · " +
            row.subtitle(state.book, state.month)) { state.details(row) }
    }
    if (filtered.size > state.shown) TextButton(onClick = { state.shown += 24 }) { Text("Show more") }
}
