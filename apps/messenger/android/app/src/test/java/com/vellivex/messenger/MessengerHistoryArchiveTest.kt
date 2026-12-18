package com.vellivex.messenger

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessengerHistoryArchiveTest {
    @get:Rule val folder = TemporaryFolder()
    private val owner = "@me:chat.example"
    private val peer = "@peer:chat.example"
    private val code = newHistoryCode()
    private val room = "!chat:chat.example"
    private val body = "Private test 🌳 1347528"
    private val payload = ByteArray(2_750_003) { (it and 255).toByte() }
    private val sample = HistoryLine(room, "Test", "\$sample", peer, 1024L, body)
    private val media = HistoryLine(room, "Test", "\$file", owner, 1025L, "Photo",
        MessengerAttachment(MessengerAttachmentKind.Image, "test.png", "image/png", payload.size.toLong()))

    private fun fixture(): File = folder.newFile().apply {
        HistoryWriter(outputStream(), owner, code).use {
            it.append(sample, null)
            it.append(media, payload)
            it.finish(2)
        }
    }

    @Test fun multiSegmentRoundTripAndRandomAccess() {
        val file = fixture()
        val encrypted = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(encrypted.contains(owner))
        assertFalse(encrypted.contains("Private test"))
        val index = readHistoryIndex(file, owner, code.chunked(8).joinToString("-"))
        assertEquals(listOf(body, "Photo"), index.rows.map { it.body })
        assertEquals(2, index.counts.messages)
        assertEquals(1, index.counts.attachments)
        assertEquals(2, index.counts.unavailable)
        assertArrayEquals(payload, readHistoryAttachment(file, owner, code, index.rows.last()))
    }

    @Test fun accountBindingWrongKeyAndTamperingFailClosed() {
        val file = fixture()
        val bytes = file.readBytes()
        assertThrows(Exception::class.java) { readHistoryIndex(file, "@other:chat.example", code) }
        assertThrows(Exception::class.java) { readHistoryIndex(file, owner, newHistoryCode()) }
        assertThrows(Exception::class.java) { readHistoryIndex(file, owner, "123456") }
        for (offset in listOf(1, bytes.size / 2, bytes.lastIndex)) {
            val corrupt = bytes.clone()
            corrupt[offset] = (corrupt[offset].toInt() xor 7).toByte()
            file.writeBytes(corrupt)
            assertThrows(Exception::class.java) { readHistoryIndex(file, owner, code) }
        }
        file.writeBytes(bytes.copyOf(bytes.size - 17))
        assertThrows(Exception::class.java) { readHistoryIndex(file, owner, code) }
        file.writeBytes(bytes + 1.toByte())
        assertThrows(Exception::class.java) { readHistoryIndex(file, owner, code) }
    }

    @Test fun partialButCryptographicallyValidExportsCannotRestore() {
        val file = folder.newFile()
        HistoryWriter(file.outputStream(), owner, code).use { it.append(sample, null) }
        assertThrows(Exception::class.java) { readHistoryIndex(file, owner, code) }
        HistoryWriter(file.outputStream(), owner, code).use {
            it.append(sample, null)
            it.append(sample, null)
            it.finish(0)
        }
        assertThrows(Exception::class.java) { readHistoryIndex(file, owner, code) }
    }

    @Test fun noViewOnceCallsTimersPendingOrUnverifiedRooms() {
        val chat = MessengerRoom(room, "Test", peer, MessengerMembership.Joined, true, true)
        assertTrue(chat.canArchiveHistory())
        assertFalse(chat.copy(encrypted = false).canArchiveHistory())
        assertFalse(chat.copy(isGroup = true, canReadHistory = false).canArchiveHistory())
        assertFalse(chat.copy(peerVerified = false).canArchiveHistory())
        assertFalse(chat.copy(membership = MessengerMembership.Invited).canArchiveHistory())
        val ordinary = MessengerMessage("\$1", peer, body, 7, false, MessengerDelivery.Received)
        assertTrue(ordinary.eligibleForHistory())
        assertFalse(ordinary.copy(delivery = MessengerDelivery.Failed).eligibleForHistory())
        assertFalse(ordinary.copy(delivery = MessengerDelivery.Queued).eligibleForHistory())
        assertFalse(ordinary.copy(expiresAt = Long.MAX_VALUE).eligibleForHistory())
        assertFalse(ordinary.copy(callRecord = true).eligibleForHistory())
        assertFalse(ordinary.copy(attachment = media.attachment!!.copy(viewOnce = true)).eligibleForHistory())
    }

    private fun history(pass: String, vararg lines: HistoryLine) = folder.newFile().apply {
        HistoryWriter(outputStream(), owner, pass).use { writer ->
            for (line in lines) writer.append(line, if (line.attachment == null) null else payload)
            writer.finish(0)
        }
    }

    @Test fun combineAuthenticatesBothArchivesPreservesCodeAndDistinctRoomIds() {
        val first = fixture()
        val secondCode = newHistoryCode()
        val duplicate = HistoryLine(room, "Renamed", sample.id, sample.sender, sample.time, "Older text")
        val secondAttachment = HistoryLine("!elsewhere:chat.example", "Test", media.id, owner, 1026L,
            "Second", media.attachment)
        val second = history(secondCode, duplicate, secondAttachment)
        val firstBytes = first.readBytes()
        val secondBytes = second.readBytes()
        val combined = folder.newFile()
        val index = stageCombinedHistory(first, second, combined, owner, code, secondCode, { true }) {}
        assertEquals(listOf(body, "Photo", "Second"), index.rows.map { it.body })
        assertEquals(2, index.counts.attachments)
        assertEquals(2, index.counts.unavailable)
        assertEquals(first.parentFile?.name, index.storeId)
        assertArrayEquals(firstBytes, first.readBytes())
        assertArrayEquals(secondBytes, second.readBytes())
        assertThrows(Exception::class.java) { readHistoryIndex(combined, owner, secondCode) }
        val decoded = readHistoryIndex(combined, owner, code)
        for (row in decoded.rows.filter { it.attachment != null }) {
            assertArrayEquals(payload, readHistoryAttachment(combined, owner, code, row))
        }
        assertThrows(HistoryAlreadyCombined::class.java) {
            stageCombinedHistory(combined, second, folder.newFile(), owner, code, secondCode, { true }) {}
        }
    }

    @Test fun combineRejectsStaleCodesCorruptionHiddenRowsAndChangedSenderWithoutDataLoss() {
        val first = history(code, sample)
        val firstBytes = first.readBytes()
        val secondCode = newHistoryCode()
        val fresh = HistoryLine(room, "Test", "\$added", peer, 2000, "Later")
        val second = history(secondCode, fresh)
        fun merge(local: String = code, other: String = secondCode, allow: (HistoryLine) -> Boolean = { true }) =
            stageCombinedHistory(first, second, folder.newFile(), owner, local, other, allow) {}
        assertThrows(Exception::class.java) { merge(local = newHistoryCode()) }
        assertThrows(Exception::class.java) { merge(other = newHistoryCode()) }
        assertThrows(Exception::class.java) { merge { it.id != sample.id } }
        assertThrows(Exception::class.java) { merge { it.id != fresh.id } }
        var checks = 0
        assertThrows(IllegalStateException::class.java) { merge { ++checks < 4 } }
        val conflict = history(secondCode, HistoryLine(room, "Name", sample.id, owner, sample.time, "Changed owner"), fresh)
        assertThrows(IllegalStateException::class.java) {
            stageCombinedHistory(first, conflict, folder.newFile(), owner, code, secondCode, { true }) {}
        }
        second.writeBytes(second.readBytes().dropLast(8).toByteArray())
        assertThrows(Exception::class.java) { merge() }
        assertArrayEquals(firstBytes, first.readBytes())
        assertEquals(body, readHistoryIndex(first, owner, code).rows.single().body)
    }

    @Test fun attachmentFromReplacedFileNeedsItsOwnAuthenticatedIndexEvenWhenTheKeyIsReused() {
        val original = history(code, media)
        val row = readHistoryIndex(original, owner, code).rows.single()
        val changed = payload.copyOf().apply { this[lastIndex] = 90 }
        HistoryWriter(original.outputStream(), owner, code).use { writer ->
            writer.append(media, changed)
            writer.finish(0)
        }
        val updated = readHistoryIndex(original, owner, code).rows.single()
        assertEquals(row.offset, updated.offset)
        assertThrows(IllegalStateException::class.java) { readHistoryAttachment(original, owner, code, row) }
        assertArrayEquals(changed, readHistoryAttachment(original, owner, code, updated))
    }

    @Test fun exportWithRestoredRekeysFilesAndUsesLiveEditsWithoutRevivingFilteredEvents() {
        val redacted = HistoryLine(room, "Test", "\$removed", peer, 1010L, "Withdrawn")
        val older = HistoryLine(room, "Test", "\$older", peer, 1020L, "Older")
        val other = HistoryLine("!else:chat.example", "Else", sample.id, peer, 1023L, "Elsewhere")
        val local = history(code, sample, media, redacted, older, other)
        val before = local.readBytes()
        val fresh = newHistoryCode()
        val portable = folder.newFile()
        val restored = RestoredHistoryExport(local, owner, code.chunked(8).joinToString("-"), fresh) {}
        val observe = checkNotNull(restored.observer(room))
        observe(sample.id)
        observe(redacted.id)
        assertNull(restored.observer("!unrelated"))
        HistoryWriter(portable.outputStream(), owner, fresh).use { writer ->
            writer.append(HistoryLine(room, "Test", sample.id, peer, sample.time, "Edited"), null)
            writer.append(HistoryLine(room, "Test", "\$new", peer, 1100L, "New"), null)
            restored.appendTo(writer) { true }
            writer.finish(0)
        }
        val recovered = readHistoryIndex(portable, owner, fresh)
        assertEquals(listOf("Edited", "New", "Photo", "Older", "Elsewhere"), recovered.rows.map { it.body })
        assertEquals(3, restored.included)
        assertEquals(0, restored.excluded)
        assertArrayEquals(payload, readHistoryAttachment(portable, owner, fresh, recovered.rows.single { it.attachment != null }))
        assertThrows(Exception::class.java) { readHistoryIndex(portable, owner, code) }
        assertThrows(Exception::class.java) { readHistoryIndex(portable, peer, fresh) }
        assertArrayEquals(before, local.readBytes())
    }

    @Test fun restoredExportRequiresCurrentSenderAccessAndRespectsHideClearAndTimerChoices() {
        val hidden = HistoryLine(room, "Test", "\$hidden", peer, 1010L, "Hidden")
        val cleared = HistoryLine(room, "Test", "\$cleared", peer, 1000L, "Cleared")
        val stranger = HistoryLine(room, "Test", "\$stranger", "@other:chat.example", 1040L, "Unknown")
        val local = history(code, hidden, cleared, stranger, sample, media)
        val privacy = MessengerSafetyPolicy().hide(room, hidden.id).clear(room, cleared.time)
            .copy(incomingTimers = IncomingTimers().change(room, ChatExpiry.Day, sample.time))
        val verified = checkNotNull(RestoredRoomAccess.verified(owner,
            MessengerRoom(room, "Test", peer, MessengerMembership.Joined, true, true), privacy))
        val fresh = newHistoryCode()
        val restored = RestoredHistoryExport(local, owner, code, fresh) {}
        val portable = folder.newFile()
        HistoryWriter(portable.outputStream(), owner, fresh).use {
            restored.appendTo(it, verified::allows)
            it.finish(0)
        }
        assertEquals(4, restored.excluded)
        assertEquals(1, restored.included)
        assertEquals(media.id, readHistoryIndex(portable, owner, fresh).rows.single().id)
    }

    @Test fun restoredExportRejectsMissingProofReusedCodesChangedInputsAndPartialOutput() {
        val local = history(code, media)
        val fresh = newHistoryCode()
        assertThrows(Exception::class.java) { RestoredHistoryExport(local, owner, fresh, code) {} }
        assertThrows(Exception::class.java) { RestoredHistoryExport(local, peer, code, fresh) {} }
        assertThrows(IllegalArgumentException::class.java) {
            RestoredHistoryExport(local, owner, code.uppercase().chunked(8).joinToString("-"), code) {}
        }
        val restored = RestoredHistoryExport(local, owner, code, fresh) {}
        val portable = folder.newFile()
        var permission = true
        assertThrows(IllegalStateException::class.java) {
            HistoryWriter(portable.outputStream(), owner, fresh).use {
                restored.appendTo(it) { permission.also { permission = false } }
            }
        }
        assertThrows(Exception::class.java) { readHistoryIndex(portable, owner, fresh) }
        val switched = payload.clone().apply { this[lastIndex] = (last() + 1).toByte() }
        HistoryWriter(local.outputStream(), owner, code).use { it.append(media, switched); it.finish(0) }
        assertThrows(IllegalStateException::class.java) {
            HistoryWriter(portable.outputStream(), owner, fresh).use { restored.appendTo(it) { true } }
        }
        assertThrows(Exception::class.java) { readHistoryIndex(portable, owner, fresh) }
    }

    @Test fun unavailableFilesRequireTheSameEventAndMetadataAndNeverSurviveALaterRedaction() {
        val local = history(code, media)
        val fresh = newHistoryCode()
        val restored = RestoredHistoryExport(local, owner, code, fresh) {}
        val observe = checkNotNull(restored.observer(room))
        observe(media.id)
        fun candidate(sender: String = owner, time: Long = media.time, body: String = media.body,
            file: MessengerAttachment? = media.attachment) = HistoryLine(room, "Now", media.id, sender, time, body, file)
        assertFalse(restored.retainUnavailableAttachment(candidate(sender = peer)))
        assertFalse(restored.retainUnavailableAttachment(candidate(time = media.time + 1)))
        assertFalse(restored.retainUnavailableAttachment(candidate(body = "Edited")))
        assertFalse(restored.retainUnavailableAttachment(candidate(file = media.attachment!!.copy(viewOnce = true))))
        assertTrue(restored.retainUnavailableAttachment(candidate()))
        observe(media.id)
        val portable = folder.newFile()
        HistoryWriter(portable.outputStream(), owner, fresh).use {
            it.append(sample, null)
            restored.appendTo(it) { true }
            it.finish(0)
        }
        assertEquals(0, readHistoryIndex(portable, owner, fresh).counts.attachments)
    }
}
