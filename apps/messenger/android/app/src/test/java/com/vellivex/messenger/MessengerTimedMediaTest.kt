package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerTimedMediaTest {
    private val server = "test.invalid"
    private val duration = requireNotNull(ChatExpiry.fromMillis(30_000))
    private val contentBytes = "synthetic media".encodeToByteArray()
    private val upload = MatrixMediaUpload.seal(contentBytes)
    private fun file() = upload.fileAt("mxc://$server/media-id")
    private fun meta(mime: String = "image/png", voice: Boolean = false) =
        attachmentMetadata("sample", mime, contentBytes.size.toLong(), voice, if (voice) 500L else null)
    private fun outgoing(m: MessengerAttachment = meta(), text: String = "caption") =
        timedMediaContent(m, text, file(), duration, server)
    private fun read(event: JSONObject, at: Long = 2000L) = parseTimedMedia(event, 1000L, server, at)

    @Test fun supportsPhotoGifVideoAudioVoiceAndCaptionInExistingEncryptedEnvelope() {
        for (m in listOf(meta(), meta("image/gif"), meta("video/mp4"), meta("audio/ogg"), meta("audio/mp4", true))) {
            val event = JSONObject(outgoing(m).toString())
            assertEquals(setOf("msgtype", "body", EXPIRY_FIELD), event.keys().asSequence().toSet())
            assertEquals(TIMED_FALLBACK, event.getString("body"))
            assertEquals("m.text", event.getString("msgtype"))
            assertNull(parseTimedText(event, 1000))
            assertNull(parseViewOnce(event, server))
            assertFalse(isOrdinaryDeliveryMedia(event, server))
            assertFalse(isOrdinaryDeliveryText(event))
            val timed = requireNotNull(read(event))
            assertEquals(31_000L, timed.expiresAt)
            assertEquals(m, timed.media.meta)
            assertEquals("caption", timed.media.caption)
            assertArrayEquals(contentBytes, timed.media.file.decrypt(upload.bytes))
        }
        assertEquals("", requireNotNull(read(outgoing(text = ""))).media.caption)
    }

    @Test fun rejectsAtDeadlineAcrossReloadsAndAtInvalidTimestamps() {
        val event = outgoing()
        assertNotNull(read(event, 30_999L))
        assertNull(read(event, 31_000L))
        assertNull(read(JSONObject(event.toString()), Long.MAX_VALUE))
        for (at in listOf(0L, -1L, Long.MAX_VALUE - 29_999L, Long.MAX_VALUE))
            assertNull(parseTimedMedia(event, at, server, 0L))
        assertNull(parseTimedMedia(event, 1000L, "other.invalid", 1000L))
    }

    @Test fun privateDocumentsAreEncryptedAndExpireWithTheirCaptions() {
        for (mime in listOf("text/plain", "text/markdown", "text/x-markdown", "text/csv", "text/tab-separated-values")) {
            val m = meta(mime)
            val event = JSONObject(outgoing(m).toString())
            assertEquals(setOf("msgtype", "body", EXPIRY_FIELD), event.keys().asSequence().toSet())
            assertEquals(TIMED_FALLBACK, event.getString("body"))
            assertEquals(3, event.getJSONObject(EXPIRY_FIELD).getInt("version"))
            assertNull(parseTimedText(event, 1000))
            assertNull(parseViewOnce(event, server))
            assertFalse(isOrdinaryDeliveryMedia(event, server) || isOrdinaryDeliveryText(event))
            val item = requireNotNull(read(event, 30_999L))
            assertEquals(m, item.media.meta)
            assertEquals("caption", item.media.caption)
            assertArrayEquals(contentBytes, item.media.file.decrypt(upload.bytes))
            assertNull(read(event, 31_000L))
            assertNull(parseTimedMedia(event, 1000, "another.invalid", 1000))
            event.getJSONObject(EXPIRY_FIELD).put("version", 2)
            assertNull(read(event))
        }
        val photo = outgoing()
        photo.getJSONObject(EXPIRY_FIELD).put("version", 3)
        assertNull(read(photo))
        val document = outgoing(meta("text/plain"))
        document.getJSONObject(EXPIRY_FIELD).getJSONObject("media").put(VIEW_ONCE_FIELD, JSONObject())
        assertNull(read(document))
    }

    @Test fun preservingAllTextPagesStillBoundsDisplayAndOmitsFormatControls() {
        val contents = "x".repeat(4095) + "🌍" + "ä".repeat(3000) + "\n" +
            "café,α\r\n".repeat(550) + "A\u2028B\u2029".repeat(512) + "Last\tcolumn"
        val bytes = contents.encodeToByteArray()
        val m = meta("text/csv").copy(size = bytes.size.toLong())
        val indexed = requireNotNull(PrivateTextDocument.inspect(m, bytes))
        assertTrue(indexed.pages > 5)
        val pages = (0 until indexed.pages).map { indexed.page(bytes, it) }
        assertTrue(pages.all { it.encodeToByteArray().size <= 4096 && !it.endsWith('\r') })
        assertEquals(contents, pages.joinToString(""))
        assertTrue(runCatching { indexed.page(bytes, indexed.pages) }.isFailure)
        bytes.fill(0)
        assertEquals("", indexed.page(bytes, 0))
        val controls = "Private\u202e notes".encodeToByteArray()
        val safe = requireNotNull(PrivateTextDocument.inspect(m.copy(size = controls.size.toLong()), controls))
        assertEquals("Private notes", safe.page(controls, 0))
    }

    @Test fun rejectsUnpreviewableDocumentsIncludingInvalidBytesBeyondFirstPage() {
        val text = meta("text/plain")
        val prefix = ByteArray(10_000) { 'a'.code.toByte() }
        for (tail in listOf(byteArrayOf(0), byteArrayOf(7), byteArrayOf(-1), byteArrayOf(0xc2.toByte()),
            byteArrayOf(0xc0.toByte(), 0x80.toByte()), byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()))) {
            val bytes = prefix + tail
            assertNull(PrivateTextDocument.inspect(text.copy(size = bytes.size.toLong()), bytes))
        }
        assertNull(PrivateTextDocument.inspect(text, prefix))
        assertNull(PrivateTextDocument.inspect(text.copy(size = 0), byteArrayOf()))
        assertNull(PrivateTextDocument.inspect(text, ByteArray(contentBytes.size) { 32 }))
        for (unsupported in listOf(meta("application/octet-stream"), meta("application/pdf"), meta("text/html"),
            meta("image/svg+xml"), text.copy(viewOnce = true), text.copy(durationMillis = 42L),
            text.copy(size = MAX_ATTACHMENT_BYTES.toLong() + 1))) {
            assertFalse(unsupported.supportsMediaTimer())
            assertNull(PrivateTextDocument.inspect(unsupported, contentBytes))
            assertTrue(runCatching { outgoing(unsupported) }.isFailure)
        }
    }

    @Test fun timedFilesNeverLeaveThePreviewThroughOrdinaryActions() {
        val doc = MessengerMessage("\$file", "@contact:test.invalid", "temporary", 1000, true, MessengerDelivery.Sent,
            meta("text/plain"), expiresAt = 31_000L)
        assertFalse(doc.canForward() || doc.canPinMessage() || doc.canExportAttachment() || doc.eligibleForHistory())
        assertFalse(doc.canShowDeviceDelivery())
        assertFalse(replySummary(doc).contains("sample"))
        assertTrue(searchChatMessages(listOf(doc), "", ChatSearchFilter.Files).isEmpty())
        assertTrue(searchChatMessages(listOf(doc), "sample").isEmpty())
        val ordinary = doc.copy(expiresAt = null)
        assertTrue(ordinary.canExportAttachment() && ordinary.canForward() && ordinary.eligibleForHistory())
    }

    @Test fun rejectsBadTimersMixedControlsAndUntrustedFormats() {
        fun edit(block: JSONObject.() -> Unit) = outgoing().apply { getJSONObject(EXPIRY_FIELD).block() }
        for (bad in listOf(0, -1, 999, 1001, 2_419_201_000L, "1000", 1000.0, true, JSONObject.NULL)) {
            assertNull(read(edit { put("duration_ms", bad) }))
        }
        for (bad in listOf(outgoing().put("body", "text"), outgoing().put("msgtype", "m.image"),
            outgoing().put("m.relates_to", JSONObject()), outgoing().put("file", file()),
            outgoing().put(FORWARDED_FIELD, true), outgoing().put(VIEW_ONCE_FIELD, JSONObject()),
            edit { put("text", "bad") }, edit { put("version", 1) }, edit { put("version", "2") },
            edit { getJSONObject("media").put("url", "https://test.invalid") },
            edit { getJSONObject("media").getJSONObject("info").put("size", MAX_ATTACHMENT_BYTES + 1) },
            edit { getJSONObject("media").getJSONObject("file").put("url", "mxc://other.invalid/bad") },
            edit { put("media", mediaContent(meta("application/pdf"), "", file())) })) assertNull(read(bad))
    }

    @Test fun neverExportsOrIndexesTimedAttachmentsEvenBeforeExpiry() {
        val m = MessengerMessage("\$test", "@contact:test.invalid", "caption", 1000L, false,
            MessengerDelivery.Received, meta(), expiresAt = 31_000L)
        assertTrue(m.liveAttachment(30_999L))
        assertFalse(m.liveAttachment(31_000L))
        assertFalse(m.canExportAttachment())
        assertFalse(m.canForward())
        assertFalse(m.canPinMessage())
        assertFalse(m.eligibleForHistory())
        assertFalse(m.canShowDeviceDelivery())
        assertTrue(searchChatMessages(listOf(m), "caption").isEmpty())
        assertTrue(searchChatMessages(listOf(m), "", ChatSearchFilter.Media).isEmpty())
        assertFalse(replySummary(m).contains("sample"))
        val ordinary = m.copy(expiresAt = null)
        assertTrue(ordinary.canExportAttachment())
        assertTrue(ordinary.eligibleForHistory())
        assertTrue(ordinary.canForward())
        assertTrue(ordinary.liveAttachment(Long.MAX_VALUE))
        assertFalse(ordinary.copy(attachment = meta().copy(viewOnce = true)).canExportAttachment())
        assertFalse(ordinary.copy(attachment = null).canExportAttachment())
    }

    @Test fun forbidsUnpreviewableFilesViewOnceAndOversizedCaptions() {
        assertTrue(runCatching { outgoing(meta("application/pdf")) }.isFailure)
        assertTrue(runCatching { outgoing(meta().copy(viewOnce = true)) }.isFailure)
        assertTrue(runCatching { outgoing(text = "x".repeat(1025)) }.isFailure)
        assertNotNull(read(outgoing(text = "x".repeat(1024))))
        assertTrue(runCatching { timedMediaContent(meta(), "", file(), duration, "elsewhere.invalid") }.isFailure)
    }

    @Test fun customAndMaximumIntervalsKeepIndependentDeadlines() {
        for (millis in listOf(1000L, 83_000L, 2_419_200_000L)) {
            val expiry = requireNotNull(ChatExpiry.fromMillis(millis))
            val event = timedMediaContent(meta(), "", file(), expiry, server)
            assertEquals(1000L + millis, requireNotNull(read(event, 1000L)).expiresAt)
            assertNull(read(event, 1000L + millis))
        }
    }
}
