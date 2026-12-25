// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerOfficeTest {
    private val uk = ZoneId.of("Europe/London")
    private fun time(iso: String) = LocalDateTime.parse(iso).atZone(uk).toInstant().toEpochMilli()
    private val jan = time("2028-01-31T09:00")
    private val feb = time("2028-02-29T09:00")
    private val mar = time("2028-03-31T09:00")
    private val apr = time("2028-04-30T09:00")
    private val month = YearMonth.of(2028, 1)
    private val empty = OfficeBook()
    private val secret = "Hidden detail £123456"
    private val budget = OfficeEntry(OfficeKind.Budget, "Food", pence = 3000, note = secret, zoneId = uk.id)
    private val bill = OfficeEntry(OfficeKind.Bill, "Weekly shop", pence = 900, budget = budget.id, at = jan,
        anchor = jan, cycle = OfficeCycle.Month, alarm = OfficeAlarm(jan), zoneId = uk.id)
    private val quote = OfficeEntry(OfficeKind.Quote, "Example work", customer = "Example Client\nLondon",
        issuer = "Example Firm", serial = 1, issued = jan, at = feb, note = secret, message = "Thank you",
        lines = listOf(OfficeLine("Service", 2, 1399), OfficeLine("Delivery", 1, 300)), zoneId = uk.id)

    private fun rejected(block: () -> Unit) = assertTrue(runCatching(block).isFailure)

    @Test fun decimalInputAndFormattingAreExactAndBounded() {
        assertEquals(100L, officePence("1"))
        assertEquals(9L, officePence(" £ 0.09 "))
        assertEquals(150L, officePence("1.5"))
        assertEquals(0L, officePence("0.00"))
        assertEquals(OFFICE_MAX_PENCE, officePence("99999999.99"))
        assertEquals("−£1,200.05", officePounds(-120005L))
        assertEquals("£0.09", officePounds(9))
        listOf("-1", "1,00", "0.001", "+1", "1e2", "NaN", "", "£", "1.", "100000000", "１.２",
            "1\n1", "2\u20663").forEach { assertNull(officePence(it)) }
        assertNull(OfficeForm(OfficeKind.Expense, title = "Test", amount = "0").result(empty, jan).entry)
        rejected { budget.copy(pence = -1) }
        rejected { budget.copy(pence = OFFICE_MAX_PENCE + 1) }
    }

    @Test fun monthlyBudgetTracksRecordedExpensesOnlyAndSurvivesRenaming() {
        var book = OfficeBook(listOf(budget, bill))
        fun spend(at: Long, amount: Long, linked: Boolean = true) = OfficeEntry(OfficeKind.Expense, "Private purchase",
            pence = amount, at = at, budget = if (linked) budget.id else "", zoneId = uk.id)
        val rows = listOf(spend(jan, 1001), spend(jan, 2000), spend(feb, 100), spend(jan, 300, false),
            OfficeEntry(OfficeKind.Cost, "Business purchase", pence = 9999, at = jan, zoneId = uk.id))
        rows.forEach { book = book.change(null, it) }
        assertEquals(3001L, book.spent(budget, month))
        assertEquals(100L, book.spent(budget, month.plusMonths(1)))
        val preview = checkNotNull(book.draft(budget, month))
        assertTrue(preview.contains("£0.01 over budget"))
        assertFalse(preview.contains(secret) || preview.contains("Private") || preview.contains(budget.id))
        val renamed = budget.copy(title = "Groceries")
        book = book.change(budget, renamed)
        assertEquals(3001L, book.spent(renamed, month))
        assertNull(book.draft(budget, month))
        rejected { book.change(budget, null) }
        rejected { book.change(null, budget.copy(title = "GROCERIES")) }
        book = book.change(renamed, null)
        assertEquals(6, book.rows.size)
        assertTrue(book.rows.all { it.budget.isEmpty() })
        assertEquals(bill.alarm, book.rows.first { it.id == bill.id }.alarm)
        rejected { OfficeBook(listOf(bill)) }
    }

    @Test fun splitsDistributeRemaindersAndPreserveTicksOnlyForIdenticalShares() {
        for (n in 2..24) {
            for (total in listOf(n.toLong(), 201L, OFFICE_MAX_PENCE)) {
                val shares = officeSplit(total, n)
                assertEquals(total, shares.sum())
                assertTrue(shares.first() - shares.last() in 0..1)
            }
        }
        val form = OfficeForm(OfficeKind.Split, title = "Lunch", people = "Alex\nSam\nJo", amount = "10.00")
        val split = checkNotNull(form.result(empty, jan).entry)
        assertEquals(listOf(334L,333L,333L), officeSplit(split.pence, 3))
        assertEquals(666L, split.remaining)
        val part = split.copy(members = split.members.map { it.copy(settled = it.name == "Sam") })
        val edit = OfficeForm(OfficeKind.Split, previous = part)
        assertEquals(333L, checkNotNull(edit.copy(note = secret).result(empty, jan).entry).remaining)
        val adjusted = edit.copy(amount = "12.00")
        assertTrue(adjusted.changedSplit)
        assertEquals(800L, checkNotNull(adjusted.result(empty, jan).entry).remaining)
        val book = empty.change(null, part)
        val text = checkNotNull(book.draft(part, month))
        assertEquals(text, empty.change(null, split).draft(split, month))
        assertTrue(text.contains("Alex paid £10.00") && text.contains("Jo · £3.33"))
        assertNull(form.copy(people = "Pat\nPAT").result(empty, jan).entry)
        assertNull(form.copy(amount = "0.02").result(empty, jan).entry)
        rejected { officeSplit(1, 2) }
        rejected { officeSplit(200, 25) }
    }

    @Test fun savingsAndBothDebtDirectionsAreBoundedAndPrivate() {
        val form = OfficeForm(OfficeKind.Debt, title = "Alex", amount = "24", progress = "3.11", receivable = true)
        val owes = checkNotNull(form.result(empty, jan).entry)
        assertEquals(2089L, owes.remaining)
        assertTrue(owes.receivable)
        assertFalse(checkNotNull(form.copy(receivable = false).result(empty, jan).entry).receivable)
        assertNull(form.copy(progress = "24.01").result(empty, jan).entry)
        val saved = checkNotNull(form.copy(kind = OfficeKind.Saving, progress = "24", receivable = false)
            .result(empty, jan).entry)
        assertEquals(0L, saved.remaining)
        val book = OfficeBook(listOf(owes, saved))
        assertNull(book.draft(owes, month))
        assertNull(book.draft(saved, month))
        rejected { saved.copy(progress = -1) }
    }

    @Test fun recurrencesStayAnchoredAcrossShortMonthsLeapYearsAndClockChanges() {
        assertNull(officeNext(jan, OfficeCycle.Once, jan, uk))
        assertEquals(jan, officeNext(jan, OfficeCycle.Month, jan - 1, uk))
        assertEquals(feb, officeNext(jan, OfficeCycle.Month, jan, uk))
        assertEquals(mar, officeNext(jan, OfficeCycle.Month, feb, uk))
        assertEquals(apr, officeNext(jan, OfficeCycle.Month, mar, uk))
        assertEquals(time("2029-02-28T09:00"), officeNext(feb, OfficeCycle.Year, feb, uk))
        assertEquals(time("2032-02-29T09:00"), officeNext(feb, OfficeCycle.Year, time("2031-02-28T09:00"), uk))
        val winter = time("2028-03-21T09:00")
        assertEquals(time("2028-03-28T09:00"), officeNext(winter, OfficeCycle.Week, winter, uk))
        assertEquals(time("2029-01-31T09:00"), officeNext(jan, OfficeCycle.Month, time("2029-01-20T01:17"), uk))
    }

    @Test fun markingBillsPaidIsAtomicAndNeverSkipsArrearsOrDuplicatesExpenses() {
        val book = OfficeBook(listOf(budget, bill))
        val next = book.markBillPaid(bill, mar)
        val upcoming = next.rows.single { it.kind == OfficeKind.Bill }
        assertEquals(feb, upcoming.at)
        assertEquals(apr, upcoming.alarm?.time)
        assertNotEquals(bill.alarm?.job, upcoming.alarm?.job)
        assertEquals(900L, next.spent(budget, month.plusMonths(2)))
        assertTrue(upcoming.isDue(mar))
        rejected { next.markBillPaid(bill, mar) }
        val again = next.markBillPaid(upcoming, mar)
        assertEquals(upcoming.alarm, again.rows.single { it.kind == OfficeKind.Bill }.alarm)
        assertEquals(1800L, again.spent(budget, month.plusMonths(2)))
        val once = bill.copy(cycle = OfficeCycle.Once, anchor = 0)
        val final = OfficeBook(listOf(budget, once)).markBillPaid(once, jan)
        val closed = final.rows.single { it.kind == OfficeKind.Bill }
        assertTrue(closed.done)
        assertNull(closed.alarm)
        rejected { final.markBillPaid(closed, jan) }
    }

    @Test fun reminderTimesAreExplicitAndEditsPreserveExistingJobIds() {
        val original = OfficeForm(OfficeKind.Bill, bill)
        val book = OfficeBook(listOf(budget, bill))
        assertEquals(bill, original.result(book, jan).entry)
        assertNull(original.copy(at = feb).result(book, feb).entry)
        assertNull(original.copy(at = Long.MAX_VALUE).result(book, jan).entry)
        val edit = checkNotNull(original.copy(at = feb).result(book, jan).entry)
        assertNotEquals(bill.alarm?.job, edit.alarm?.job)
        assertEquals(feb, edit.anchor)
        val off = checkNotNull(original.copy(remind = false).result(book, jan).entry)
        assertNull(off.alarm)
        val meeting = OfficeEntry(OfficeKind.Appointment, "Visit", at = feb, alarm = OfficeAlarm(feb))
        val follow = OfficeEntry(OfficeKind.FollowUp, "Reply", at = mar)
        assertEquals(OfficeCounts(2, 2, 1, 1), OfficeBook(book.rows + meeting + follow).counts(feb))
        rejected { meeting.copy(done = true) }
        rejected { OfficeBook(listOf(meeting, meeting.copy(id = UUID.randomUUID().toString()))) }
    }

    @Test fun customerTemplatesCopyOnlyNamesAndRequireDeliberateDocumentFields() {
        val client = OfficeEntry(OfficeKind.Customer, "Example Client", note = secret)
        val saved = OfficeEntry(OfficeKind.Price, "Hosting", pence = 1300)
        val book = OfficeBook(listOf(client, saved, quote), 2)
        val form = newOfficeForm(OfficeKind.Quote, book, client)
        assertEquals(quote.issuer, form.issuer)
        assertEquals(client.title, form.customer)
        assertEquals("", form.note)
        assertNull(form.result(book, jan).entry)
        assertNull(OfficeForm(OfficeKind.Customer, title = "example client").result(book, jan).entry)
        assertNull(book.draft(client, month))
        assertEquals("Hosting · £13.00", book.draft(saved, month))
        val fromPrice = newOfficeForm(OfficeKind.Invoice, book, saved)
        assertEquals(OfficeLine("Hosting", 1, 1300), fromPrice.lines.single().parse())
        val meeting = checkNotNull(newOfficeForm(OfficeKind.FollowUp, book, client).copy(title = "Check in").result(book, jan).entry)
        assertEquals(client.title, meeting.customer)
        assertEquals("", meeting.note)
    }

    @Test fun convertingQuoteIssuesANewNumberAndLeavesQuoteUnchanged() {
        val book = empty.change(null, quote)
        assertEquals(3098L, quote.total)
        val form = newOfficeForm(OfficeKind.Invoice, book, quote)
        val invoice = checkNotNull(form.result(book, jan).entry)
        assertEquals("INV-00002", invoice.reference)
        assertNotEquals(invoice.id, quote.id)
        assertEquals(quote.lines, invoice.lines)
        assertEquals(quote.total, invoice.total)
        assertEquals(quote.customer, invoice.customer)
        assertEquals("", invoice.note)
        val both = book.change(null, invoice)
        assertEquals(3, both.nextNumber)
        assertTrue(quote in both.rows)
        val text = checkNotNull(both.draft(quote, month))
        assertTrue(text.contains("Quote · Q-00001") && text.contains("Total (GBP) £30.98"))
        assertTrue(text.contains("Delivery") && text.contains(quote.customer))
        assertFalse(text.contains(secret) || text.contains(quote.id))
        assertEquals(3, both.change(invoice, null).nextNumber)
        rejected { both.change(null, invoice.copy(id = UUID.randomUUID().toString())) }
        rejected { both.change(quote, invoice) }
        rejected { both.change(invoice, invoice.copy(serial = 1)) }
        assertNull(form.copy(at = form.issued - 1).result(book, jan).entry)
        assertNull(form.copy(lines = List(13) { OfficeLineDraft("Extra", "1", "1") }).result(book, jan).entry)
        assertNull(form.copy(lines = listOf(OfficeLineDraft("Free", "1", "0"))).result(book, jan).entry)
        assertNull(OfficeLineDraft("Invalid", "0", "2").parse())
        assertNull(OfficeLineDraft("Invalid", "1", "1.005").parse())
        assertNull(OfficeLineDraft("Invalid", "1000", "1").parse())
        assertEquals(11988L * OFFICE_MAX_PENCE, invoice.copy(lines =
            List(12) { OfficeLine("Largest", 999, OFFICE_MAX_PENCE) }).total)
    }

    @Test fun timeValueRoundsOncePerEntryAndRejectsInvalidDurations() {
        val form = OfficeForm(OfficeKind.Hours, title = "Example job", amount = "19.99", hours = "1", minutes = "30")
        val job = checkNotNull(form.result(empty, jan).entry)
        assertEquals(90, job.minutes)
        assertEquals(2999L, job.total)
        assertEquals(1L, officeWages(1, 30))
        assertEquals(0L, officeWages(1, 29))
        assertEquals(24L * OFFICE_MAX_PENCE, officeWages(OFFICE_MAX_PENCE, 1440))
        assertNull(form.copy(minutes = "60").result(empty, jan).entry)
        assertNull(form.copy(hours = "24", minutes = "1").result(empty, jan).entry)
        assertNull(form.copy(hours = "0", minutes = "").result(empty, jan).entry)
        val uncharged = checkNotNull(form.copy(amount = "").result(empty, jan).entry)
        assertEquals(0L, uncharged.total)
        val invoice = newOfficeForm(OfficeKind.Invoice, empty, job)
        assertEquals(job.total, invoice.lines.single().parse()?.total)
    }

    @Test fun quickRepliesAreLiteralBoundedAndPrivateUntilReviewed() {
        val row = OfficeEntry(OfficeKind.Reply, "My shortcut", message = "Good morning\nHow can I help?", note = secret)
        fun draft(message: String): String? {
            val edited = row.copy(message = message)
            return empty.change(null, edited).draft(edited, month)
        }
        assertEquals(row.message, draft(row.message))
        assertNull(draft("VP1 active-room"))
        assertNull(draft("||not visible||"))
        assertNull(draft("Hi\nVXA2 special"))
        assertNull(empty.draft(row, month))
        assertNull(OfficeForm(OfficeKind.Reply, title = "Hello", message = "").result(empty, jan).entry)
        assertFalse(officeText("A\u202Eabc", 10))
        assertFalse(officeText("A\nB", 10))
        assertFalse(officeText("A\uD800", 10))
        assertFalse(officeText("\uFEFFhidden", 10))
        val overBudget = quote.copy(lines = List(12) { OfficeLine("事".repeat(96), 1, 1200) },
            message = "事".repeat(700))
        assertNull(empty.change(null, overBudget).draft(overBudget, month))
    }

    @Test fun everyRecordTypeRoundTripsAndPrivateValuesAreRedacted() {
        val rows = listOf(
            budget, bill, quote, quote.copy(kind = OfficeKind.Invoice, id = UUID.randomUUID().toString(), serial = 2, done = true),
            OfficeEntry(OfficeKind.Customer, "Customer", note = secret),
            OfficeEntry(OfficeKind.Appointment, "Call", at = mar, alarm = OfficeAlarm(mar)),
            OfficeEntry(OfficeKind.FollowUp, "Call", at = apr, done = true),
            OfficeEntry(OfficeKind.Cost, "Cost", at = mar, pence = 340),
            OfficeEntry(OfficeKind.Expense, "Purchase", at = apr, pence = 300, budget = budget.id),
            OfficeEntry(OfficeKind.Hours, "Work", at = jan, pence = 2000, minutes = 90),
            OfficeEntry(OfficeKind.Price, "Example", pence = 100),
            OfficeEntry(OfficeKind.Reply, "Reply", message = "Thank you\n😊"),
            OfficeEntry(OfficeKind.Debt, "Pat", pence = 1234, progress = 76, receivable = true),
            OfficeEntry(OfficeKind.Saving, "Holiday", pence = 50000, progress = 10000),
            OfficeEntry(OfficeKind.Split, "Lunch", at = mar, pence = 895,
                members = listOf(OfficeMember("Sam"), OfficeMember("Jo", true))),
        )
        assertEquals(OfficeKind.entries.toSet(), rows.map { it.kind }.toSet())
        val book = OfficeBook(rows, 3)
        val copy = OfficeBook.decode(book.encode())
        assertEquals(book, copy)
        rows.forEach { assertEquals(it, OfficeForm(it.kind, it).result(book, jan).entry) }
        assertEquals(empty, OfficeBook.decode(empty.encode()))
        assertFalse(quote.toString().contains(secret))
        assertFalse(book.toString().contains(secret))
        assertFalse(OfficeForm(quote.kind, quote).toString().contains(secret))
    }

    @Test fun invalidRecordsAndCorruptionFailClosed() {
        val bytes = empty.change(null, budget).encode()
        for (end in 0 until bytes.size) rejected { OfficeBook.decode(bytes.copyOf(end)) }
        rejected { OfficeBook.decode(bytes + byteArrayOf(0)) }
        rejected { OfficeBook.decode(bytes.copyOf().apply { this[3] = 2 }) }
        rejected { OfficeBook.decode(bytes.copyOf().apply { this[8] = 100 }) }
        val flag = 12 + 2 + budget.kind.name.length + 2 + budget.title.length + 2 + budget.id.length + 16
        rejected { OfficeBook.decode(bytes.copyOf().apply { this[flag] = 2 }) }
        rejected { OfficeBook.decode(ByteArray(OFFICE_LIMIT + 1)) }
        rejected { OfficeBook(listOf(budget, budget)) }
        rejected { OfficeBook(List(751) { OfficeEntry(OfficeKind.Price, "Product", pence = 100) }) }
        rejected { OfficeBook(List(500) { OfficeEntry(OfficeKind.Price, "Product", pence = 100, note = "事".repeat(800)) }).encode() }
        rejected { bill.copy(zoneId = "Invalid/timezone") }
        rejected { quote.copy(serial = 0) }
        rejected { OfficeLine(secret, -1, 21) }
        rejected { OfficeAlarm(jan, "not-an-id") }
        rejected { budget.copy(id = "invalid") }
    }
}
