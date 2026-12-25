// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@Composable
internal fun OfficeInput(
    label: String, value: String, limit: Int, rows: Int = 1,
    keyboard: KeyboardType = KeyboardType.Text, tag: String = "", update: (String) -> Unit,
) {
    OutlinedTextField(value, { next ->
        if (next.length <= limit && (rows != 1 || '\n' !in next)) update(next)
    }, label = { Text(label) }, singleLine = rows == 1, minLines = rows, maxLines = if (rows == 1) 1 else 8,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().then(if (tag.isEmpty()) Modifier else Modifier.testTag(tag)),
        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = VxWhite, unfocusedTextColor = VxWhite,
            focusedLabelColor = VxBlue, unfocusedLabelColor = officeCaption))
}

@Composable
internal fun OfficeTick(label: String, checked: Boolean, enabled: Boolean = true, update: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = update)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text(label, color = if (checked) officeMint else VxWhite, modifier = Modifier.weight(1f).padding(start = 10.dp))
    }
}

@Composable
private fun OfficeMoment(title: String, epoch: Long, zone: ZoneId, clock: Boolean, update: (Long) -> Unit) {
    val context = LocalContext.current
    val at = Instant.ofEpochMilli(epoch).atZone(zone)
    var modal by remember { mutableStateOf<android.app.Dialog?>(null) }
    fun open(dialog: android.app.Dialog) {
        modal?.dismiss()
        modal = dialog
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.window?.protectVellivexContent()
        dialog.show()
    }
    DisposableEffect(Unit) { onDispose { modal?.dismiss() } }
    OfficeBox {
        OfficeHint(title)
        OfficeHeading(officeDate(epoch, clock, zone))
        if (clock) OfficeHint(zone.id)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                open(DatePickerDialog(context, { _, year, month, day ->
                    update(at.with(LocalDate.of(year, month + 1, day)).toInstant().toEpochMilli())
                }, at.year, at.monthValue - 1, at.dayOfMonth))
            }, modifier = Modifier.weight(1f)) { Text("Date") }
            if (clock) OutlinedButton(onClick = {
                open(TimePickerDialog(context, { _, hour, minute ->
                    update(at.withHour(hour).withMinute(minute).withSecond(0).withNano(0).toInstant().toEpochMilli())
                }, at.hour, at.minute, true))
            }, modifier = Modifier.weight(1f)) { Text("Time") }
        }
    }
}

@Composable
private fun OfficeLookup(
    title: String, entries: List<OfficeEntry>, subtitle: (OfficeEntry) -> String,
    pick: (OfficeEntry) -> Unit,
) {
    if (entries.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var limit by remember { mutableIntStateOf(8) }
    TextButton(onClick = { open = !open }) { Text(if (open) "Close selection" else title) }
    if (open) {
        val matches = entries.filter { it.title.contains(query.trim(), true) }
        if (entries.size > 8) OfficeInput("Find by name", query, 96) { query = it; limit = 8 }
        matches.take(limit).forEach { entry ->
            OfficeTile(entry.title, subtitle(entry)) { pick(entry); open = false; query = ""; limit = 8 }
        }
        if (matches.size > limit) TextButton(onClick = { limit += 8 }) { Text("Show more") }
        if (matches.isEmpty()) OfficeHint("No matches.")
    }
}

@Composable
private fun OfficePriceLines(state: OfficeState, form: OfficeForm) {
    val lines = form.lines
    fun save(index: Int, line: OfficeLineDraft) {
        state.form = form.copy(lines = lines.toMutableList().apply { set(index, line) })
    }
    OfficeHeading("Items and prices")
    lines.forEachIndexed { index, item ->
        OfficeBox {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Item " + (index + 1), modifier = Modifier.weight(1f))
                if (lines.size > 1) TextButton(onClick = {
                    state.form = form.copy(lines = lines.filterIndexed { i, _ -> i != index })
                }) { Text("Remove", color = VxCoral) }
            }
            OfficeInput("Description", item.label, 96, tag = "office_desc_" + index) { save(index, item.copy(label = it)) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(0.38f)) {
                    OfficeInput("Qty", item.units, 3, keyboard = KeyboardType.Number,
                        tag = "office_qty_" + index) { save(index, item.copy(units = it)) }
                }
                Box(Modifier.weight(0.62f)) {
                    OfficeInput("Unit price (£)", item.rate, 13, keyboard = KeyboardType.Decimal,
                        tag = "office_rate_" + index) { save(index, item.copy(rate = it)) }
                }
            }
            item.parse()?.let { Text("Line total   " + officePounds(it.total), color = officeMint) }
        }
    }
    if (lines.size < 12) {
        OfficeAction("Add another item", primary = false, tag = "office_add_line") {
            state.form = form.copy(lines = lines + OfficeLineDraft())
        }
        OfficeLookup("Use a saved price", state.book.rows.filter { it.kind == OfficeKind.Price }, { officePounds(it.pence) }) { price ->
            val line = OfficeLineDraft(price.title, "1", officeAmount(price.pence))
            val empty = lines.indexOfFirst { it == OfficeLineDraft() }
            if (empty >= 0) save(empty, line) else state.form = form.copy(lines = lines + line)
        }
    }
    val complete = lines.mapNotNull { it.parse() }
    if (complete.size == lines.size) OfficeHeading("Total   " + officePounds(complete.sumOf { it.total }))
}

@Composable
private fun OfficeWhen(state: OfficeState, form: OfficeForm) {
    val context = LocalContext.current
    val kind = form.kind
    if (kind.document) OfficeMoment("Issue date", form.issued, form.zone, false) {
        state.form = form.copy(issued = startOfOfficeDay(it, form.zone))
    }
    val caption = when (kind) {
        OfficeKind.Invoice -> "Payment due"
        OfficeKind.Quote -> "Valid until"
        OfficeKind.Bill -> "Next payment"
        OfficeKind.Appointment -> "Appointment"
        OfficeKind.FollowUp -> "Get in touch"
        OfficeKind.Hours -> "Work date"
        else -> "Purchase date"
    }
    OfficeMoment(caption, form.at, form.zone, kind.canRemind) { state.form = form.copy(at = it) }
    if (kind == OfficeKind.Bill) {
        OfficeHeading("Repeat")
        OfficeChips {
            OfficeCycle.entries.forEach { cycle ->
                FilterChip(selected = form.cycle == cycle, onClick = { state.form = form.copy(cycle = cycle) },
                    label = { Text(cycle.label) })
            }
        }
        if (form.cycle != OfficeCycle.Once) OfficeHint("Mark each payment yourself. Reminders continue on their schedule even if an earlier bill is still unpaid.")
    }
    if (kind.canRemind && form.previous?.done != true) {
        OfficeTick("Remind me on this phone", form.remind) {
            if (it) officeNotificationsOn(context, setup = true)
            state.form = form.copy(remind = it)
        }
        if (form.remind) {
            val current = form.previous?.alarm
            if (current != null && current.time != form.at && form.previous?.at == form.at && form.previous.cycle == form.cycle)
                OfficeHint("Next alert " + officeDate(current.time, true, form.zone))
            OfficeHint("The alert hides all details. Android may delay it. Use a separate alarm for anything critical.")
            if (!officeNotificationsOn(context)) {
                OfficeHint("Notifications are off. Save without an alert before leaving this screen. Reopen the record after changing settings.")
                TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }
                }) { Text("Notification settings") }
            }
        }
    }
}

@Composable
private fun OfficeValue(state: OfficeState, form: OfficeForm) {
    val kind = form.kind
    val amountLabel = when (kind) {
        OfficeKind.Budget -> "Monthly limit (£)"
        OfficeKind.Saving -> "Target (£)"
        OfficeKind.Split -> "Bill total (£)"
        OfficeKind.Price -> "Price each (£)"
        OfficeKind.Hours -> "Hourly rate (£), optional"
        OfficeKind.Debt -> "Original amount (£)"
        else -> "Amount (£)"
    }
    OfficeInput(amountLabel, form.amount, 13, keyboard = KeyboardType.Decimal, tag = "office_amount") {
        state.form = form.copy(amount = it)
    }
    if (kind == OfficeKind.Debt) {
        OfficeChips {
            FilterChip(!form.receivable, onClick = { state.form = form.copy(receivable = false) }, label = { Text("I owe them") })
            FilterChip(form.receivable, onClick = { state.form = form.copy(receivable = true) }, label = { Text("They owe me") })
        }
    }
    if (kind == OfficeKind.Debt || kind == OfficeKind.Saving)
        OfficeInput(if (kind == OfficeKind.Debt) "Already repaid (£)" else "Saved so far (£)",
            form.progress, 13, keyboard = KeyboardType.Decimal, tag = "office_progress") { state.form = form.copy(progress = it) }
    if (kind == OfficeKind.Split) {
        OfficeInput("Names, payer first", form.people, 984, rows = 4, tag = "office_people") { state.form = form.copy(people = it) }
        OfficeHint("One name per line. Include the payer in the split. Spare pennies go to the first names. This records the shares only. Log your own share in Expenses if needed.")
        if (form.changedSplit) OfficeHint("Changing names or the amount resets settlement ticks.")
    }
    if (kind == OfficeKind.Expense || kind == OfficeKind.Bill) {
        val budgets = state.book.rows.filter { it.kind == OfficeKind.Budget }
        if (budgets.isNotEmpty()) {
            val linked = budgets.firstOrNull { it.id == form.budget }
            OfficeHeading(linked?.let { "Budget · " + it.title } ?: "Outside a budget")
            OfficeLookup("Choose a budget", budgets, { officePounds(it.pence) + " each month" }) {
                state.form = form.copy(budget = it.id)
            }
            if (linked != null) TextButton(onClick = { state.form = form.copy(budget = "") }) { Text("Remove link") }
        }
    }
    if (kind == OfficeKind.Hours) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) {
            OfficeInput("Hours", form.hours, 2, keyboard = KeyboardType.Number, tag = "office_hours") {
                state.form = form.copy(hours = it)
            }
        }
        Box(Modifier.weight(1f)) {
            OfficeInput("Minutes", form.minutes, 2, keyboard = KeyboardType.Number, tag = "office_minutes") {
                state.form = form.copy(minutes = it)
            }
        }
    }
}

@Composable
internal fun OfficeEditor(state: OfficeState) {
    val form = state.form ?: return
    val kind = form.kind
    val context = LocalContext.current
    OfficeHeading((if (form.previous == null) "New " else "Edit ") + kind.label.lowercase())
    val label = when (kind) {
        OfficeKind.Customer -> "Customer name"
        OfficeKind.Debt -> "Person"
        OfficeKind.Budget -> "Budget name"
        OfficeKind.Reply -> "Private shortcut name"
        OfficeKind.Hours -> "Work or project"
        OfficeKind.Bill -> "Bill name"
        OfficeKind.Price -> "Product or service"
        else -> "Title"
    }
    OfficeInput(label, form.title, 96, tag = "office_title") { state.form = form.copy(title = it) }
    if (kind.document) {
        OfficeInput("Your business details", form.issuer, 256, rows = 3, tag = "office_issuer") {
            state.form = form.copy(issuer = it)
        }
        OfficeHint("Check these details every time. They appear on the document.")
    }
    if (kind.hasCustomer) {
        OfficeInput(if (kind.document) "Customer’s details" else "Customer, optional", form.customer,
            256, rows = if (kind.document) 3 else 1, tag = "office_customer") { state.form = form.copy(customer = it) }
        OfficeLookup("Use a customer name", state.book.rows.filter { it.kind == OfficeKind.Customer },
            { "Only the name will be copied." }) { state.form = form.copy(customer = it.title) }
    }
    if (kind == OfficeKind.Reply) OfficeInput("Reply", form.message, 700, rows = 4, tag = "office_reply") {
        state.form = form.copy(message = it)
    }
    if (kind.hasValue) OfficeValue(state, form)
    if (kind.hasDay) OfficeWhen(state, form)
    if (kind.document) {
        OfficePriceLines(state, form)
        OfficeInput("Message on document, optional", form.message, 700, rows = 3) { state.form = form.copy(message = it) }
        OfficeHint("Check the wording and all figures before sharing. The total adds the entered lines only. Numbers are local to this sign-in.")
    }
    val privateLabel = if (kind == OfficeKind.Customer) "Private contact details and notes" else "Private note, optional"
    OfficeInput(privateLabel, form.note, 800, rows = 3, tag = "office_note") { state.form = form.copy(note = it) }
    OfficeHint("Private notes stay out of shared text and PDFs. Leaving Messenger closes unsaved edits.")
    val result = form.result(state.book, System.currentTimeMillis())
    val ready = result.entry
    if (result.hint.isNotBlank()) OfficeHint(result.hint)
    if (ready?.kind == OfficeKind.Hours) OfficeHeading("Work value   " + officePounds(ready.total))
    if (ready?.kind == OfficeKind.Split) {
        val amounts = officeSplit(ready.pence, ready.members.size)
        ready.members.forEachIndexed { index, person -> OfficeHint(person.name + "   " + officePounds(amounts[index])) }
    }
    val notifyOk = !form.remind || (form.previous?.alarm != null && ready?.alarm == form.previous.alarm) ||
        officeNotificationsOn(context)
    val wording = if (kind.document && ready != null) "Save " + ready.reference else "Save"
    OfficeAction(wording, enabled = ready != null && notifyOk && !state.busy, tag = "office_save") {
        val fresh = form.result(state.book, System.currentTimeMillis())
        if (fresh.entry != null) state.persist(form.previous, fresh.entry) else state.error = fresh.hint
    }
}
