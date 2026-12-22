package com.vellivex.messenger

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerInboxSearchTest {
    private val owner = "@me:example.test"
    private val contact = "@peer:example.test"
    private val direct = MessengerRoom("!private:example.test", "Direct", contact,
        MessengerMembership.Joined, true, true, contactKeyRevision = ContactKeyRevision("key"))
    private val group = MessengerRoom("!team:example.test", "Group", null, MessengerMembership.Joined,
        true, true, isGroup = true, members = listOf(owner, contact, "@other:example.test").map {
            MessengerGroupMember(it, MessengerMembership.Joined, true)
        }, canReadHistory = true)
    private val notes = MessengerRoom("!self:example.test", "Notes", null,
        MessengerMembership.Joined, true, true, selfNotes = true, canReadHistory = true)
    private val policy = MessengerSafetyPolicy()
    private val time = 1_600_000_000_000L
    private fun row(number: Int, body: String = "A message $number", mine: Boolean = false) =
        MessengerMessage("\$id$number", if (mine) owner else contact, body, time + number, mine,
            if (mine) MessengerDelivery.Sent else MessengerDelivery.Received)

    private suspend fun search(
        rooms: List<MessengerRoom>, query: String = "message", filter: ChatSearchFilter = ChatSearchFilter.All,
        safety: MessengerSafetyPolicy = policy, verifying: String? = null,
        read: suspend (MessengerRoom) -> List<MessengerMessage>?,
    ): InboxMessagePage {
        var page = InboxMessagePage()
        searchInboxMessages(owner, rooms, safety, verifying, query, filter, read) { page = it }
        return page
    }

    @Test fun searchesVerifiedChatsAndGroupsAndNotesWithoutReadingUntrustedRooms() = runBlocking {
        val invited = direct.copy(id = "!invite:test", membership = MessengerMembership.Invited)
        val unverified = direct.copy(id = "!unknown:test", peerVerified = false)
        val changed = direct.copy(id = "!changed:test", contactKeyChanged = true)
        val blocked = group.copy(id = "!blocked:test")
        val read = mutableListOf<String>()
        val hits = search(listOf(invited, changed, group, direct, notes, blocked, unverified, group), "   mESSage  ",
            safety = policy.phoneBlock(blocked.id, group = true, block = true)) { chat ->
            read += chat.id
            when (chat) {
                group -> listOf(row(2), row(4).copy(sender = "@former:example.test"))
                direct -> listOf(row(1), row(1), row(5, "Unrelated"))
                notes -> listOf(row(3, mine = true), row(6))
                else -> error("Unexpected room")
            }
        }
        assertEquals(listOf(group.id, direct.id, notes.id), read)
        assertEquals(3, hits.scanned)
        assertEquals(3, hits.total)
        assertEquals(listOf(notes.id, group.id, direct.id), hits.hits.map { it.target.room })
        assertEquals(0, search(listOf(direct, group), verifying = contact) { error("verifying") }.total)
        assertEquals(0, search(listOf(direct), " ") { error("empty query") }.total)
    }

    @Test fun searchOmitsHiddenDeletedSpoilerTimedViewOnceAndUnsentRows() = runBlocking {
        val timers = IncomingTimers().change(direct.id, ChatExpiry.Day, time + 9)
        val safety = policy.hide(direct.id, row(1).id).copy(incomingTimers = timers)
        val rows = listOf(row(0, "A **message**"), row(1), row(2, "This is ||a message||"),
            row(3).copy(delivery = MessengerDelivery.Queued), row(4).copy(callRecord = true),
            row(5).copy(expiresAt = time + 1_000_000), row(6).copy(openedHere = true),
            row(7).copy(attachment = MessengerAttachment(MessengerAttachmentKind.Image, "message.jpg",
                "image/jpeg", 100L, viewOnce = true)), row(8).copy(own = true), row(9))
        val result = search(listOf(direct), safety = safety) { rows }
        val only = result.hits.single()
        assertEquals("A message", only.excerpt)
        assertTrue(only.current(owner, direct, safety, null))
        assertFalse(only.current(owner, direct.copy(contactKeyRevision = ContactKeyRevision("changed")), safety, null))
        assertFalse(only.current(owner, direct, policy.clear(direct.id, time), null))
        assertFalse(only.current(owner, direct, safety, contact))
        assertFalse(only.current(contact, direct, safety, null))
        assertFalse(only.toString().contains(only.excerpt))
    }

    @Test fun confidentialPreviewHasNoTextFileNameOrOtherContentAndCannotBeSearched() {
        val timers = IncomingTimers().change(direct.id, ChatExpiry.Hour, time)
        val safety = policy.copy(incomingTimers = timers)
        val text = row(10, "Private text").copy(replyToId = row(2).id)
        assertNull(inboxProjection(owner, direct, text, safety, preview = false, now = time + 20))
        val snippet = requireNotNull(inboxProjection(owner, direct, text, safety, preview = true, now = time + 20))
        assertEquals("", snippet.text)
        assertNull(snippet.replyToId)
        assertEquals(time + 10 + ChatExpiry.Hour.millis, snippet.expiresAt)
        assertNull(inboxProjection(owner, direct, text, safety, true, time + 10 + ChatExpiry.Hour.millis))
        val once = row(11).copy(attachment = MessengerAttachment(MessengerAttachmentKind.Video,
            "private.mp4", "video/mp4", 22L, 123L, true))
        val masked = requireNotNull(inboxProjection(owner, direct, once, policy, true, time + 20))
        assertEquals("", masked.text)
        assertEquals(MessengerAttachment(MessengerAttachmentKind.Video, "", "", 0L, viewOnce = true), masked.attachment)
        assertNull(inboxProjection(owner, direct, once, policy, false, time + 20))
        assertNull(inboxProjection(owner, direct.copy(peerVerified = false), text, safety, true, time + 20))
    }

    @Test fun filtersFileNamesAndChoicesAndTrimsAroundTheMatch() = runBlocking {
        val file = row(1, "").copy(attachment = MessengerAttachment(MessengerAttachmentKind.File,
            "path/ticket.pdf", "application/pdf", 10L))
        val poll = row(2, "Choose").copy(poll = MessengerPoll("Choose", listOf("Taxi", "Train ticket"), false))
        val long = row(3, "x".repeat(300) + "\u202eTicket \n" + "x".repeat(500), mine = true)
        val rows = listOf(file, poll, long)
        suspend fun only(filter: ChatSearchFilter) = search(listOf(group), "ticket", filter) { rows }.hits.single()
        assertEquals("ticket.pdf", only(ChatSearchFilter.Files).excerpt)
        assertEquals("Train ticket", only(ChatSearchFilter.Polls).excerpt)
        val sent = only(ChatSearchFilter.Sent).excerpt
        assertTrue(sent.length < 128)
        assertTrue(sent.contains("Ticket"))
        assertFalse(sent.contains('\u202e'))
        assertFalse(sent.contains('\n'))
    }

    @Test fun newestHundredAcrossRoomsAndUnavailableRoomCounter() = runBlocking {
        val result = search(listOf(direct, group, notes)) {
            when (it) {
                direct -> (1..120).map { i -> row(i) }
                group -> (121..131).map { i -> row(i) }
                else -> null
            }
        }
        assertEquals(3, result.scanned)
        assertEquals(1, result.unavailable)
        assertEquals(131, result.total)
        assertEquals(INBOX_SEARCH_LIMIT, result.hits.size)
        assertEquals(row(131).id, result.hits.first().target.event)
        assertEquals(row(32).id, result.hits.last().target.event)
    }

    @Test fun onlyEligibleLiveRowInCorrectChatCanBeHighlighted() {
        val target = InboxJump(direct.id, row(2).id)
        val copy = ChatTimelineItem.Restored(HistoryLine(direct.id, direct.title, row(2).id, contact, time, "Message"))
        val items = listOf(copy, ChatTimelineItem.Live(row(2)))
        assertEquals(1, target.match(owner, direct, items, null))
        assertEquals(-1, target.match(owner, direct, listOf(copy), null))
        assertEquals(-1, target.match(owner, group, items, null))
        assertEquals(-1, target.match(owner, direct, items, contact))
        assertEquals(-1, target.match(owner, direct, listOf(ChatTimelineItem.Live(row(2).copy(expiresAt = time))), null))
    }

    @Test fun cancelledScanPublishesNothingAndDoesNotOpenTheNextChat() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var reads = 0
        val job = launch {
            searchInboxMessages(owner, listOf(direct, group), policy, null, "message", ChatSearchFilter.All,
                read = { reads++; started.complete(Unit); awaitCancellation() },
                progress = { error("Published a cancelled query") })
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(1, reads)
    }
}
