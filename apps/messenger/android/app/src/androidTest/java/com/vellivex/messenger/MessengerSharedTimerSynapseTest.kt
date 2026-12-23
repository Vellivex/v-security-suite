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
            // An untimed selection from another client cannot override the room.
            val picture = "synthetic photo".encodeToByteArray()
            assertFalse(writer.sendAttachment(room, "payload.bin", "application/octet-stream", picture))
            assertFalse(writer.sendAttachment(room, "photo.png", "image/png", picture, viewOnce = true))
            assertTrue(writer.sendAttachment(room, "photo.png", "image/png", picture, caption = "Shared media"))
            val copies = listOf(owner, writer).map { client ->
                withTimeout(20_000) {
                    client.state.first { it.messages.any { m -> m.text == "Shared media" } }
                        .messages.single { it.text == "Shared media" }
                }
            }
            assertTrue(copies.last().own)
            assertFalse(copies.first().own)
            assertEquals(copies.first().id, copies.last().id)
            assertEquals(copies.first().expiresAt, copies.last().expiresAt)
            for (item in copies) {
                assertEquals(item.timestampMillis + duration.millis, item.expiresAt)
                assertFalse(item.canForward() || item.canExportAttachment() || item.eligibleForHistory())
            }
            val sharedFileId = copies.first().id
            assertTrue(owner.setSharedTimer(creator, room, ChatTimerChoice(null)))
            val retained = checkNotNull(owner.safetyPolicy(creator))
            assertEquals(target.expiresAt, retained.sharedDeadline(room, target.timestampMillis))
            assertEquals(reply.expiresAt, retained.sharedDeadline(room, reply.timestampMillis))
            assertEquals(copies.first().expiresAt, retained.sharedDeadline(room, copies.first().timestampMillis))
            withTimeout(35_000) {
                for (client in listOf(owner, writer)) {
                    client.state.first { it.messages.none { m -> m.id == target.id || m.id == reply.id || m.id == sharedFileId } }
                    assertNull(client.readAttachment(room, sharedFileId))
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
            assertTrue(owner.state.value.messages.none { it.id == sharedFileId })
            assertNull(owner.readAttachment(room, sharedFileId))
            assertTrue(owner.state.value.messages.none { it.id == timed.id })
            assertTrue(owner.state.value.messages.none { it.id == file.id })
            assertNull(owner.readAttachment(room, file.id))
            assertNull(owner.readAttachment(room, timed.id))

            if (android.os.Build.VERSION.SDK_INT >= 30) timedPdfRoundTrip(writer, owner, room)

            val hour = ChatTimerChoice(ChatExpiry.Hour)
            val off = ChatTimerChoice(null)
            assertFalse(writer.setDefaultTextTimer(member, hour)) // Settings require leaving this conversation.
            writer.closeRoom()
            assertFalse(writer.setDefaultTextTimer(creator, hour))
            assertTrue(writer.setDefaultTextTimer(member, hour))
            assertTrue(writer.openRoom(room))
            val audience = requireNotNull(writer.state.value.selectedRoom)
            val stale = PersonalTextTimers(off, null).review(null, null)
            assertFalse(writer.sendReviewedText(member, audience, "Unconfirmed text", null, null, stale))
            assertTrue(writer.sendMessage("Inherit personal timer"))
            suspend fun delivered(text: String) = withTimeout(20_000) {
                owner.state.first { it.messages.any { m -> m.text == text } }.messages.single { it.text == text }
            }
            val inherited = delivered("Inherit personal timer")
            assertEquals(inherited.timestampMillis + ChatExpiry.Hour.millis, inherited.expiresAt)
            assertFalse(inherited.eligibleForHistory())
            val once = requireNotNull(writer.personalTextTimers(member, room)).review(off, null)
            assertTrue(writer.sendReviewedText(member, audience, "Only this text", null, null, once))
            assertNull(delivered("Only this text").expiresAt)
            assertTrue(writer.setTextTimer(member, room, off))
            assertTrue(writer.sendMessage("Chat opt out"))
            val permanent = delivered("Chat opt out")
            assertNull(permanent.expiresAt)
            assertTrue(writer.setTextTimer(member, room, null))
            assertTrue(writer.sendReply(room, permanent.id, "Inherit on replies"))
            val inheritedReply = delivered("Inherit on replies")
            assertEquals(inheritedReply.timestampMillis + ChatExpiry.Hour.millis, inheritedReply.expiresAt)
            assertTrue(owner.state.value.messages.none { it.text == "Unconfirmed text" })
        } finally {
            owner.close()
            writer.close()
            MessengerAlertPreferences(context, writerKey).clearForSignOut()
            MessengerSessionStore(context, ownerKey).clear()
            MessengerSessionStore(context, writerKey).clear()
        }
    }

    // Exercise the repository as well as the standalone PDF renderer. A v4 file
    // must open on both phones, then stay inaccessible after the chat reloads.
    private suspend fun timedPdfRoundTrip(sender: MatrixRepository, reader: MatrixRepository, room: String) {
        val output = java.io.ByteArrayOutputStream()
        val pdf = android.graphics.pdf.PdfDocument()
        try {
            val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(140, 180, 1).create())
            page.canvas.drawColor(android.graphics.Color.BLUE)
            pdf.finishPage(page)
            pdf.writeTo(output)
        } finally { pdf.close() }
        val bytes = output.toByteArray()
        val timer = checkNotNull(ChatExpiry.fromMillis(25_000L))
        val caption = "Synthetic timed PDF"
        try {
            val invalid = ByteArray(bytes.size)
            "%PDF-1.5".encodeToByteArray().copyInto(invalid)
            assertFalse(sender.sendAttachment(room, "unreadable.pdf", "application/pdf", invalid, mediaExpiry = timer))
            assertTrue(sender.sendAttachment(room, "page.pdf", "application/pdf", bytes, caption = caption, mediaExpiry = timer))
            val clients = listOf(sender, reader)
            val copies = clients.map { client ->
                withTimeout(20_000) {
                    client.state.first { it.messages.any { row -> row.text == caption } }
                        .messages.single { it.text == caption }
                }
            }
            assertTrue(copies.first().own)
            assertFalse(copies.last().own)
            assertEquals(copies.first().id, copies.last().id)
            assertEquals(copies.first().expiresAt, copies.last().expiresAt)
            for ((client, row) in clients.zip(copies)) {
                assertTrue(requireNotNull(row.attachment).isPrivatePdf())
                assertEquals(row.timestampMillis + timer.millis, row.expiresAt)
                assertFalse(row.canExportAttachment() || row.canForward() || row.canPinMessage() || row.eligibleForHistory())
                val received = checkNotNull(client.readAttachment(room, row.id))
                try { assertArrayEquals(bytes, received) } finally { received.fill(0) }
            }
            val id = copies.first().id
            withTimeout(35_000) {
                for (client in clients) client.state.first { it.messages.none { m -> m.id == id } }
            }
            for (client in clients) assertNull(client.readAttachment(room, id))
            reader.closeRoom()
            assertTrue(reader.openRoom(room))
            assertNull(reader.readAttachment(room, id))
        } finally { bytes.fill(0) }
    }

    @Test fun reconnectCatchesMissedTimerChangesWithoutOpeningTheChat() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().take(12)
        val creatorKey = "timercreator-$suffix"
        val readerKey = "timerreader-$suffix"
        val owner = MatrixRepository(context, creatorKey)
        var reader = MatrixRepository(context, readerKey)
        try {
            for ((client, key) in listOf(owner to creatorKey, reader to readerKey)) {
                fixture.signIn(client, "$key@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
            }
            val id = directRoom(owner, reader)
            verifyPair(owner, reader, id)
            val creator = requireNotNull(owner.state.value.userId)
            val member = requireNotNull(reader.state.value.userId)
            reader.close()
            val enabled = ChatTimerChoice(ChatExpiry.Hour)
            assertTrue(owner.setSharedTimer(creator, id, enabled))
            val first = checkNotNull(owner.safetyPolicy(creator)?.sharedTimers?.get(id))
            delay(10_500L)
            assertTrue(owner.setSharedTimer(creator, id, ChatTimerChoice(ChatExpiry.Day)))
            val second = checkNotNull(owner.safetyPolicy(creator)?.sharedTimers?.get(id))
            delay(10_500L)
            assertTrue(owner.setSharedTimer(creator, id, ChatTimerChoice(null)))
            val last = checkNotNull(owner.safetyPolicy(creator)?.sharedTimers?.get(id))
            assertTrue(first.sentAt < second.sentAt && second.sentAt < last.sentAt)
            reader = MatrixRepository(context, readerKey)
            assertTrue(reader.restore())
            withTimeout(60_000L) {
                while (reader.safetyPolicy(member)?.sharedTimers?.get(id) != last) delay(250L)
            }
            assertNull(reader.state.value.selectedRoomId)
            val recovered = checkNotNull(reader.safetyPolicy(member))
            assertEquals(first.sentAt + ChatExpiry.Hour.millis, recovered.sharedDeadline(id, first.sentAt))
            assertEquals(second.sentAt + ChatExpiry.Day.millis, recovered.sharedDeadline(id, second.sentAt))
            assertNull(recovered.sharedDeadline(id, last.sentAt))
            assertEquals(owner.safetyPolicy(creator)?.sharedPeriods?.get(id), recovered.sharedPeriods[id])
        } finally {
            owner.close()
            reader.close()
            MessengerSessionStore(context, creatorKey).clear()
            MessengerSessionStore(context, readerKey).clear()
        }
    }
}
