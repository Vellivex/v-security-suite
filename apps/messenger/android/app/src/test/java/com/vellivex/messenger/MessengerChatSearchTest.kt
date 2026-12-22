package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerChatSearchTest {
    private val message = MessengerMessage("text", "@contact:test", "A **formatted** note ||private phrase||", 100,
        false, MessengerDelivery.Received)
    private fun attachment(kind: MessengerAttachmentKind, once: Boolean = false) =
        message.copy(id = kind.name, text = "A caption", attachment =
            MessengerAttachment(kind, "Sample $kind", "application/octet-stream", 1, viewOnce = once))

    @Test fun typedQueriesSearchVisibleWordsAndRespectTheFilter() {
        val messages = listOf(message,
            message.copy(id = "sent", sender = "@self:test", own = true, delivery = MessengerDelivery.Sent,
                text = "See https://example.org", pinOrder = 0),
            message.copy(id = "poll", text = "Time?", poll = MessengerPoll("Time?", listOf("Early", "Late"), false)),
            attachment(MessengerAttachmentKind.File), attachment(MessengerAttachmentKind.Gif),
            attachment(MessengerAttachmentKind.Video), attachment(MessengerAttachmentKind.Voice))
        fun find(filter: ChatSearchFilter, query: String = "") = searchChatMessages(messages, query, filter).map { it.id }
        assertEquals(listOf("text"), find(ChatSearchFilter.All, "a formatted NOTE"))
        assertTrue(find(ChatSearchFilter.All, "private phrase").isEmpty())
        assertEquals(listOf("Video", "Gif"), find(ChatSearchFilter.Media))
        assertEquals(listOf("File"), find(ChatSearchFilter.Files, "sample"))
        assertEquals(listOf("Voice"), find(ChatSearchFilter.Audio, "caption"))
        assertEquals(listOf("poll"), find(ChatSearchFilter.Polls, "early"))
        assertEquals(listOf("sent"), find(ChatSearchFilter.Sent))
        assertEquals(listOf("sent"), find(ChatSearchFilter.Links))
        assertEquals(listOf("sent"), find(ChatSearchFilter.Pinned))
        assertTrue(find(ChatSearchFilter.Received, "@self").isEmpty())
        assertEquals(6, find(ChatSearchFilter.Received).size)
    }

    @Test fun timersAndSingleViewMediaNeverAppearInSearchEvenBySender() {
        val excluded = listOf(message.copy(expiresAt = 10_000),
            message.copy(waitingForRead = true), message.copy(openWindowMillis = 1_000L),
            attachment(MessengerAttachmentKind.Image, true), attachment(MessengerAttachmentKind.Video).copy(openedHere = true))
        for (filter in ChatSearchFilter.entries) {
            assertTrue(searchChatMessages(excluded, "contact", filter).isEmpty())
            assertTrue(searchChatMessages(excluded, "", filter).isEmpty())
        }
    }

    @Test fun onlyTheDisplayedAttachmentNameIsSearchable() {
        val item = message.copy(attachment = MessengerAttachment(MessengerAttachmentKind.File,
            "private-directory/timetable.pdf", "application/pdf", 1))
        assertTrue(searchChatMessages(listOf(item), "private-directory").isEmpty())
        assertEquals(listOf(item), searchChatMessages(listOf(item), "timetable", ChatSearchFilter.Files))
    }

    @Test fun cacheAndPartialPagesRespectTheVisibleLimitAndBoundEveryRequest() {
        val cached = earlierSearchPlan(200, 920, atStart = false, extended = true)
        assertEquals(700, cached.displayLimit)
        assertEquals(0, cached.request)
        val local = earlierSearchPlan(700, 920, atStart = true, extended = true)
        assertEquals(920, local.displayLimit)
        assertEquals(0, local.request)
        assertEquals(EarlierSearchResult.Start, earlierSearchResult(920, 920, atStart = true))
        val partial = earlierSearchPlan(700, 235, atStart = false, extended = true)
        assertEquals(500, partial.request)
        assertEquals(735, partial.displayLimit)
        assertEquals(100, earlierSearchPlan(700, 235, atStart = false, extended = false).request)
        val last = earlierSearchPlan(5_000, 4_990, atStart = false, extended = true)
        assertEquals(5_000, last.displayLimit)
        assertEquals(10, last.request)
        assertEquals(EarlierSearchResult.More, earlierSearchResult(5_000, 4_990, atStart = false))
        assertEquals(EarlierSearchResult.Limit, earlierSearchResult(5_000, 5_000, atStart = false))
        assertEquals(0, earlierSearchPlan(5_000, 5_100, atStart = false, extended = true).request)
        assertEquals(0, earlierSearchPlan(1_000, 30, atStart = true, extended = true).request)
    }

    @Test fun selectionFollowsAnEventAcrossUpdatesAndFallsBackWhenRemoved() {
        val second = message.copy(id = "second")
        val newest = message.copy(id = "third")
        assertEquals(-1, chatMatchIndex(emptyList(), "second"))
        assertEquals(0, chatMatchIndex(listOf(second, message), null))
        assertEquals(1, chatMatchIndex(listOf(newest, second, message), second.id))
        assertEquals(0, chatMatchIndex(listOf(newest, message), second.id))
    }
}
