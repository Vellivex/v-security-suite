// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID

/** Manual GBP records. Store integer pennies, never account credentials or payment instructions. */
internal const val OFFICE_MAX_PENCE = 9_999_999_999L
internal const val OFFICE_LIMIT = 1_048_576
private const val officeMaxTime = 7_258_118_400_000L
private val officeNumber = Regex("[0-9]{1,8}([.][0-9]{1,2})?")
private val officeDayFormat = DateTimeFormatter.ofPattern("d MMM uuuu", Locale.UK)
private val officeDateFormat = DateTimeFormatter.ofPattern("d MMM uuuu · HH:mm", Locale.UK)

internal fun officePence(text: String): Long? {
    val s = text.trim().removePrefix("£").trim()
    if (!officeNumber.matches(s)) return null
    return s.substringBefore('.').toLong() * 100 + s.substringAfter('.', "").padEnd(2, '0').toLong()
}

internal fun officeAmount(pence: Long): String {
    require(pence >= 0)
    return (pence / 100).toString() + "." + (pence % 100).toString().padStart(2, '0')
}

internal fun officePounds(pence: Long): String {
    val amount = officeAmount(kotlin.math.abs(pence))
    val whole = amount.substringBefore('.').reversed().chunked(3).joinToString(",").reversed()
    return (if (pence < 0) "−£" else "£") + whole + "." + amount.substringAfter('.')
}

internal fun officeText(text: String, max: Int, multiline: Boolean = false, optional: Boolean = false): Boolean {
    if (text.length > max || text != text.trim() || !optional && text.isBlank()) return false
    if (text.encodeToByteArray().decodeToString() != text) return false
    return text.none {
        it.isISOControl() && !(multiline && it == '\n') || it in '\u2028'..'\u202e' ||
            it in '\u2066'..'\u2069' || it == '\u200b' || it == '\ufeff'
    }
}

private fun officeUuid(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

internal enum class OfficeKind(val label: String, val tip: String, val business: Boolean = false) {
    Budget("Budget", "Track a monthly limit"),
    Expense("Expense", "Log a purchase"),
    Bill("Bill", "One-off or repeating"),
    Split("Split bill", "Divide the pennies fairly"),
    Debt("IOU", "Who owes whom"),
    Saving("Savings goal", "Track your progress"),
    Customer("Customer", "Contacts and notes", true),
    Quote("Quote", "Create an estimate", true),
    Invoice("Invoice", "Numbered PDF", true),
    Appointment("Appointment", "Plan a date and time", true),
    FollowUp("Follow-up", "Remember to get in touch", true),
    Cost("Business expense", "Track a work cost", true),
    Hours("Timesheet", "Record hours and value", true),
    Price("Saved price", "Build a price list", true),
    Reply("Quick reply", "Prepare reusable wording", true);

    val document get() = this == Quote || this == Invoice
    val meeting get() = this == Appointment || this == FollowUp
    val canRemind get() = this == Bill || meeting || this == Invoice
    val hasDay get() = document || canRemind || this in setOf(Expense, Cost, Hours, Split)
    val hasValue get() = this in setOf(Budget, Expense, Bill, Split, Debt, Saving, Price, Hours, Cost)
    val canComplete get() = meeting || this == Invoice || this == Bill
    val hasCustomer get() = document || meeting || this == Hours
    val shareable get() = document || this in setOf(Budget, Split, Reply, Price)
}

internal enum class OfficeCycle(val label: String) {
    Once("Once"), Week("Weekly"), Month("Monthly"), Year("Yearly")
}

internal fun officeDate(epoch: Long, time: Boolean = false, zone: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochMilli(epoch).atZone(zone).format(if (time) officeDateFormat else officeDayFormat)

internal fun officeMonth(epoch: Long, zone: ZoneId = ZoneId.systemDefault()): YearMonth =
    YearMonth.from(Instant.ofEpochMilli(epoch).atZone(zone))

/** Calculate each interval from the original anchor so that 31 January → 28 February → 31 March.
 * A delayed OS callback skips missed reminders, never outstanding bills. */
internal fun officeNext(anchor: Long, cycle: OfficeCycle, after: Long, zone: ZoneId = ZoneId.systemDefault()): Long? {
    if (anchor !in 1..officeMaxTime || cycle == OfficeCycle.Once || after >= officeMaxTime) return null
    if (after < anchor) return anchor
    val first = Instant.ofEpochMilli(anchor).atZone(zone)
    val end = Instant.ofEpochMilli(after).atZone(zone)
    val unit = when (cycle) {
        OfficeCycle.Week -> ChronoUnit.WEEKS
        OfficeCycle.Month -> ChronoUnit.MONTHS
        OfficeCycle.Year -> ChronoUnit.YEARS
        OfficeCycle.Once -> return null
    }
    var n = unit.between(first, end).coerceAtLeast(0L)
    var next = first.plus(n, unit).toInstant().toEpochMilli()
    while (next <= after) next = first.plus(++n, unit).toInstant().toEpochMilli()
    return next.takeIf { it <= officeMaxTime }
}

internal data class OfficeLine(val label: String, val count: Int, val unit: Long) {
    init { require(officeText(label, 96) && count in 1..999 && unit in 0..OFFICE_MAX_PENCE) }
    val total get() = count * unit
    override fun toString() = "OfficeLine(private)"
}

internal data class OfficeMember(val name: String, val settled: Boolean = false) {
    init { require(officeText(name, 40)) }
    override fun toString() = "OfficeMember(private)"
}

/** The first name paid the bill. First rows receive any odd pennies. */
internal fun officeSplit(pence: Long, people: Int): List<Long> {
    require(people in 2..24 && pence in people.toLong()..OFFICE_MAX_PENCE)
    return List(people) { pence / people + if (it < pence % people) 1L else 0L }
}

internal fun officeWages(rate: Long, minutes: Int): Long {
    require(rate in 0..OFFICE_MAX_PENCE && minutes in 1..1440)
    return (rate * minutes + 30) / 60
}

internal data class OfficeAlarm(val time: Long, val job: String = UUID.randomUUID().toString()) {
    init { require(time in 1..officeMaxTime && officeUuid(job)) }
    override fun toString() = "OfficeAlarm(private)"
}

internal data class OfficeEntry(
    val kind: OfficeKind,
    val title: String,
    val id: String = UUID.randomUUID().toString(),
    val pence: Long = 0,
    val progress: Long = 0,
    val receivable: Boolean = false,
    val done: Boolean = false,
    val at: Long = 0,
    val cycle: OfficeCycle = OfficeCycle.Once,
    val anchor: Long = 0,
    val alarm: OfficeAlarm? = null,
    val budget: String = "",
    val members: List<OfficeMember> = emptyList(),
    val customer: String = "",
    val issuer: String = "",
    val serial: Int = 0,
    val issued: Long = 0,
    val lines: List<OfficeLine> = emptyList(),
    val minutes: Int = 0,
    val message: String = "",
    val note: String = "",
    val zoneId: String = ZoneId.systemDefault().id,
) {
    init {
        require(zoneId.length in 1..96 && ZoneId.of(zoneId).id == zoneId)
        require(officeUuid(id) && officeText(title, 96))
        require(officeText(note, 800, multiline = true, optional = true))
        require(if (kind.hasValue) pence in 1..OFFICE_MAX_PENCE || (kind == OfficeKind.Hours && pence == 0L) else pence == 0L)
        require(if (kind == OfficeKind.Saving || kind == OfficeKind.Debt) progress in 0L..pence else progress == 0L)
        require(!receivable || kind == OfficeKind.Debt)
        require(!done || kind.canComplete)
        require(if (kind.hasDay) at in 1..officeMaxTime else at == 0L)
        require(if (cycle != OfficeCycle.Once) kind == OfficeKind.Bill && anchor in 1..at else anchor == 0L)
        require(alarm == null || kind.canRemind && !done &&
            (alarm.time == at || cycle != OfficeCycle.Once && alarm.time > at))
        require(budget.isEmpty() || kind in setOf(OfficeKind.Expense, OfficeKind.Bill) && officeUuid(budget))
        if (kind == OfficeKind.Split) {
            require(members.size in 2..24 && !members[0].settled && pence >= members.size)
            require(members.distinctBy { it.name.lowercase(Locale.ROOT) }.size == members.size)
        } else require(members.isEmpty())
        require(if (kind.hasCustomer) officeText(customer, 256, multiline = kind.document, optional = !kind.document)
            else customer.isEmpty())
        if (kind.document) {
            require(officeText(issuer, 256, multiline = true))
            require(lines.size in 1..12 && lines.any { it.unit > 0L } && serial in 1..9_999_999)
            require(issued in 1..at)
        } else require(lines.isEmpty() && issuer.isEmpty() && serial == 0 && issued == 0L)
        require(if (kind == OfficeKind.Hours) minutes in 1..1440 else minutes == 0)
        require(if (kind.document || kind == OfficeKind.Reply) officeText(message, 700, true, kind.document)
            else message.isEmpty())
    }

    val zone get() = ZoneId.of(zoneId)
    val reference get() = (if (kind == OfficeKind.Invoice) "INV-" else "Q-") + serial.toString().padStart(5, '0')
    val total get() = when {
        kind.document -> lines.sumOf { it.total }
        kind == OfficeKind.Hours -> officeWages(pence, minutes)
        else -> pence
    }
    val remaining get() = when (kind) {
        OfficeKind.Debt, OfficeKind.Saving -> pence - progress
        OfficeKind.Split -> officeSplit(pence, members.size).mapIndexed { i, share ->
            if (i == 0 || members[i].settled) 0L else share
        }.sum()
        else -> if (done) 0L else total
    }
    fun isDue(now: Long) = !done && kind.canRemind && at <= now

    /** Saving an edit and marking a payment are separate. A receipt is never added by an alarm. */
    fun paid(now: Long, zone: ZoneId): Pair<OfficeEntry, OfficeEntry> {
        require(kind == OfficeKind.Bill && !done)
        val expense = OfficeEntry(OfficeKind.Expense, title, pence = pence, at = now, budget = budget, zoneId = zone.id)
        val next = officeNext(anchor, cycle, at, zone)
        val bill = if (next == null) copy(done = true, alarm = null) else {
            val alert = if (alarm == null) null else officeNext(anchor, cycle, maxOf(at, now), zone)?.let {
                if (it == alarm.time) alarm else OfficeAlarm(it)
            }
            copy(at = next, alarm = alert)
        }
        return bill to expense
    }

    override fun toString() = "OfficeEntry(private)"
}

internal data class OfficeCounts(val money: Int, val business: Int, val moneyDue: Int, val businessDue: Int) {
    val due get() = moneyDue + businessDue
}

internal data class OfficeBook(
    val rows: List<OfficeEntry> = emptyList(),
    val nextNumber: Int = 1,
) {
    init {
        require(rows.size <= 750 && rows.distinctBy { it.id }.size == rows.size)
        val alarms = rows.mapNotNull { it.alarm?.job }
        require(alarms.distinct().size == alarms.size)
        val numbers = rows.filter { it.kind.document }.map { it.serial }
        require(nextNumber in 1..10_000_000 && numbers.distinct().size == numbers.size && numbers.all { it < nextNumber })
        val budgets = rows.filter { it.kind == OfficeKind.Budget }
        require(budgets.distinctBy { it.title.lowercase(Locale.ROOT) }.size == budgets.size)
        val contacts = rows.filter { it.kind == OfficeKind.Customer }
        require(contacts.distinctBy { it.title.lowercase(Locale.ROOT) }.size == contacts.size)
        val validIds = budgets.map { it.id }.toSet()
        require(rows.all { it.budget.isEmpty() || it.budget in validIds })
    }

    fun counts(now: Long) = OfficeCounts(
        rows.count { !it.kind.business }, rows.count { it.kind.business },
        rows.count { !it.kind.business && it.isDue(now) }, rows.count { it.kind.business && it.isDue(now) },
    )

    fun spent(budget: OfficeEntry, month: YearMonth): Long {
        require(budget.kind == OfficeKind.Budget)
        return rows.filter { it.kind == OfficeKind.Expense && it.budget == budget.id && officeMonth(it.at, it.zone) == month }
            .sumOf { it.pence }
    }

    /** Optimistic write. Renaming a budget keeps links, deleting it keeps expenses and removes links. */
    fun change(before: OfficeEntry?, after: OfficeEntry?): OfficeBook {
        require(before != null || after != null)
        if (before != null) {
            require(rows.single { it.id == before.id } == before)
            require(after == null || before.kind == after.kind && before.id == after.id && before.serial == after.serial)
        }
        val numbered = before == null && after?.kind?.document == true
        if (numbered) require(after?.serial == nextNumber)
        val keep = rows.filterNot { it.id == before?.id }.map { row ->
            if (before?.kind == OfficeKind.Budget && after == null && row.budget == before.id) row.copy(budget = "") else row
        }
        return OfficeBook(listOfNotNull(after) + keep, if (numbered) nextNumber + 1 else nextNumber)
    }

    fun markBillPaid(before: OfficeEntry, now: Long, zone: ZoneId = before.zone): OfficeBook {
        val (bill, expense) = before.paid(now, zone)
        return change(before, bill).change(null, expense)
    }

    /** Return only text explicitly marked for review. Local notes and internal IDs never go on the wire. */
    fun draft(row: OfficeEntry, month: YearMonth): String? {
        if (!row.kind.shareable || !rows.contains(row)) return null
        val text = when (row.kind) {
            OfficeKind.Budget -> {
                val used = spent(row, month)
                listOf("Budget · " + row.title, month.format(DateTimeFormatter.ofPattern("MMMM uuuu", Locale.UK)),
                    "Limit " + officePounds(row.pence), "Spent " + officePounds(used),
                    officeBalance(row.pence - used)).joinToString("\n")
            }
            OfficeKind.Split -> {
                val amounts = officeSplit(row.pence, row.members.size)
                listOf("Split bill · " + row.title, officeDate(row.at, zone = row.zone),
                    row.members.first().name + " paid " + officePounds(row.pence), "Each share including the payer").joinToString("\n") +
                    "\n" + row.members.mapIndexed { i, person -> person.name + " · " + officePounds(amounts[i]) }.joinToString("\n")
            }
            OfficeKind.Price -> row.title + " · " + officePounds(row.pence)
            OfficeKind.Reply -> row.message
            OfficeKind.Quote, OfficeKind.Invoice -> row.documentLines().joinToString("\n")
            else -> return null
        }
        // Reject text that could masquerade as a live activity message or a hidden spoiler.
        return text.takeIf { it.isNotBlank() && it.encodeToByteArray().size <= 4096 && "||" !in it &&
            it.lineSequence().none { line -> Regex("^V[A-Z]{1,3}[0-9] +").containsMatchIn(line) } }
    }

    fun encode(): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(1)
            out.writeInt(nextNumber)
            out.writeInt(rows.size)
            for (e in rows) {
                out.writeUTF(e.kind.name)
                out.writeUTF(e.title)
                out.writeUTF(e.id)
                out.writeLong(e.pence)
                out.writeLong(e.progress)
                out.writeBoolean(e.receivable)
                out.writeBoolean(e.done)
                out.writeLong(e.at)
                out.writeUTF(e.cycle.name)
                out.writeLong(e.anchor)
                out.writeUTF(e.alarm?.job.orEmpty())
                out.writeLong(e.alarm?.time ?: 0)
                out.writeUTF(e.budget)
                out.writeInt(e.members.size)
                e.members.forEach { out.writeUTF(it.name); out.writeBoolean(it.settled) }
                out.writeUTF(e.customer)
                out.writeUTF(e.issuer)
                out.writeInt(e.serial)
                out.writeLong(e.issued)
                out.writeInt(e.lines.size)
                e.lines.forEach { out.writeUTF(it.label); out.writeInt(it.count); out.writeLong(it.unit) }
                out.writeInt(e.minutes)
                out.writeUTF(e.message)
                out.writeUTF(e.note)
                out.writeUTF(e.zoneId)
                require(buffer.size() <= OFFICE_LIMIT)
            }
        }
        return buffer.toByteArray()
    }
    override fun toString() = "OfficeBook(private)"

    companion object {
        fun decode(data: ByteArray): OfficeBook {
            require(data.size in 1..OFFICE_LIMIT)
            DataInputStream(ByteArrayInputStream(data)).use { input ->
                fun size(max: Int) = input.readInt().also { require(it in 0..max) }
                fun boolean() = when (input.readUnsignedByte()) {
                    0 -> false
                    1 -> true
                    else -> error("Invalid flag")
                }
                require(input.readInt() == 1)
                val next = input.readInt()
                val rows = List(size(750)) {
                    val kind = OfficeKind.valueOf(input.readUTF())
                    val title = input.readUTF()
                    val id = input.readUTF()
                    val value = input.readLong()
                    val progress = input.readLong()
                    val owed = boolean()
                    val done = boolean()
                    val at = input.readLong()
                    val cycle = OfficeCycle.valueOf(input.readUTF())
                    val anchor = input.readLong()
                    val job = input.readUTF()
                    val time = input.readLong()
                    val alarm = if (job.isNotEmpty()) OfficeAlarm(time, job) else null.also { require(time == 0L) }
                    val budget = input.readUTF()
                    val people = List(size(24)) { OfficeMember(input.readUTF(), boolean()) }
                    val client = input.readUTF()
                    val issuer = input.readUTF()
                    val serial = input.readInt()
                    val issued = input.readLong()
                    val lines = List(size(12)) { OfficeLine(input.readUTF(), input.readInt(), input.readLong()) }
                    OfficeEntry(kind, title, id, value, progress, owed, done, at, cycle, anchor, alarm, budget, people,
                        client, issuer, serial, issued, lines, input.readInt(), input.readUTF(), input.readUTF(), input.readUTF())
                }
                check(input.available() == 0)
                return OfficeBook(rows, next)
            }
        }
    }
}

internal fun officeBalance(value: Long) =
    if (value >= 0) officePounds(value) + " left" else officePounds(-value) + " over budget"

internal fun OfficeEntry.documentLines(zone: ZoneId = this.zone): List<String> {
    require(kind.document)
    return buildList {
        add(kind.label + " · " + reference)
        add(title)
        add("Issued " + officeDate(issued, zone = zone))
        add((if (kind == OfficeKind.Invoice) "Due " else "Valid until ") + officeDate(at, zone = zone))
        add("From")
        add(issuer)
        add("For")
        add(customer)
        lines.forEach {
            add(it.label)
            add(it.count.toString() + " × " + officePounds(it.unit) + "  ·  " + officePounds(it.total))
        }
        add("Total (GBP) " + officePounds(total))
        if (message.isNotEmpty()) add(message)
    }
}
