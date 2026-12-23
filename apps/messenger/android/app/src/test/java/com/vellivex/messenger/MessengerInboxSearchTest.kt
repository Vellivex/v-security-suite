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
        depth: InboxSearchDepth = InboxSearchDepth.Recent, after: InboxPageCursor? = null,
        read: suspend (MessengerRoom) -> List<MessengerMessage>?,
    ): InboxMessagePage {
        var page = InboxMessagePage()
        searchInboxMessages(owner, rooms, safety, verifying, query, filter, read, depth, after) { page = it }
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

    @Test fun localAttachmentLimitMasksCaptionsAndFilenamesAndRevokesEarlierSearchHits() = runBlocking {
        val media = row(5, "Confidential caption").copy(attachment =
            MessengerAttachment(MessengerAttachmentKind.File, "private.pdf", "application/pdf", 100L))
        val old = search(listOf(direct), "private.pdf") { listOf(media) }.hits.single()
        val timers = IncomingTimers().changeMedia(direct.id, ChatExpiry.Hour, time)
        val current = policy.copy(incomingTimers = timers)
        assertFalse(old.current(owner, direct, current, null))
        assertEquals(0, search(listOf(direct), "caption", safety = current) { listOf(media) }.total)
        assertNull(inboxProjection(owner, direct, media, current, false, time + 10L))
        val preview = requireNotNull(inboxProjection(owner, direct, media, current, true, time + 10L))
        assertEquals("", preview.text)
        assertEquals("", preview.attachment?.name)
        assertEquals(time + 5L + ChatExpiry.Hour.millis, preview.expiresAt)
        assertNull(inboxProjection(owner, direct, media, current, true, requireNotNull(preview.expiresAt)))
        assertEquals(1, search(listOf(direct), "caption", safety = current) { listOf(row(5, "Caption")) }.total)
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

    @Test fun onlyEligibleLiveRowInCorrectChatCanBeHighlighted() = runBlocking {
        val target = search(listOf(direct)) { listOf(row(2)) }.hits.single().target
        val copy = ChatTimelineItem.Restored(HistoryLine(direct.id, direct.title, row(2).id, contact, time, "Message"))
        val items = listOf(copy, ChatTimelineItem.Live(row(2)))
        assertEquals(1, target.match(owner, direct, items, null, policy))
        assertEquals(-1, target.match(owner, direct, listOf(copy), null, policy))
        assertEquals(-1, target.match(owner, group, items, null, policy))
        assertEquals(-1, target.match(owner, direct, items, contact, policy))
        assertEquals(-1, target.match(owner, direct, items, null, null))
        assertEquals(-1, target.match(owner, direct, items + items.last(), null, policy))
        assertEquals(-1, target.match(owner, direct, items, null, policy.hide(direct.id, target.event)))
        assertEquals(-1, target.match(owner, direct.copy(contactKeyRevision = ContactKeyRevision("rotated")), items, null, policy))
        assertEquals(-1, target.match(owner, direct, items, null, policy.copy(
            incomingTimers = IncomingTimers().change(direct.id, ChatExpiry.Hour, time))))
        val changed = listOf(row(2).copy(expiresAt = time), row(2).copy(timestampMillis = time),
            row(2).copy(waitingForRead = true), row(2).copy(openWindowMillis = 10_000L),
            row(2, mine = true), row(2).copy(delivery = MessengerDelivery.Queued))
        for (row in changed) {
            assertEquals(-1, target.match(owner, direct, listOf(ChatTimelineItem.Live(row)), null, policy))
        }
    }

    @Test fun extendedSearchAndOpeningShareTheSameBoundedLocalWindow() = runBlocking {
        val rows = (1..1_200).map { index ->
            row(index, if (index in listOf(200, 201, 1_000, 1_001)) "Station" else "Other")
        }
        val recent = search(listOf(direct), "station") { rows }
        assertEquals(listOf(row(1_001).id), recent.hits.map { it.target.event })
        assertEquals(InboxSearchDepth.Recent, recent.hits.single().target.depth)
        val extended = search(listOf(direct), "station", depth = InboxSearchDepth.Extended) { rows }
        assertEquals(listOf(row(1_001).id, row(1_000).id, row(201).id), extended.hits.map { it.target.event })
        val target = extended.hits.last().target
        val live = chatTimeline(rows.takeLast(target.depth.limit), emptyList())
        assertEquals(1_000, live.size)
        assertEquals(0, target.match(owner, direct, live, null, policy))
        assertEquals(-1, target.match(owner, direct, live.drop(1), null, policy))
        assertEquals(-1, target.match(owner, direct, live, null, policy.phoneBlock(contact, false, true)))
        assertFalse(target.toString().contains("Station"))
    }

    @Test fun pagingWithTiedTimestampsReturnsEachEligibleRoomEventExactlyOnce() = runBlocking {
        val rows = (1..131).map { row(it).copy(timestampMillis = time) }
        val expected = listOf(direct, group).flatMap { chat -> rows.map { chat.id to it.id } }.toSet()
        val pages = mutableListOf<Int>()
        val seen = mutableSetOf<Pair<String, String>>()
        var after: InboxPageCursor? = null
        do {
            val rooms = if (pages.size % 2 == 0) listOf(direct, group) else listOf(group, direct)
            val page = search(rooms, after = after) { rows }
            assertEquals(expected.size, page.total)
            for (hit in page.hits) assertTrue(seen.add(hit.target.room to hit.target.event))
            pages += page.hits.size
            after = page.next
            assertTrue(pages.size <= 3)
        } while (after != null)
        assertEquals(listOf(100, 100, 62), pages)
        assertEquals(expected, seen)
    }

    @Test fun olderPagesRecheckBlockedRoomsAndDoNotRetainHiddenSnippets() = runBlocking {
        val rows = (1..500).map { row(it) }
        val first = search(listOf(direct), depth = InboxSearchDepth.Extended) { rows }
        val next = requireNotNull(first.next)
        assertFalse(next.toString().contains("message"))
        val hidden = policy.hide(direct.id, row(400).id)
        val second = search(listOf(direct), safety = hidden, depth = InboxSearchDepth.Extended, after = next) { rows }
        assertEquals(row(399).id, second.hits.first().target.event)
        assertEquals(499, second.total)
        val blocked = search(listOf(direct), safety = policy.phoneBlock(contact, false, true),
            depth = InboxSearchDepth.Extended, after = next) { error("Blocked chat was opened") }
        assertTrue(blocked.hits.isEmpty())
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

    @Test fun incomingGroupTimersRevokeExistingSearchHitsAndConcealFileNamesAndText() = runBlocking {
        val body = row(10)
        val file = row(12).copy(attachment = MessengerAttachment(MessengerAttachmentKind.Image,
            "message.jpg", "image/jpeg", 100L))
        val own = row(13, mine = true)
        val rows = listOf(body, file, own)
        val before = search(listOf(group)) { rows }
        assertEquals(3, before.total)
        val safety = policy.copy(incomingTimers = IncomingTimers()
            .change(group.id, null, time, afterReading = ChatExpiry.Hour)
            .changeMedia(group.id, ChatExpiry.Hour, time))
        val allowed = before.hits.filter { it.current(owner, group, safety, null) }
        assertEquals(own.id, allowed.single().target.event)
        assertEquals(own.id, search(listOf(group), safety = safety) { rows }.hits.single().target.event)
        assertEquals("", requireNotNull(inboxProjection(owner, group, body, safety, true, time + 30L)).text)
        val stub = requireNotNull(inboxProjection(owner, group, file, safety, true, time + 30L))
        assertEquals("", stub.text)
        assertEquals("", stub.attachment?.name)
        assertNull(inboxProjection(owner, group, file, safety, true, time + 12L + ChatExpiry.Hour.millis))
    }

    private fun archived(n: Int, room: MessengerRoom = direct, body: String = "Station $n",
        file: MessengerAttachment? = null) =
        HistoryLine(room.id, "Former title", "\$id$n", if (room.selfNotes) owner else contact,
            time + n, body, file)

    private fun unlocked(lines: List<HistoryLine>, chats: List<MessengerRoom> = listOf(direct),
        single: Boolean = false): RestoredChatCopies {
        val state = MessengerState(owner, rooms = chats, connection = MessengerConnection.Synced,
            recovery = MessengerRecovery.Ready, selectedRoomId = if (single) chats.first().id else null)
        val grant = checkNotNull(if (single) RestoredChatScope.active(state, "store", policy, true)
            else RestoredChatScope.verifiedChats(state, "store", policy, true))
        val index = HistoryIndex(lines, HistoryCount(lines.size, lines.count { it.attachment != null }, 0), owner, "store")
        return RestoredChatCopies(checkNotNull(grant.project(index, policy)), grant)
    }

    private suspend fun merged(copies: RestoredChatCopies?, query: String = "station",
        chats: List<MessengerRoom> = listOf(direct), safety: MessengerSafetyPolicy = policy,
        filter: ChatSearchFilter = ChatSearchFilter.All, after: InboxPageCursor? = null,
        read: suspend (MessengerRoom, String?) -> LocalInboxSnapshot? = { room, store ->
            LocalInboxSnapshot(emptyList(), store?.let { RestoredCopyGuard(owner, it, room.id, true).snapshot() })
        }): InboxMessagePage {
        var result = InboxMessagePage()
        searchInboxPage(owner, chats, safety, null, query, filter, InboxSearchDepth.Recent,
            after, copies, read) { result = it }
        return result
    }

    @Test fun verifiedCopiesAndLiveRowsShareOneStableNewestFirstPageAcrossChats() = runBlocking {
        val rooms = listOf(direct, group, notes)
        val copies = unlocked(rooms.flatMap { room -> (1..84).map { archived(it, room) } }, rooms)
        val pages = mutableListOf<InboxSearchResult>()
        var cursor: InboxPageCursor? = null
        do {
            val page = merged(copies, chats = rooms, after = cursor) { room, store ->
                val live = row(42, "Station live", mine = room.selfNotes)
                LocalInboxSnapshot(listOf(live), RestoredCopyGuard(owner, checkNotNull(store), room.id, true).snapshot())
            }
            assertEquals(252, page.total)
            assertTrue(page.results.size in 1..INBOX_SEARCH_LIMIT)
            pages.addAll(page.results)
            cursor = page.next
        } while (cursor != null)
        assertEquals(252, pages.map { it.cursor.room to it.cursor.event }.toSet().size)
        assertEquals(3, pages.filterIsInstance<InboxMessageHit>().size)
        assertEquals(249, pages.filterIsInstance<InboxRestoredHit>().size)
        assertTrue(pages.zipWithNext().all { (a, b) ->
            a.timestamp > b.timestamp || a.timestamp == b.timestamp && a.cursor.room < b.cursor.room
        })
        assertTrue(pages.filter { it.cursor.event == row(42).id }.all { it.excerpt == "Station live" })
        assertFalse(copies.toString().contains(contact))
    }

    @Test fun sdkEditsHiddenRowsTimersAndNonMatchingLiveMessagesCannotRevealReplacedCopies() = runBlocking {
        val lines = (1..8).map { archived(it) }
        val copies = unlocked(lines)
        val guard = RestoredCopyGuard(owner, "store", direct.id, includeLive = true)
        guard.observe(row(1).id, false, true, row(1).copy(edited = true))
        guard.observe(row(2).id, false, false, null)
        guard.observe(row(3).id, false, false, row(3).copy(expiresAt = time + 500))
        guard.observe(row(4).id, false, false, row(4))
        guard.remove(row(5).id)
        guard.observe(row(6).id, true, false, null)
        val matches = merged(copies) { _, _ -> LocalInboxSnapshot(listOf(row(7)), guard.snapshot()) }
        assertEquals(listOf(row(8).id, row(6).id), matches.results.map { it.cursor.event })
        // Neither leaving a chat nor requesting another page re-enables known stale items.
        assertEquals(2, merged(copies).total)
        val timeline = copies.merge(direct.id, RestoredTimelineRows(lines), emptyList(), emptySet())
        assertEquals(listOf(row(6).id, row(8).id), timeline.map { (it as ChatTimelineItem.Restored).line.id })
        val hit = matches.results.first() as InboxRestoredHit
        assertTrue(hit.resolve(copies, owner, direct, policy, null) === lines.last())
        copies.observe(direct.id, emptyList(), setOf(row(8).id))
        assertNull(hit.resolve(copies, owner, direct, policy, null))
        assertEquals(1, merged(copies).total)
    }

    @Test fun failedSdkSnapshotsAndSingleChatGrantsNeverEnableGlobalSearch() = runBlocking {
        val lines = listOf(archived(1))
        val copies = unlocked(lines)
        val failed = RestoredCopyGuard(owner, "store", direct.id, true).apply { fail() }
        val invalid = listOf(null, failed, RestoredCopyGuard(owner, "store", direct.id),
            RestoredCopyGuard(contact, "store", direct.id, true),
            RestoredCopyGuard(owner, "old", direct.id, true), RestoredCopyGuard(owner, "store", group.id, true))
        for (guard in invalid) {
            val page = merged(copies) { _, _ -> LocalInboxSnapshot(emptyList(), guard?.snapshot()) }
            assertEquals(0, page.total)
            assertEquals(1, page.unavailable)
        }
        assertEquals(0, merged(copies) { _, _ -> null }.total)
        assertEquals(0, merged(null).total)
        assertEquals(0, merged(unlocked(lines, single = true)) { _, store ->
            assertNull(store)
            LocalInboxSnapshot(emptyList())
        }.total)
        assertEquals(0, merged(copies, chats = listOf(direct.copy(sharedTimerUnavailable = true))).total)
        assertEquals(0, merged(copies, chats = listOf(direct.copy(contactKeyRevision = ContactKeyRevision("changed")))).total)
    }

    @Test fun restoredSearchConcealsSpoilersAndKeepsFileAndSenderFiltersOnTheCurrentUnlock() = runBlocking {
        val file = MessengerAttachment(MessengerAttachmentKind.File, "station.pdf", "application/pdf", 42)
        val lines = listOf(archived(1, body = "||station||"), archived(2, body = "File", file = file))
        val copies = unlocked(lines)
        assertEquals(0, merged(copies, filter = ChatSearchFilter.Sent).total)
        assertEquals(1, merged(copies, filter = ChatSearchFilter.Received).total)
        assertEquals(0, merged(copies, filter = ChatSearchFilter.Media).total)
        val page = merged(copies, filter = ChatSearchFilter.Files)
        assertEquals(0, page.forUnlock(null).total)
        assertTrue(page.forUnlock(unlocked(lines)).results.isEmpty())
        val hit = page.forUnlock(copies).results.single() as InboxRestoredHit
        assertEquals(file.name, hit.excerpt)
        assertFalse(hit.toString().contains(file.name))
        assertNull(hit.resolve(null, owner, direct, policy, null))
        assertNull(hit.resolve(unlocked(lines), owner, direct, policy, null))
        assertNull(hit.resolve(copies, contact, direct, policy, null))
        assertNull(hit.resolve(copies, owner, direct, policy, contact))
        val limited = listOf(policy.hide(direct.id, lines.last().id), policy.clear(direct.id, time + 2),
            policy.phoneBlock(contact, false, true),
            policy.copy(incomingTimers = IncomingTimers().changeMedia(direct.id, ChatExpiry.Hour, time)),
            policy.withSharedTimer(direct.id, SharedTextTimer("\$on", time, ChatExpiry.Hour))
                .withSharedTimer(direct.id, SharedTextTimer("\$off", time + 5, null)))
        for (rule in limited) {
            assertNull(hit.resolve(copies, owner, direct, rule, null))
            assertEquals(0, merged(copies, safety = rule).total)
        }
    }
}
