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

    @Test fun newMediaReviewsInheritTheShorterTimerWithoutGuessingMissingSettings() {
        val room = MessengerRoom("!id:test.invalid", "Chat", "@sender:test.invalid",
            MessengerMembership.Joined, true, true)
        val timed = room.copy(sharedTextMillis = ChatExpiry.Day.millis)
        val off = ChatTimerChoice(null)
        assertEquals(off, initialMediaTimer(off, room))
        assertEquals(ChatExpiry.Day, initialMediaTimer(off, timed)?.duration)
        assertEquals(ChatExpiry.Hour, initialMediaTimer(ChatTimerChoice(ChatExpiry.Hour), timed)?.duration)
        assertEquals(ChatExpiry.Day, initialMediaTimer(ChatTimerChoice(ChatExpiry.Week), timed)?.duration)
        assertNull(initialMediaTimer(null, timed))
        assertNull(initialMediaTimer(off, timed.copy(sharedTextMillis = 8L)))
        assertNull(initialMediaTimer(off, timed.copy(sharedTimerUnavailable = true)))
    }

    @Test fun sharedAttachmentLimitNeverGrowsWhileUploadingOrAcrossChoices() {
        val room = "!chat:test.invalid"
        val limits = listOf(null, duration, ChatExpiry.Hour, ChatExpiry.Week)
        for (reviewed in limits) for (initial in limits) for (latest in limits) {
            val before = requireNotNull(SharedMediaLimit.beforeUpload(room, meta(), false, reviewed, initial))
            val after = requireNotNull(before.recheck(room, latest))
            assertEquals(listOfNotNull(reviewed, initial).minByOrNull { it.millis }, before.duration)
            assertEquals(listOfNotNull(reviewed, initial, latest).minByOrNull { it.millis }, after.duration)
            assertNull(before.recheck("!different:test.invalid", latest))
        }
        val a = requireNotNull(SharedMediaLimit.beforeUpload(room, meta(), false, null, duration))
        val b = requireNotNull(SharedMediaLimit.beforeUpload("!other:test.invalid", meta(), false, null, null))
        assertEquals(duration, a.recheck(room, null)?.duration)
        assertNull(requireNotNull(b.recheck("!other:test.invalid", null)).duration)
    }

    @Test fun incompatibleAttachmentsStopBeforeTheKeyCanBeReleased() {
        val room = "!chat:test.invalid"
        val file = meta("application/octet-stream")
        for (m in listOf(file, meta("text/plain"), meta("application/pdf").copy(size = 100))) {
            // All files need local validation before they can become timed.
            val ordinary = requireNotNull(SharedMediaLimit.beforeUpload(room, m, false, null, null))
            assertNotNull(ordinary.recheck(room, null))
            assertNull(ordinary.recheck(room, duration))
        }
        assertNull(SharedMediaLimit.beforeUpload(room, file, false, null, duration))
        assertNull(SharedMediaLimit.beforeUpload(room, file, false, duration, null))
        assertNull(SharedMediaLimit.beforeUpload(room, meta(), true, null, duration))
        assertNull(SharedMediaLimit.beforeUpload(room, meta(), true, duration, null))
        assertNull(SharedMediaLimit.beforeUpload(room, meta("audio/ogg"), true, null, null))
        assertNull(SharedMediaLimit.beforeUpload(room, meta().copy(viewOnce = true), false, null, null))
        val once = requireNotNull(SharedMediaLimit.beforeUpload(room, meta(), true, null, null))
        assertNotNull(once.recheck(room, null))
        assertNull(once.recheck(room, duration))
        val document = requireNotNull(SharedMediaLimit.beforeUpload(room, meta("text/plain"), false, null, ChatExpiry.Day))
        assertEquals(duration, document.recheck(room, duration)?.duration)
    }

    @Test fun copiedGroupMediaHasOneDeadlineEvenAfterReopeningWithChangedRules() {
        val id = "!group:test.invalid"
        val room = MessengerRoom(id, "Group", null, MessengerMembership.Joined, encrypted = true,
            peerVerified = true, isGroup = true, canReadHistory = true, members = List(100) {
                MessengerGroupMember("@m$it:$server", MessengerMembership.Joined, true, "\$join$it")
            })
        val sender = room.members.first().userId
        val checked = requireNotNull(SharedMediaLimit.beforeUpload(id, meta(), false, null, ChatExpiry.Hour))
        val limit = requireNotNull(checked.recheck(id, duration)?.duration)
        val raw = timedMediaContent(meta(), "sample", file(), limit, server).toString()
        val deadline = 31_000L
        for ((index, member) in room.members.withIndex()) {
            val own = member.userId == sender
            val value = requireNotNull(read(JSONObject(raw), at = 1000L + index))
            assertEquals(deadline, value.expiresAt)
            val item = MessengerMessage("\$id", sender, value.media.caption, 1000L, own,
                if (own) MessengerDelivery.Sent else MessengerDelivery.Received,
                value.media.meta, expiresAt = value.expiresAt)
            val longer = IncomingTimers().changeMedia(id, ChatExpiry.Week, 1L).changeMedia(id, null, 2000L)
            assertEquals(deadline, longer.applyDeadline(room, item, 2500L).expiresAt)
            val shorter = IncomingTimers().changeMedia(id, ChatExpiry.fromMillis(2000L), 1L)
            assertEquals(if (own) deadline else 3000L, shorter.applyDeadline(room, item, 2500L).expiresAt)
            assertFalse(item.eligibleForHistory() || item.canForward() || item.canExportAttachment())
        }
        assertNull(read(JSONObject(raw), at = deadline))
        assertNull(read(JSONObject(raw), at = deadline + 1))
    }

    @Test fun extendedTextTypesUseOnlyStrictInertTextPages() {
        for (type in listOf("application/json", "application/yaml", "text/calendar", "text/vcard", "text/vtt",
            "application/x-subrip", "text/x-log")) {
            val doc = meta(type)
            assertNotNull(PrivateTextDocument.inspect(doc, contentBytes))
            assertEquals(doc, requireNotNull(read(outgoing(doc))).media.meta)
            assertNull(read(outgoing(doc), 31_000L))
            assertNull(PrivateTextDocument.inspect(doc, contentBytes.copyOf().apply { this[lastIndex] = 0 }))
        }
    }

    @Test fun pdfNeedsItsOwnVersionAndThePrivateDocumentLimits() {
        val doc = meta("application/pdf").copy(size = 4096)
        assertTrue(doc.supportsMediaTimer())
        assertFalse(doc.isPrivateTextDocument())
        assertFalse(contentBytes.hasPdfHeader())
        assertTrue("%PDF-1.7".encodeToByteArray().hasPdfHeader())
        assertFalse("%PDF-abc".encodeToByteArray().hasPdfHeader())
        val event = outgoing(doc)
        assertEquals(4, event.getJSONObject(EXPIRY_FIELD).getInt("version"))
        assertEquals(doc, requireNotNull(read(event)).media.meta)
        assertNull(read(event, 31_000L))
        event.getJSONObject(EXPIRY_FIELD).put("version", 3)
        assertNull(read(event))
        for (bad in listOf(doc.copy(size = 1), doc.copy(size = 4_194_305), doc.copy(durationMillis = 1),
            doc.copy(viewOnce = true), doc.copy(mimeType = "application/octet-stream")))
            assertFalse(bad.supportsMediaTimer())
        val message = MessengerMessage("\$pdf", "@contact:test.invalid", "caption", 1000, false,
            MessengerDelivery.Received, doc, expiresAt = 31_000L)
        assertFalse(message.canExportAttachment() || message.canForward() || message.eligibleForHistory())
        assertFalse(message.liveAttachment(31_000L))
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

    @Test fun timedPdfAndCaptionNeverReachInboxSearchOrPreviewsOnEitherSide() {
        val me = "@me:test.invalid"
        val contact = "@peer:test.invalid"
        val room = MessengerRoom("!chat:test.invalid", "Contact", contact, MessengerMembership.Joined,
            encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("fixture"))
        val file = meta("application/pdf").copy(size = 4096L, name = "sensitive.pdf")
        val policy = MessengerSafetyPolicy()
        for (own in listOf(false, true)) {
            val event = MessengerMessage("\$pdf", if (own) me else contact, "Private invoice", 1_000L, own,
                if (own) MessengerDelivery.Sent else MessengerDelivery.Received, file, expiresAt = 2_000L)
            assertNull(inboxProjection(me, room, event, policy, preview = false, now = 1_500L))
            val preview = requireNotNull(inboxProjection(me, room, event, policy, preview = true, now = 1_500L))
            assertEquals("", preview.text)
            assertEquals("", preview.attachment?.name)
            assertEquals("", preview.attachment?.mimeType)
            assertEquals(0L, preview.attachment?.size)
            assertNull(inboxProjection(me, room, event, policy, preview = true, now = 2_000L))
            assertTrue(searchChatMessages(listOf(event), "", ChatSearchFilter.Files).isEmpty())
            assertFalse(event.canShowDeviceDelivery() || event.canExportAttachment() || event.canForward() || event.eligibleForHistory())
            assertFalse(replySummary(event).contains(file.name))
            assertFalse(replySummary(event).contains(event.text))
        }
    }

    @Test fun forwardedPermanentMediaBecomesARestrictedCopyAtTheDestination() {
        for (item in listOf(meta(), meta("audio/ogg"), meta("text/plain"), meta("application/pdf").copy(size = 4096L))) {
            val encoded = timedMediaContent(item, "private caption", file(), duration, server, forwarded = true)
            assertFalse(encoded.has("file") || encoded.has(FORWARDED_FIELD))
            assertFalse(isOrdinaryDeliveryText(encoded) || isOrdinaryDeliveryMedia(encoded, server))
            val decoded = checkNotNull(read(JSONObject(encoded.toString())))
            assertTrue(decoded.forwarded)
            assertEquals(item, decoded.media.meta)
            assertEquals("private caption", decoded.media.caption)
            assertEquals(31_000L, decoded.expiresAt)
            assertNull(read(encoded, 31_000L))
            for (value in listOf(false, "true", 1, JSONObject.NULL)) {
                val invalid = JSONObject(encoded.toString())
                invalid.getJSONObject(EXPIRY_FIELD).put(FORWARDED_FIELD, value)
                assertNull(read(invalid))
            }
        }
        assertFalse(checkNotNull(read(outgoing())).forwarded)
    }
}
