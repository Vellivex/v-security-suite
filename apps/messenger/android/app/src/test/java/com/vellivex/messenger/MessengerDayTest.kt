package com.vellivex.messenger

import java.time.ZoneId
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class MessengerDayTest {
    private val key = "aabbccdd11223344"
    private val milk = DayRow("Milk")
    private val bread = DayRow("Bread")
    private val basket = DayItem(DayKind.Buy, title = "Friday shop", rows = listOf(milk, bread))
    private val alert = DayItem(DayKind.Alert, title = "Collect parcel", time = 1_800_000_000_000L,
        note = "Bring reference", alarm = UUID.randomUUID().toString())
    private fun message(i: Int, content: DayPost) = MessengerMessage("id$i", "person$i", content.text(),
        i.toLong(), false, MessengerDelivery.Received)

    @Test fun accountRecordsRecoverWithTicksNotesAndPrivateJobs() {
        val book = DayBook(listOf(basket, alert, DayItem(DayKind.Diary, title = "Weekend", time = alert.time,
            note = "Line one\nLine two\n☐ Not a checklist"), DayItem(DayKind.Todo, title = "Kitchen", rows = listOf(milk.copy(checked = true)))))
        assertEquals(book, DayBook.decode(book.encode()))
        assertFalse(book.toString().contains("Collect"))
        assertTrue(runCatching { DayBook.decode("{}".encodeToByteArray()) }.isFailure)
        assertTrue(runCatching { DayBook(listOf(basket,basket)) }.isFailure)
        assertTrue(runCatching { DayBook(listOf(alert,alert.copy(id = basket.id))) }.isFailure)
    }

    @Test fun openingSharedDataCannotArmSomeoneElsesPhone() {
        val post = requireNotNull(alert.forChat(key))
        assertFalse(post.text().contains(alert.id))
        assertFalse(post.text().contains(requireNotNull(alert.alarm)))
        val personal = requireNotNull(dayPost(post.text())).localCopy()
        assertNull(personal.alarm)
        assertNotEquals(alert.id, personal.id)
        assertEquals(alert.time, personal.time)
        assertEquals(alert.note, personal.note)
    }

    @Test fun retiredAndPrematureAlarmIdsAreSilent() {
        val id = UUID.fromString(alert.alarm!!)
        assertFalse(alert.shouldNotify(id, alert.time - 1))
        assertTrue(alert.shouldNotify(id, alert.time))
        assertFalse(alert.shouldNotify(UUID.randomUUID(),alert.time))
        assertFalse(alert.copy(alarm = null).shouldNotify(id,alert.time))
        assertFalse(alert.copy(done = true).shouldNotify(id,alert.time))
        val book = DayBook(listOf(alert)).updating(alert, null)
        assertTrue(book.entries.none { it.shouldNotify(id,alert.time) })
    }

    @Test fun diaryOffsetSurvivesOtherPhonesAndSummerTime() {
        val note = alert.copy(kind = DayKind.Diary, note = "One\nTwo · Three", time = 1_720_000_000_000L)
        val first = requireNotNull(note.forChat(key, ZoneId.of("Europe/London")))
        val second = requireNotNull(note.forChat(key, ZoneId.of("Asia/Tokyo")))
        assertNotEquals(first.moment, second.moment)
        assertEquals(first.localCopy().time, second.localCopy().time)
        assertEquals(note.note, dayPost(first.text())?.note)
        assertNull(dayPost(first.text().replace(first.moment,"invalid")))
    }

    @Test fun simultaneousTicksMergeWithoutRepeatingTheOtherRows() {
        val invite = requireNotNull(basket.forChat(key))
        val first = message(1, invite)
        val initial = sharedDays(listOf(first)).single()
        val one = requireNotNull(initial.changes(listOf(milk.copy(checked = true), bread)))
        val two = requireNotNull(initial.changes(listOf(milk, bread.copy(checked = true))))
        assertFalse(one.text().contains("Bread"))
        assertFalse(two.text().contains("Milk"))
        val merged = sharedDays(listOf(first, message(2,one), message(3,two))).single()
        assertTrue(merged.current.rows.all { it.checked })
        val undo = requireNotNull(merged.changes(listOf(milk, bread.copy(checked = true), DayRow("Rice"))))
        val after = sharedDays(listOf(first,message(2,one),message(3,two),message(4,undo))).single()
        assertEquals(listOf(milk, bread.copy(checked = true), DayRow("Rice")), after.current.rows)
        assertNull(after.changes(listOf(milk)))
    }

    @Test fun listUpdatesCannotEscapeTheirRoomOrReplaceTheRoot() {
        val invite = requireNotNull(basket.forChat(key))
        val update = invite.copy(update = true, rows = listOf(milk.copy(checked = true)))
        val m = message(1, invite)
        val answer = message(2, update)
        assertTrue(sharedDays(listOf(answer)).isEmpty())
        assertTrue(sharedDays(listOf(m,m.copy(id = "other"))).isEmpty())
        assertTrue(sharedDays(listOf(m.copy(expiresAt = Long.MAX_VALUE),answer)).isEmpty())
        val wrong = listOf(answer.copy(edited = true),answer.copy(forwarded = true),answer.copy(waitingForRead = true),
            message(3,update.copy(kind = DayKind.Todo)),message(4,update.copy(title = "Other")),
            message(5,update.copy(key = "0".repeat(16))))
        for (event in wrong) assertEquals(invite, sharedDays(listOf(m,event)).single().current)
    }

    @Test fun privateListsNeverChangeWhenPublishedCopyIsUpdated() {
        val saved = DayBook(listOf(basket))
        val changed = basket.copy(rows = listOf(milk.copy(checked = true), bread))
        val next = saved.updating(basket, changed)
        assertEquals(false, saved.entries.single().rows.first().checked)
        assertEquals(true, next.entries.single().rows.first().checked)
        assertTrue(runCatching { next.updating(basket,null) }.isFailure)
        assertTrue(runCatching { next.updating(null,basket) }.isFailure)
        assertTrue(next.updating(changed, null).entries.isEmpty())
    }

    @Test fun malformedRowsAndOversizedChatCardsAreRejected() {
        assertFalse(validDayRows(listOf(milk, DayRow("milk"))))
        assertFalse(validDayRows(listOf(DayRow("one\ntwo"))))
        assertFalse(validDayRows(List(41) { DayRow("row$it") }))
        assertFalse(validDayRows(emptyList()))
        assertNull(alert.copy(note = "あ".repeat(2000)).forChat(key))
        assertNull(alert.copy(note = "||secret||").forChat(key))
        assertNull(dayPost(basket.forChat(key)!!.text().replace("☐ ", "× ")))
        assertNull(dayPost(basket.forChat(key)!!.text() + "\nextra"))
        assertNull(basket.forChat("x"))
    }

    @Test fun usernamesAreValidWithoutUsingProfileData() {
        repeat(40) {
            val name = suggestedContactName()
            assertEquals(name, contactUsername(name))
            assertFalse(name.startsWith("vx_"))
        }
    }

    @Test fun recurrenceUsesCalendarDaysAndNeverSendsRepeatChoicesToOtherPeople() {
        val zone = ZoneId.of("Europe/London")
        val start = java.time.ZonedDateTime.of(2027,3,27,8,0,0,0,zone)
        val entry = alert.copy(time = start.toInstant().toEpochMilli(), repeatDays = 1)
        val next = requireNotNull(entry.nextOccurrence(entry.time,zone))
        assertEquals(8, java.time.Instant.ofEpochMilli(next.time).atZone(zone).hour)
        assertEquals(23L * 60L * 60L * 1000L, next.time - entry.time)
        assertNotEquals(entry.alarm, next.alarm)
        val late = start.plusDays(17).toInstant().toEpochMilli()
        val weekly = requireNotNull(entry.copy(repeatDays = 7).nextOccurrence(late,zone))
        assertEquals(start.plusWeeks(3).toInstant().toEpochMilli(), weekly.time)
        assertNull(entry.copy(done = true).nextOccurrence(entry.time,zone))
        assertEquals(0, entry.forChat(key,zone)!!.localCopy().repeatDays)
        val stored = DayBook(listOf(entry))
        assertEquals(stored, DayBook.decode(stored.encode()))
    }
}
