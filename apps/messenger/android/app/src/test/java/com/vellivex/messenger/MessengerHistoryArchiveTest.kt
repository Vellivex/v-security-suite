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
}
