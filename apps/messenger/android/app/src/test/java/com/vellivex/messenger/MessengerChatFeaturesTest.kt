package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerChatFeaturesTest {
    private val text = MessengerMessage("message", "@contact:test", "An earlier thought", 1000, false, MessengerDelivery.Received)
    private val file = text.copy(id = "file", text = "Photo", attachment =
        MessengerAttachment(MessengerAttachmentKind.File, "Booking.PDF", "application/pdf", 500))

    @Test fun searchMatchesTextSenderAndFilenameInReverseTimelineOrder() {
        val messages = listOf(text, file)
        assertEquals(listOf("file", "message"), searchChatMessages(messages, " CONTACT ").map { it.id })
        assertEquals(listOf("file"), searchChatMessages(messages, "pdf").map { it.id })
        assertEquals(listOf("message"), searchChatMessages(messages, "thought").map { it.id })
        assertTrue(searchChatMessages(messages, " ").isEmpty())
    }

    @Test fun callAndTimedMessagesAreIneligibleForForwardAndEdit() {
        assertTrue(text.canForward())
        assertFalse(text.canEdit())
        assertTrue(text.copy(own = true).canEdit())
        assertFalse(file.copy(own = true).canEdit())
        assertFalse(text.copy(expiresAt = 2000).canForward())
        assertFalse(text.copy(callRecord = true, own = true).canEdit())
        assertFalse(text.copy(delivery = MessengerDelivery.Queued).canForward())
    }

    @Test fun reopeningTimedTextKeepsTheOriginalDeadlineAndPlaceholder() {
        val content = timedTextContent("Private timed text", ChatExpiry.Hour)
        assertFalse(content.getString("body").contains("Private"))
        val then = 1000L
        val a = parseTimedText(content, then)
        val b = parseTimedText(org.json.JSONObject(content.toString()), then)
        assertEquals(then + ChatExpiry.Hour.millis, a?.expiresAt)
        assertEquals(a, b)
        content.getJSONObject(EXPIRY_FIELD).put("duration_ms", -1)
        assertNull(parseTimedText(content, then))
    }

    @Test fun gifSearchUsesBuiltInTagsAndLabels() {
        assertEquals("goodnight", matchingChatGifs(" Moon ").single().file)
        assertEquals("thanks", matchingChatGifs("Thank").single().file)
        assertTrue(matchingChatGifs("unknown").isEmpty())
        assertEquals(reactionGifs, matchingChatGifs(""))
    }
}
