package com.vellivex.messenger

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MessengerAttachmentReadTest {
    private val owner = "@me:example.test"
    private val contact = "@contact:example.test"
    private val room = MessengerRoom("!chat:example.test", "Contact", contact, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("fixture"))
    private val pdf = MessengerAttachment(MessengerAttachmentKind.File, "sample.pdf", "application/pdf", 100L)
    private val pdfBytes = "%PDF-1.5".encodeToByteArray().copyOf(100)
    private val message = MessengerMessage("\$doc", contact, "Sensitive caption", 1_000L, false,
        MessengerDelivery.Received, pdf, expiresAt = 11_000L)
    private val target = AttachmentReadTarget(owner, room, message)
    private val state = MessengerState(userId = owner, selectedRoomId = room.id, rooms = listOf(room),
        recovery = MessengerRecovery.Ready, messages = listOf(message))

    @Test fun timedPdfUsesTheIsolatedReaderOnSendAndReceiveAndNeverFallsBackToText() = runBlocking<Unit> {
        var renders = 0
        assertNull(PrivateTextDocument.inspect(pdf, pdfBytes))
        assertTrue(validateTimedDocument(pdf, pdfBytes) { renders++; true })
        assertTrue(validateTimedDocument(pdf, pdfBytes, 10L, { 9L }) { renders++; true })
        assertFalse(validateTimedDocument(pdf, pdfBytes, 10L, { 9L }) { renders++; false })
        assertEquals(3, renders)
        for (invalid in listOf(pdf.copy(size = 101L), pdf.copy(viewOnce = true), pdf.copy(durationMillis = 1L),
            pdf.copy(mimeType = "application/octet-stream"), pdf.copy(kind = MessengerAttachmentKind.Image))) {
            assertFalse(validateTimedDocument(invalid, pdfBytes) { error("Invalid PDF cannot reach the renderer") })
        }
        assertFalse(validateTimedDocument(pdf, ByteArray(100)) { error("Missing PDF header") })
        val text = pdf.copy(mimeType = "text/plain")
        assertTrue(validateTimedDocument(text, ByteArray(100) { 65 }) { error("Text cannot reach the renderer") })
        assertFalse(validateTimedDocument(text, pdfBytes) { error("Invalid text cannot reach the renderer") })
    }

    @Test fun expiryBeforeOrDuringRenderingPreventsRelease() = runBlocking<Unit> {
        var clock = 10_999L
        assertFalse(validateTimedDocument(pdf, pdfBytes, message.expiresAt, { clock }) { clock++; true })
        assertFalse(validateTimedDocument(pdf, pdfBytes, message.expiresAt, { clock }) { error("Expired before rendering") })
        assertFalse(mediaDeadlineOpen(message.expiresAt, -1L))
        assertTrue(mediaDeadlineOpen(null, Long.MAX_VALUE))
    }

    @Test fun replacementRevocationAndAmbiguousEventsInvalidateTheOriginalPreview() {
        assertTrue(target.current(state, 10_999L))
        assertFalse(target.current(state, 11_000L))
        assertFalse(target.current(state.copy(userId = contact), 2_000L))
        assertFalse(target.current(state.copy(recovery = MessengerRecovery.Checking), 2_000L))
        assertFalse(target.current(state.copy(messages = emptyList()), 2_000L))
        assertFalse(target.current(state.copy(messages = listOf(message, message)), 2_000L))
        for (bad in listOf(message.copy(id = "\$other"), message.copy(sender = owner), message.copy(own = true),
            message.copy(timestampMillis = 2_000L), message.copy(attachment = pdf.copy(size = 999)),
            message.copy(attachment = null), message.copy(expiresAt = null), message.copy(expiresAt = 12_000L))) {
            assertFalse(target.current(state.copy(messages = listOf(bad)), 2_000L))
        }
        for (bad in listOf(room.copy(id = "!other:example.test"), room.copy(peerId = owner), room.copy(encrypted = false),
            room.copy(peerVerified = false), room.copy(contactKeyChanged = true), room.copy(membership = MessengerMembership.Invited),
            room.copy(contactComparison = ContactComparison.Changed), room.copy(contactKeyRevision = ContactKeyRevision("replacement")),
            room.copy(selfNotes = true), room.copy(isGroup = true, canReadHistory = true))) {
            assertFalse(target.matches(bad, message, 2_000L))
        }
        assertFalse(target.toString().contains(message.text))
        assertFalse(target.toString().contains(pdf.name))
    }

    @Test fun deliveryReactionsAndOpenedMarkerDoNotInvalidateALegitimatePreview() {
        val image = MessengerAttachment(MessengerAttachmentKind.Image, "photo.jpg", "image/jpeg", 80L, viewOnce = true)
        val once = message.copy(attachment = image, expiresAt = null)
        val onceTarget = AttachmentReadTarget(owner, room, once)
        assertTrue(onceTarget.matches(room, once.copy(openedHere = true), 10_000L))
        assertFalse(onceTarget.matches(room, once.copy(attachment = image.copy(viewOnce = false)), 10_000L))
        assertTrue(target.matches(room, message.copy(reactions = listOf(MessengerReaction("👍", 1, false))), 2_000L))
        val mine = message.copy(sender = owner, own = true, delivery = MessengerDelivery.Sent)
        val mineTarget = AttachmentReadTarget(owner, room, mine)
        assertTrue(mineTarget.matches(room, mine.copy(deviceDelivered = true), 10_999L))
        assertFalse(mineTarget.matches(room, mine, 11_000L))
    }

    @Test fun expiryCancellationOrRejectionWipesUnreleasedPlaintext() = runBlocking<Unit> {
        val released = pdfBytes.copyOf()
        val bytes = receiveAttachmentBytes({ 10_999L }) { hold -> hold(released, message.expiresAt); true }
        assertSame(released, bytes)
        assertArrayEquals(pdfBytes, bytes)
        released.fill(0)
        for (case in listOf("expired", "rejected", "exception", "cancelled")) {
            val pending = pdfBytes.copyOf()
            val resume = if (case == "expired") 11_000L else 10_999L
            val outcome = runCatching {
                receiveAttachmentBytes({ resume }) { hold ->
                    hold(pending, message.expiresAt)
                    when (case) {
                        "exception" -> error("Read stopped")
                        "cancelled" -> throw CancellationException("Viewer closed")
                        "rejected" -> false
                        else -> true
                    }
                }
            }
            assertNull(outcome.getOrNull())
            assertArrayEquals(ByteArray(pending.size), pending)
        }
        val abandoned = pdfBytes.copyOf()
        val reader = launch {
            receiveAttachmentBytes { hold ->
                hold(abandoned, null)
                cancel()
                true
            }
            fail("A cancelled viewer cannot receive bytes")
        }
        reader.join()
        assertTrue(reader.isCancelled)
        assertArrayEquals(ByteArray(abandoned.size), abandoned)
    }

    @Test fun anOpenPreviewCannotOutliveEitherClockOrRecoverFromRollback() {
        val regular = MediaPreviewWindow(6_000L, 1_000L, 20L)
        assertEquals(4_000L, regular.remaining(2_000L, 1_020L))
        assertEquals(1_000L, regular.remaining(5_000L, 1_120L))
        assertEquals(0L, regular.remaining(6_000L, 1_220L))
        assertEquals(0L, regular.remaining(1_000L, 20L))
        val slowWall = MediaPreviewWindow(6_000L, 1_000L, 20L)
        assertEquals(0L, slowWall.remaining(1_001L, 5_020L))
        val rollback = MediaPreviewWindow(6_000L, 1_000L, 20L)
        assertEquals(4_000L, rollback.remaining(2_000L, 1_020L))
        assertEquals(0L, rollback.remaining(1_500L, 1_021L))
        assertEquals(0L, rollback.remaining(2_500L, 1_022L))
        assertEquals(0L, MediaPreviewWindow(6_000L, 1_000L, 20L).remaining(1_001L, 19L))
    }
}
