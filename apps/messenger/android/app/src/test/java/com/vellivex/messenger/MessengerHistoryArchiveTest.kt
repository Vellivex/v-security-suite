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
}
