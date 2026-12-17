package com.vellivex.messenger

import android.net.Uri
import android.os.SystemClock
import java.io.File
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

/** Requires the local synthetic homeserver and mailbox. No external account or sample document needed. */
@RunWith(AndroidJUnit4::class)
class MessengerHistoryIntegrationTest {
    @Test fun verifiedHistoryAndFilesTransferAcrossStoresWithoutSendingOrRestoringTimers() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = localFixture()
        val id = UUID.randomUUID().toString().take(12)
        val names = listOf("source-$id", "peer-$id", "target-$id")
        val clients = names.map { MatrixRepository(context, it) }
        val (source, peer, target) = clients
        val email = "source-$id@example.test"
        var recovery = charArrayOf()
        try {
            fixture.signIn(source, email)
            val nextCode = SystemClock.elapsedRealtime() + 62_000
            fixture.signIn(peer, "peer-$id@example.test")
            recovery = fixture.createRecoveryFor(source)
            fixture.createRecoveryFor(peer).fill('\u0000')
            val room = directRoom(source, peer)
            verifyPair(source, peer, room)
            val owner = requireNotNull(source.state.value.userId)
            val regular = "Ordinary $id"
            val timed = "Timed $id"
            val attachment = "Example file $id".encodeToByteArray()
            assertTrue(peer.sendMessage(regular))
            assertTrue(peer.sendTimedText(room, timed, ChatExpiry.Hour))
            assertTrue(peer.sendAttachment(room, "sample.txt", "text/plain", attachment))
            withTimeout(60_000L) {
                source.state.first { state ->
                    state.connection == MessengerConnection.Synced &&
                        state.messages.any { it.text == regular } &&
                        state.messages.any { it.text == timed && it.expiresAt != null } &&
                        state.messages.any { it.attachment?.name == "sample.txt" }
                }
            }
            source.closeRoom()
            val historyCode = newHistoryCode()
            val saved = source.historyFile(owner)
            HistoryWriter(saved.outputStream(), owner, historyCode).use { writer ->
                source.writeHistory(owner, writer) {}
            }
            assertNull(source.state.value.selectedRoomId)
            val index = readHistoryIndex(saved, owner, historyCode)
            assertTrue(index.rows.any { it.body == regular })
            assertFalse(index.rows.any { it.body == timed })
            assertEquals(1, index.counts.attachments)
            assertEquals(0, index.counts.unavailable)
            assertTrue(runCatching { peer.historyFile(owner) }.isFailure)

            delay((nextCode - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            fixture.signIn(target, email)
            withTimeout(60_000L) { target.state.first { it.recovery == MessengerRecovery.KeyRequired } }
            assertTrue(runCatching { target.historyFile(owner) }.isFailure)
            assertTrue(target.recoverWithKey(recovery.concatToString()))
            withTimeout(60_000L) {
                target.state.first { it.connection == MessengerConnection.Synced &&
                    it.rooms.any { record -> record.id == room && record.canArchiveHistory() } }
                target.blockSync.first { it.current }
            }
            val local = target.historyFile(owner)
            saved.copyTo(local)
            val reopened = target.transferHistory(context.contentResolver, HistorySelection(owner, HistoryAction.Reopen), historyCode) {}
            val localIndex = requireNotNull(reopened.history)
            val rows = localIndex.rows
            assertTrue(rows.all { target.historyAllowed(owner, it) })
            val chat = target.state.value.rooms.single { it.id == room }
            val policy = requireNotNull(target.safetyPolicy(owner))
            val eligible = localIndex.chatRows(owner, target.historyStoreId(owner), chat, policy)
            val restored = chatTimeline(emptyList(), eligible)
            assertTrue(restored.all { it is ChatTimelineItem.Restored })
            assertTrue(searchChatTimeline(restored, owner, regular, ChatSearchFilter.All).isNotEmpty())
            assertTrue(searchChatTimeline(restored, owner, timed, ChatSearchFilter.All).isEmpty())
            assertEquals(1, searchChatTimeline(restored, owner, "sample.txt", ChatSearchFilter.Files).size)
            assertArrayEquals(attachment, target.historyPreview(owner, historyCode, rows.single { it.attachment != null }))
            assertNull(target.state.value.selectedRoomId)

            // Exercise the same resolver, staged verification and atomic swap used by the picker.
            // The private fixture file never leaves this process or enters an Android intent.
            val incoming = File.createTempFile("incoming-", ".vxh", context.cacheDir)
            try {
                val secondCode = newHistoryCode()
                val extra = HistoryLine(room, "Old name", "\$extra-$id", owner,
                    System.currentTimeMillis(), "Archive only $id")
                HistoryWriter(incoming.outputStream(), owner, secondCode).use {
                    it.append(extra, null)
                    it.finish(0)
                }
                val request = HistorySelection(owner, HistoryAction.Combine, Uri.fromFile(incoming),
                    store = target.historyStoreId(owner))
                val before = local.readBytes()
                assertTrue(runCatching {
                    target.transferHistory(context.contentResolver, request, newHistoryCode(), localCode = historyCode) {}
                }.isFailure)
                assertArrayEquals(before, local.readBytes())
                val combined = target.transferHistory(context.contentResolver, request, secondCode, localCode = historyCode) {}
                val after = readHistoryIndex(local, owner, historyCode)
                assertEquals(rows.size + 1, combined.summary.messages)
                assertEquals(combined.summary.messages, after.counts.messages)
                assertEquals(1, after.rows.count { it.id == extra.id })
                assertArrayEquals(attachment, target.historyPreview(owner, historyCode, after.rows.single { it.attachment != null }))
                assertTrue(runCatching { readHistoryIndex(local, owner, secondCode) }.isFailure)
                assertNull(target.state.value.selectedRoomId)
            } finally { incoming.delete() }
            target.signOut()
            assertTrue(localIndex.chatRows(owner, target.historyStoreId(owner), chat, policy).isEmpty())
            assertFalse(local.exists())
            assertTrue(saved.exists())
        } finally {
            recovery.fill('\u0000')
            clients.forEach { it.close() }
            names.forEach { MessengerSessionStore(context, it).clear() }
        }
    }
}
