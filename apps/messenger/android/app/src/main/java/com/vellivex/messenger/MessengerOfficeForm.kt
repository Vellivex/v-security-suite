// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.time.Instant
import java.time.ZoneId
import java.util.UUID

internal data class OfficeLineDraft(val label: String = "", val units: String = "1", val rate: String = "") {
    fun parse() = runCatching {
        require(units.matches(Regex("[0-9]{1,3}")))
        OfficeLine(label.trim(), units.toInt(), requireNotNull(officePence(rate)))
    }.getOrNull()
    override fun toString() = "OfficeLineDraft(private)"
}

internal data class OfficeFormResult(val entry: OfficeEntry?, val hint: String = "") {
    override fun toString() = "OfficeFormResult(private)"
}

/** Edits are memory-only. No saveable state, IME persistence requests, or draft sharing. */
internal data class OfficeForm(
    val kind: OfficeKind,
    val previous: OfficeEntry? = null,
    val title: String = previous?.title.orEmpty(),
    val amount: String = previous?.let { officeAmount(it.pence) }.orEmpty(),
    val progress: String = previous?.let { officeAmount(it.progress) }.orEmpty(),
    val receivable: Boolean = previous?.receivable == true,
    val cycle: OfficeCycle = previous?.cycle ?: OfficeCycle.Once,
    val remind: Boolean = previous?.alarm != null,
    val budget: String = previous?.budget.orEmpty(),
    val people: String = previous?.members?.joinToString("\n") { it.name }.orEmpty(),
    val customer: String = previous?.customer.orEmpty(),
    val issuer: String = previous?.issuer.orEmpty(),
    val lines: List<OfficeLineDraft> = previous?.lines?.map { OfficeLineDraft(it.label, it.count.toString(), officeAmount(it.unit)) }
        ?.ifEmpty { null } ?: if (kind.document) listOf(OfficeLineDraft()) else emptyList(),
    val hours: String = previous?.let { (it.minutes / 60).toString() }.orEmpty(),
    val minutes: String = previous?.let { (it.minutes % 60).toString() }.orEmpty(),
    val message: String = previous?.message.orEmpty(),
    val note: String = previous?.note.orEmpty(),
    val zone: ZoneId = previous?.zone ?: ZoneId.systemDefault(),
    val now: Long = System.currentTimeMillis(),
    val issued: Long = previous?.issued ?: if (kind.document) startOfOfficeDay(now, zone) else 0,
    val at: Long = previous?.at ?: when {
        !kind.hasDay -> 0
        kind.document || kind == OfficeKind.Bill -> Instant.ofEpochMilli(now).atZone(zone)
            .plusDays(if (kind == OfficeKind.Quote) 30 else if (kind.document) 14 else 1)
            .withHour(9).withMinute(0).withSecond(0).withNano(0).toInstant().toEpochMilli()
        kind.meeting -> Instant.ofEpochMilli(now).atZone(zone).plusHours(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
        else -> now
    },
) {
    private val enteredNames get() = people.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val changedSplit get() = kind == OfficeKind.Split && previous != null &&
        (officePence(amount) != previous.pence || enteredNames != previous.members.map { it.name })

    fun result(book: OfficeBook, clock: Long): OfficeFormResult {
        fun fail(hint: String) = OfficeFormResult(null, hint)
        if (!officeText(title.trim(), 96)) return fail("Add a name or title.")
        if (kind == OfficeKind.Budget || kind == OfficeKind.Customer) {
            if (book.rows.any { it.kind == kind && it.id != previous?.id && it.title.equals(title.trim(), true) })
                return fail("That name is already in use.")
        }
        if (!officeText(note.trim(), 800, true, true)) return fail("Check the private note for hidden characters.")
        if (previous == null && book.rows.size >= 750) return fail("You have 750 records. Remove an old one before adding another.")
        val value = if (kind.hasValue && (kind != OfficeKind.Hours || amount.isNotBlank())) {
            val n = officePence(amount) ?: return fail("Use pounds and up to two decimal places, such as 12.50.")
            if (n <= 0 && kind != OfficeKind.Hours) return fail("Enter an amount greater than zero.")
            n
        } else 0L
        val paid = if (kind == OfficeKind.Debt || kind == OfficeKind.Saving) {
            val n = if (progress.isBlank()) 0 else officePence(progress) ?: return fail("Enter progress in pounds and pence.")
            if (n > value) return fail("Progress cannot exceed the full amount.")
            n
        } else 0L
        val members = if (kind == OfficeKind.Split) {
            val names = enteredNames
            if (names.size !in 2..24 || names.any { !officeText(it, 40) })
                return fail("Add two to 24 names, one per line. Use up to 40 characters each.")
            if (names.distinctBy { it.lowercase() }.size != names.size) return fail("Use a different name for each person.")
            if (value < names.size) return fail("Each person needs at least one penny.")
            if (previous != null && !changedSplit) previous.members else names.map { OfficeMember(it) }
        } else emptyList()
        val duration = if (kind == OfficeKind.Hours) {
            if (!hours.matches(Regex("[0-9]{0,2}")) || !minutes.matches(Regex("[0-9]{0,2}")))
                return fail("Enter whole hours and minutes.")
            val m = minutes.toIntOrNull() ?: 0
            val duration = (hours.toIntOrNull() ?: 0) * 60 + m
            if (m >= 60 || duration !in 1..1440) return fail("Enter up to 24 hours. Minutes run from 0 to 59.")
            duration
        } else 0
        if (kind.document) {
            if (!officeText(issuer.trim(), 256, true)) return fail("Add your business details.")
            if (!officeText(customer.trim(), 256, true)) return fail("Add the customer’s details.")
            if (at < issued) return fail("The deadline must be on or after the issue date.")
            if (lines.size !in 1..12) return fail("Use one to 12 lines.")
        }
        val items = lines.map { it.parse() ?: return fail("Each line needs a description, quantity from 1 to 999 and unit price.") }
        if (kind.document && items.none { it.unit > 0 }) return fail("At least one line needs a positive amount.")
        if (kind == OfficeKind.Reply && message.isBlank()) return fail("Add the words you want to use as a reply.")
        val anchor = if (cycle == OfficeCycle.Once) 0L else if (previous != null &&
            previous.at == at && previous.cycle == cycle) previous.anchor else at
        val alarm = if (!remind || previous?.done == true) null else if (previous?.alarm != null &&
            previous.at == at && previous.cycle == cycle) previous.alarm else {
            if (at <= clock) return fail("Choose a future time for the alert or turn the alert off.")
            runCatching { OfficeAlarm(at) }.getOrNull() ?: return fail("Choose an earlier alert date.")
        }
        val entry = runCatching {
            OfficeEntry(kind, title.trim(), previous?.id ?: UUID.randomUUID().toString(),
                value, paid, receivable, previous?.done == true, if (kind.hasDay) at else 0L, cycle, anchor, alarm, budget,
                members, customer.trim(), issuer.trim(), previous?.serial ?: if (kind.document) book.nextNumber else 0,
                if (kind.document) issued else 0L, items, duration, message.trim(), note.trim(), zone.id)
        }.getOrNull() ?: return fail("Check dates, field lengths and hidden characters.")
        return OfficeFormResult(entry)
    }

    override fun toString() = "OfficeForm(private)"
}

internal fun startOfOfficeDay(now: Long, zone: ZoneId): Long =
    Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()

internal fun newOfficeForm(kind: OfficeKind, book: OfficeBook, basedOn: OfficeEntry? = null): OfficeForm {
    val initial = OfficeForm(kind)
    val sender = if (kind.document) book.rows.firstOrNull { it.kind.document }?.issuer.orEmpty() else ""
    return when {
        basedOn?.kind == OfficeKind.Customer && kind.hasCustomer -> initial.copy(customer = basedOn.title, issuer = sender)
        basedOn?.kind == OfficeKind.Budget && (kind == OfficeKind.Expense || kind == OfficeKind.Bill) ->
            initial.copy(budget = basedOn.id)
        basedOn?.kind == OfficeKind.Quote && kind == OfficeKind.Invoice -> initial.copy(
            title = basedOn.title, customer = basedOn.customer, issuer = basedOn.issuer, message = basedOn.message,
            lines = basedOn.lines.map { OfficeLineDraft(it.label, it.count.toString(), officeAmount(it.unit)) })
        basedOn?.kind == OfficeKind.Price && kind.document ->
            initial.copy(issuer = sender, lines = listOf(OfficeLineDraft(basedOn.title, "1", officeAmount(basedOn.pence))))
        basedOn?.kind == OfficeKind.Hours && kind.document && basedOn.total > 0 ->
            initial.copy(issuer = sender, title = basedOn.title, customer = basedOn.customer,
                lines = listOf(OfficeLineDraft(basedOn.title, "1", officeAmount(basedOn.total))))
        else -> initial.copy(issuer = sender)
    }
}
