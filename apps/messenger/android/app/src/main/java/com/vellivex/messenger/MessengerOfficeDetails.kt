// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
private fun OfficeBudget(state: OfficeState, row: OfficeEntry) {
    val spent = state.book.spent(row, state.month)
    val remaining = row.pence - spent
    val expenses = state.book.rows.filter { it.kind == OfficeKind.Expense &&
        it.budget == row.id && officeMonth(it.at, it.zone) == state.month }
    OfficeBox {
        OfficeHint(state.month.format(officeMonthLabel))
        Text(officeBalance(remaining), fontSize = 23.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold,
            color = if (remaining < 0) VxCoral else officeMint)
        LinearProgressIndicator(progress = { (spent.toFloat() / row.pence).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(), color = if (remaining < 0) VxCoral else officeMint, trackColor = VxRaised)
        OfficeHint(officePounds(spent) + " spent · " + officePounds(row.pence) + " limit")
        OfficeHint("One limit applies to every month. Only recorded expenses linked to this budget count.")
    }
    OfficeAction("Add expense", primary = false, enabled = !state.busy) { state.create(OfficeKind.Expense, row) }
    OfficeAction("Add bill", primary = false, enabled = !state.busy) { state.create(OfficeKind.Bill, row) }
    if (expenses.isNotEmpty()) {
        OfficeHeading("Linked expenses · " + expenses.size)
        expenses.take(6).forEach { OfficeHint(it.title + " · " + officePounds(it.pence)) }
        if (expenses.size > 6) OfficeHint("See all purchases under Expense on the Money screen.")
    }
}

@Composable
private fun OfficeProgress(state: OfficeState, row: OfficeEntry) {
    val saving = row.kind == OfficeKind.Saving
    var amount by remember(row) { mutableStateOf("") }
    val delta = officePence(amount)
    OfficeBox {
        OfficeHeading(when {
            saving -> "Savings progress"
            row.receivable -> "Owed to you"
            else -> "You owe"
        })
        Text(officePounds(row.remaining) + " left", color = officeMint, fontWeight = FontWeight.Bold, fontSize = 22.sp)
        LinearProgressIndicator(progress = { row.progress.toFloat() / row.pence }, modifier = Modifier.fillMaxWidth(),
            color = officeMint, trackColor = VxRaised)
        OfficeHint(officePounds(row.progress) + (if (saving) " saved of " else " repaid of ") + officePounds(row.pence))
        if (row.remaining > 0L) {
            OfficeInput(if (saving) "Add savings (£)" else "Add repayment (£)", amount, 13,
                keyboard = KeyboardType.Decimal, tag = "office_increment") { amount = it }
            if (delta != null && delta > row.remaining) OfficeHint("This is more than the remaining amount.")
            OfficeAction(if (saving) "Record savings" else "Record repayment", primary = false,
                enabled = !state.busy && delta != null && delta in 1..row.remaining) {
                if (delta != null && delta in 1..row.remaining)
                    state.persist(row, row.copy(progress = row.progress + delta))
            }
        } else OfficeHint(if (saving) "Goal reached." else "Settled.")
        OfficeHint("These entries track progress only. They never move money or change expenses.")
    }
}

@Composable
private fun OfficeSplit(state: OfficeState, row: OfficeEntry) {
    val shares = officeSplit(row.pence, row.members.size)
    OfficeBox {
        OfficeHint(officeDate(row.at, zone = row.zone))
        OfficeHeading(row.members[0].name + " paid " + officePounds(row.pence))
        OfficeHint("Payer’s share   " + officePounds(shares[0]))
        HorizontalDivider()
        row.members.forEachIndexed { index, person ->
            if (index > 0) OfficeTick(person.name + "   " + officePounds(shares[index]), person.settled, !state.busy) { value ->
                state.persist(row, row.copy(members = row.members.toMutableList().apply {
                    set(index, person.copy(settled = value))
                }))
            }
        }
        Text(officePounds(row.remaining) + " to collect", color = officeMint, fontWeight = FontWeight.SemiBold)
        OfficeHint("Tick a name when they settle. Settlement ticks stay private. A shared copy shows everyone’s original share.")
    }
}

@Composable
private fun OfficeDocument(row: OfficeEntry) {
    OfficeBox {
        Text(row.reference, color = VxSky, fontWeight = FontWeight.Bold)
        OfficeHeading(row.title)
        OfficeHint("Issued " + officeDate(row.issued, zone = row.zone))
        OfficeHint((if (row.kind == OfficeKind.Quote) "Valid until " else "Due ") + officeDate(row.at, zone = row.zone))
        HorizontalDivider()
        OfficeHint("From")
        Text(row.issuer)
        OfficeHint("For")
        Text(row.customer)
        HorizontalDivider()
        row.lines.forEach { line ->
            Text(line.label)
            OfficeHint(line.count.toString() + " × " + officePounds(line.unit) + "   ·   " + officePounds(line.total))
        }
        HorizontalDivider()
        Text("Total (GBP)   " + officePounds(row.total), color = officeMint, fontSize = 19.sp, fontWeight = FontWeight.Bold)
        if (row.message.isNotEmpty()) Text(row.message)
    }
}

@Composable
private fun OfficeExport(state: OfficeState, row: OfficeEntry) {
    val context = LocalContext.current
    val activity = LocalActivity.current as? ComponentActivity
    val selected by OfficePdfPicker.selected.collectAsState()
    val ready = selected?.takeIf { it.row == row.id && it.store == state.access.store && OfficePdfPicker.valid(it) }
    OfficeHeading("Review your PDF")
    OfficeHint("This is an unencrypted copy. Your chosen storage provider may sync it. Signing out or wiping Messenger won’t remove it.")
    OfficeDocument(row)
    if (ready != null) {
        OfficeHint("Use the file just chosen in Android, or choose again. Only the details above will be written.")
        OfficeAction("Save PDF to selected file", enabled = !state.busy, tag = "office_write_pdf") {
            if (OfficePdfPicker.valid(ready)) state.write(context, row, ready)
            else state.error = "The file selection expired. Choose the file again."
        }
        TextButton(onClick = { OfficePdfPicker.forget() }, enabled = !state.busy) { Text("Cancel file selection") }
    } else {
        OfficeHint("Choose a file and then reopen Business within five minutes. Select Finish saving PDF to check and save. Until then the selected file may be empty.")
    }
    OfficeAction(if (ready == null) "Choose PDF file" else "Choose another file",
        enabled = !state.busy && activity != null, primary = ready == null, tag = "office_select_pdf") {
        if (activity != null && state.access.active()) runCatching { OfficePdfPicker.choose(activity, state.access.store, row) }
            .onFailure { state.error = "Android couldn’t open the file picker." }
    }
}

@Composable
private fun OfficeReview(state: OfficeState, row: OfficeEntry) {
    val draft = state.book.draft(row, state.month)
    OfficeHeading("Review text for chat")
    if (draft == null) {
        OfficeHint("This record is too long or contains reserved chat formatting. Shorten the text before sharing.")
        return
    }
    OfficeBox { Text(draft, color = VxWhite) }
    OfficeHint("Only the text above goes to your draft. Check the destination before sending. Changes here won’t update a shared copy.")
    if (state.canReview) OfficeAction("Use in chat draft", enabled = !state.busy, tag = "office_to_draft") {
        state.stage(row, draft)
    } else OfficeHint("To use this in a draft, open Money or Business inside the conversation and choose this record.")
}

@Composable
private fun OfficeCustomer(state: OfficeState, row: OfficeEntry) {
    val linked = state.book.rows.filter { it.kind.hasCustomer && it.customer.substringBefore('\n') == row.title }
    OfficeChips {
        listOf(OfficeKind.Quote, OfficeKind.Invoice, OfficeKind.Appointment, OfficeKind.FollowUp, OfficeKind.Hours)
            .forEach { option ->
                AssistChip(onClick = { state.create(option, row) }, enabled = !state.busy,
                    label = { Text("+ " + option.label) })
            }
    }
    if (linked.isNotEmpty()) {
        OfficeHeading("Same customer name · " + linked.size)
        OfficeHint("Matched by the first line only. Renaming this customer leaves older records unchanged.")
        linked.take(8).forEach { contact ->
            OfficeTile(contact.title, contact.kind.label + " · " + contact.subtitle(state.book, state.month)) {
                state.details(contact)
            }
        }
        if (linked.size > 8) OfficeHint("Search for the customer on the Business screen to see more.")
    }
}

@Composable
private fun OfficeSummaryDetails(state: OfficeState, row: OfficeEntry) {
    val kind = row.kind
    OfficeHint(kind.label + " · Private on this phone")
    if (!kind.document) Text(row.title, fontSize = 23.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold)
    when {
        kind.document -> OfficeDocument(row)
        kind == OfficeKind.Budget -> OfficeBudget(state, row)
        kind == OfficeKind.Debt || kind == OfficeKind.Saving -> OfficeProgress(state, row)
        kind == OfficeKind.Split -> OfficeSplit(state, row)
        kind == OfficeKind.Reply -> OfficeBox { Text(row.message) }
        kind == OfficeKind.Hours -> {
            OfficeHint(officeDate(row.at, zone = row.zone))
            OfficeHeading(officeDuration(row.minutes) + " · " + officePounds(row.pence) + " per hour")
            OfficeHint("Work value   " + officePounds(row.total))
        }
        kind != OfficeKind.Customer -> OfficeHeading(row.subtitle(state.book, state.month))
    }
    if (row.note.isNotEmpty()) OfficeBox {
        OfficeHint(if (kind == OfficeKind.Customer) "Private contact details and notes" else "Private note")
        Text(row.note)
    }
    if (!kind.document && row.customer.isNotBlank()) OfficeHint("Customer · " + row.customer)
    if (row.budget.isNotBlank()) state.book.rows.find { it.id == row.budget }?.let {
        OfficeHint("Budget · " + it.title)
    }
    if (row.cycle != OfficeCycle.Once) OfficeHint("Repeats · " + row.cycle.label)
    if (row.alarm != null) OfficeHint("Alert · " + officeDate(row.alarm.time, true, row.zone))
    if (kind == OfficeKind.Customer) OfficeCustomer(state, row)
    if (kind == OfficeKind.Invoice) OfficeHint(if (row.done) "Marked paid on this phone." else "Awaiting payment.")
    if (kind == OfficeKind.Bill && !row.done) {
        OfficeAction("Record a payment", enabled = !state.busy, tag = "office_pay_bill") { state.page(OfficePage.MarkPaid) }
    } else if (kind.meeting || kind == OfficeKind.Invoice) {
        val label = if (kind == OfficeKind.Invoice) "Marked paid" else "Completed"
        OfficeTick(label, row.done, !state.busy) { state.persist(row, row.copy(done = it, alarm = null)) }
        if (row.done) OfficeHint("Reopening does not restart reminders. Edit to set a new alert.")
    }
    if (kind == OfficeKind.Quote || kind == OfficeKind.Price || kind == OfficeKind.Hours && row.total > 0) {
        OfficeAction("Create invoice", enabled = !state.busy, tag = "office_convert") {
            state.create(OfficeKind.Invoice, row)
        }
    }
    if (kind.document) OfficeAction("Export PDF", enabled = !state.busy, tag = "office_export") { state.page(OfficePage.Export) }
    if (kind.shareable) OfficeAction("Review text for chat", primary = false, enabled = !state.busy,
        tag = "office_preview") { state.page(OfficePage.Review) }
    if (kind != OfficeKind.Bill || !row.done) {
        OfficeAction("Edit", primary = false, enabled = !state.busy, tag = "office_edit") { state.edit(row) }
        if (kind.document) OfficeHint("Editing retains the document number. Existing PDF files and chat copies stay unchanged.")
    }
    TextButton(onClick = { state.page(OfficePage.Delete) }, enabled = !state.busy) { Text("Delete", color = VxCoral) }
}

@Composable
internal fun OfficeDetails(state: OfficeState, row: OfficeEntry) {
    when (state.screen) {
        OfficePage.Details -> OfficeSummaryDetails(state, row)
        OfficePage.Review -> OfficeReview(state, row)
        OfficePage.Export -> OfficeExport(state, row)
        OfficePage.MarkPaid -> {
            OfficeHeading("Record " + officePounds(row.pence) + " for " + row.title + "?")
            OfficeHint("This adds a personal expense dated today. No money moves.")
            val next = officeNext(row.anchor, row.cycle, row.at, row.zone)
            if (next == null) OfficeHint("This bill will be marked paid and its alert cancelled.")
            else OfficeHint("The next payment will be due " + officeDate(next, true, row.zone) +
                ". If it’s already overdue, record it separately.")
            OfficeAction("Record payment", enabled = !state.busy, tag = "office_confirm_paid") {
                state.persist(row, null, payBill = true)
            }
            OfficeAction("Cancel", primary = false, enabled = !state.busy) { state.back() }
        }
        OfficePage.Delete -> {
            OfficeHeading("Delete " + row.title + "?")
            OfficeHint("This removes one record and its alert from this phone. Other records, shared copies and exported files stay in place.")
            if (row.kind == OfficeKind.Budget) OfficeHint("Linked expenses and bills will be kept outside a budget.")
            OfficeAction("Delete record", enabled = !state.busy, tag = "office_delete") {
                state.persist(row, null)
            }
            OfficeAction("Keep", primary = false, enabled = !state.busy) { state.back() }
        }
        else -> Unit
    }
}
