package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerSharedTimerSynapseTest {
    @Test fun creatorControlsBothDirectionsAndDisablingDoesNotRestoreTimedTexts() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().take(12)
        val ownerKey = "creator-$suffix"
        val writerKey = "writer-$suffix"
        val owner = MatrixRepository(context, ownerKey)
        val writer = MatrixRepository(context, writerKey)
        try {
            for ((client, key) in listOf(owner to ownerKey, writer to writerKey)) {
                fixture.signIn(client, "$key@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
            }
            val room = directRoom(owner, writer)
            verifyPair(owner, writer, room)
            val creator = requireNotNull(owner.state.value.userId)
            val member = requireNotNull(writer.state.value.userId)
            val duration = requireNotNull(ChatExpiry.fromMillis(20_000L))
            assertFalse(writer.setSharedTimer(member, room, ChatTimerChoice(duration)))
            assertTrue(owner.setSharedTimer(creator, room, ChatTimerChoice(duration)))
            withTimeout(40_000) {
                do {
                    writer.refreshSharedTimer(member, room)
                    delay(250)
                } while (writer.state.value.selectedRoom?.sharedTextMillis != duration.millis)
            }
            assertTrue(writer.sendMessage("Temporary reply target"))
            val target = withTimeout(20_000) {
                owner.state.first { it.messages.any { m -> m.text == "Temporary reply target" } }
                    .messages.single { it.text == "Temporary reply target" }
            }
            assertEquals(target.timestampMillis + duration.millis, target.expiresAt)
            assertFalse(target.eligibleForHistory())
            assertTrue(owner.sendReply(room, target.id, "Timed reply"))
            val reply = withTimeout(20_000) {
                writer.state.first { it.messages.any { m -> m.text == "Timed reply" } }
                    .messages.single { it.text == "Timed reply" }
            }
            assertEquals(reply.timestampMillis + duration.millis, reply.expiresAt)
            assertTrue(owner.setSharedTimer(creator, room, ChatTimerChoice(null)))
            withTimeout(35_000) {
                for (client in listOf(owner, writer)) {
                    client.state.first { it.messages.none { m -> m.id == target.id || m.id == reply.id } }
                }
            }
            // A per-upload timer must work independently of the shared text timer.
            val sample = "synthetic media".encodeToByteArray()
            val mediaTimer = requireNotNull(ChatExpiry.fromMillis(12_000L))
            assertFalse(writer.sendAttachment(room, "note.pdf", "application/pdf", sample, mediaExpiry = mediaTimer))
            assertFalse(writer.sendAttachment(room, "bad.txt", "text/plain", sample + byteArrayOf(0), mediaExpiry = mediaTimer))
            assertFalse(writer.sendAttachment(room, "once.png", "image/png", sample, viewOnce = true, mediaExpiry = mediaTimer))
            assertTrue(writer.sendAttachment(room, "note.png", "image/png", sample, caption = "Private sample",
                mediaExpiry = mediaTimer))
            val timed = withTimeout(20_000) {
                owner.state.first { it.messages.any { row -> row.text == "Private sample" } }
                    .messages.single { it.text == "Private sample" }
            }
            assertEquals(timed.timestampMillis + mediaTimer.millis, timed.expiresAt)
            assertFalse(timed.canExportAttachment() || timed.canForward() || timed.eligibleForHistory())
            val received = requireNotNull(owner.readAttachment(room, timed.id))
            try { assertArrayEquals(sample, received) } finally { received.fill(0) }
            val text = ("Item\tQuantity\n".repeat(750) + "Complete").encodeToByteArray()
            assertTrue(writer.sendAttachment(room, "list.tsv", "text/tab-separated-values", text,
                caption = "Private document", mediaExpiry = mediaTimer))
            val file = withTimeout(20_000) {
                owner.state.first { it.messages.any { row -> row.text == "Private document" } }
                    .messages.single { it.text == "Private document" }
            }
            assertEquals(file.timestampMillis + mediaTimer.millis, file.expiresAt)
            assertFalse(file.canExportAttachment() || file.canForward() || file.eligibleForHistory())
            val opened = requireNotNull(owner.readAttachment(room, file.id))
            try {
                assertArrayEquals(text, opened)
                val doc = requireNotNull(PrivateTextDocument.inspect(requireNotNull(file.attachment), opened))
                assertTrue(doc.page(opened, doc.pages - 1).endsWith("Complete"))
            } finally { opened.fill(0) }
            withTimeout(20_000) {
                for (client in listOf(owner, writer)) client.state.first { it.messages.none { m -> m.id == file.id } }
                for (client in listOf(owner, writer)) client.state.first { it.messages.none { m -> m.id == timed.id } }
            }
            assertNull(owner.readAttachment(room, file.id))
            assertNull(owner.readAttachment(room, timed.id))
            owner.closeRoom()
            assertTrue(owner.openRoom(room))
            assertTrue(writer.sendMessage("Persistent message"))
            withTimeout(30_000) {
                owner.state.first { it.messages.any { m -> m.text == "Persistent message" && m.expiresAt == null } }
            }
            assertTrue(owner.state.value.messages.none { it.id == timed.id })
            assertTrue(owner.state.value.messages.none { it.id == file.id })
            assertNull(owner.readAttachment(room, file.id))
            assertNull(owner.readAttachment(room, timed.id))
        } finally {
            owner.close()
            writer.close()
            MessengerSessionStore(context, ownerKey).clear()
            MessengerSessionStore(context, writerKey).clear()
        }
    }
}
