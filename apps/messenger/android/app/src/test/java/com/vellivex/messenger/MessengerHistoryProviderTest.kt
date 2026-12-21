package com.vellivex.messenger

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real encrypted files and the production provider stream path with a private file-backed folder. */
class MessengerHistoryProviderTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = "@owner:chat.example"
    private val peer = "@peer:chat.example"
    private val room = "!chat:chat.example"
    private val tree = "content://provider.test/tree/hidden"
    private val code = newHistoryCode()
    private val initial = HistoryPlan(UUID.randomUUID(), owner, tree, code)
    private val bytes = ByteArray(1_100_001) { (it and 255).toByte() }

    @Test fun startupCleansOnlyAbandonedManualChecksInSignInDirectories() {
        val root = temp.newFolder()
        val store = root.resolve(UUID.randomUUID().toString()).apply { mkdir() }
        val old = File.createTempFile("history-check-", ".partial", store)
        val other = root.resolve("other").apply { mkdir() }
        val keep = listOf(store.resolve("personal-history.vxh"), store.resolve("history-check-draft.partial"),
            store.resolve("history-14.partial"), store.resolve("history-check-16.vxh"),
            other.resolve("history-check-123.partial"), root.resolve("history-check-99.partial"))
        keep.forEach { it.writeText("untouched") }
        clearInterruptedHistoryChecks(root)
        assertFalse(old.exists())
        assertTrue(keep.all { it.readText() == "untouched" })
        clearInterruptedHistoryChecks(root)
        assertTrue(keep.all { it.exists() })
    }

    private fun archive(day: Int): File {
        val staged = temp.newFile()
        val file = MessengerAttachment(MessengerAttachmentKind.File, "private.txt", "text/plain", bytes.size.toLong())
        HistoryWriter(staged.outputStream(), owner, code).use { writer ->
            writer.append(HistoryLine(room, "Test", "\$file", peer, 7L, "Sensitive day " + day, file), bytes)
            writer.finish(0)
        }
        assertEquals(1, readHistoryIndex(staged, owner, code).counts.attachments)
        return staged
    }

    private fun document(folder: File, day: Int): File =
        folder.resolve("Vellivex-auto-" + day + "-" + UUID.randomUUID() + ".vxh").also { check(it.createNewFile()) }

    @Test fun checkingBackupsAuthenticatesEverySegmentAndOnlyPinsTheCheckedFile() {
        val scratch = temp.newFolder()
        val source = archive(1)
        val next = archive(2)
        val untouched = source.readBytes()
        val check = CheckedHistory.inspect(scratch, owner, code, source::inputStream) {}
        assertEquals(1, check.counts.messages)
        assertEquals(1, check.counts.attachments)
        assertEquals(0, check.counts.unavailable)
        assertTrue(check.matches(source.inputStream().use { copyHistory(it, null) {} }))
        assertFalse(check.matches(next.inputStream().use { copyHistory(it, null) {} }))
        assertArrayEquals(untouched, source.readBytes())
        assertFalse(check.toString().contains(code))
        assertFalse(check.toString().contains(owner))
        assertThrows(Exception::class.java) { CheckedHistory.inspect(scratch, peer, code, source::inputStream) {} }
        assertThrows(Exception::class.java) { CheckedHistory.inspect(scratch, owner, newHistoryCode(), source::inputStream) {} }
        assertThrows(Exception::class.java) {
            CheckedHistory.inspect(scratch, owner, code, { ByteArrayInputStream(untouched.copyOf(untouched.size - 1)) }) {}
        }
        val damaged = untouched.clone()
        damaged[damaged.lastIndex - 24] = (damaged[damaged.lastIndex - 24].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) {
            CheckedHistory.inspect(scratch, owner, code, { ByteArrayInputStream(damaged) }) {}
        }
        assertThrows(IOException::class.java) { CheckedHistory.inspect(scratch, owner, code, { throw IOException() }) {} }
        var steps = 0
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            CheckedHistory.inspect(scratch, owner, code, source::inputStream) {
                if (++steps == 4) throw java.util.concurrent.CancellationException()
            }
        }
        assertTrue(checkNotNull(scratch.list()).isEmpty())
        assertArrayEquals(untouched, source.readBytes())
    }

    @Test fun backupFilenameDatesAreOptionalDisplayHints() {
        val now = 1_800_000_000_000L
        assertEquals(now, backupTimeInName("Vellivex-auto-$now-" + UUID.randomUUID() + ".vxh"))
        assertEquals(now, backupTimeInName("Vellivex-$now.vxh"))
        assertNull(backupTimeInName("Vellivex-$now.vxh.txt"))
        assertNull(backupTimeInName("Vellivex-auto-0-" + UUID.randomUUID() + ".vxh"))
        assertNull(backupTimeInName("Copy of a backup"))
    }

    @Test fun onlyReadBackCopiesRotateAndAllRetainedFilesRestore() {
        val folder = temp.newFolder()
        var saved = initial
        val unrelated = folder.resolve("important.txt").apply { writeText("keep") }
        val files = mutableListOf<File>()
        for (day in 1..6) {
            val output = document(folder, day)
            val (sent, read) = publishHistory(archive(day), output::outputStream, output::inputStream) {}
            files.add(output)
            val receipt = HistoryReceipt(tree + "/document/" + output.name, output.name, read)
            val (updated, expired) = saved.verified(receipt, sent, day.toLong())
            saved = HistoryPlan.decode(updated.encode())
            if (expired != null) {
                val old = folder.resolve(expired.name)
                val actual = old.inputStream().use { copyHistory(it, null) {} }
                assertTrue(expired.canPrune(old.name, actual))
                assertTrue(old.delete())
            }
            assertEquals(files.takeLast(HISTORY_KEEP), files.filter { it.exists() })
        }
        assertEquals("keep", unrelated.readText())
        for ((offset, item) in saved.receipts.withIndex()) {
            val document = folder.resolve(item.name)
            assertFalse(document.readBytes().decodeToString().contains("Sensitive day"))
            val row = readHistoryIndex(document, owner, code).rows.single()
            assertEquals("Sensitive day " + (6 - offset), row.body)
            assertArrayEquals(bytes, readHistoryAttachment(document, owner, code, row))
        }
    }

    @Test fun fullStorageTruncationCorruptionAndChangedFilesNeverReplaceAGoodCopy() {
        val folder = temp.newFolder()
        val staged = archive(1)
        val good = document(folder, 1)
        val (sent, read) = publishHistory(staged, good::outputStream, good::inputStream) {}
        val receipt = HistoryReceipt(tree + "/document/" + good.name, good.name, read)
        val saved = initial.verified(receipt, sent, 1L).first
        val before = saved.encode()
        val failed = document(folder, 2)
        assertThrows(IOException::class.java) {
            publishHistory(staged, { throw IOException("full") }, failed::inputStream) {}
        }
        assertThrows(Exception::class.java) {
            publishHistory(staged, failed::outputStream, {
                RandomAccessFile(failed, "rw").use { it.setLength(it.length() - 1) }
                failed.inputStream()
            }) {}
        }
        assertThrows(Exception::class.java) {
            publishHistory(staged, failed::outputStream, {
                RandomAccessFile(failed, "rw").use { io -> val byte = io.read(); io.seek(0); io.write(byte xor 1) }
                failed.inputStream()
            }) {}
        }
        assertThrows(Exception::class.java) {
            publishHistory(staged, failed::outputStream, { ByteArrayInputStream(ByteArray(0)) }) {}
        }
        assertArrayEquals(before, saved.encode())
        assertEquals(1, readHistoryIndex(good, owner, code).rows.size)
        good.writeText("replacement")
        val changed = good.inputStream().use { copyHistory(it, null) {} }
        assertFalse(receipt.canPrune(good.name, changed))
        assertEquals("replacement", good.readText())
    }

    @Test fun offlineStaleOrChangedBlocksFailAndLocalRulesNeverUpload() {
        val account = AccountBlocks(emptySet(), emptySet())
        val local = MessengerSafetyPolicy(phoneUsers = setOf(peer), accountBlocks = account)
        val guard = HistoryExportGuard(local, MessengerErasure.revision.value)
        fun guarded(doc: (BlockList) -> JSONObject?) = MatrixBlockLists(doc) { _, _ -> fail("No uploads allowed") }
        guard.confirm(guarded { null })
        assertFalse(local.allows(room, peer, "event", 7L))
        assertThrows(Exception::class.java) { guard.confirm(guarded { throw IOException() }) }
        for (target in BlockList.entries) {
            assertThrows(Exception::class.java) {
                guard.confirm(guarded { list ->
                    if (list != target) null else JSONObject().put(list.field, JSONObject()
                        .put(if (list == BlockList.Groups) room else peer, JSONObject()))
                })
            }
        }
        guard.checkActive(local, true, MessengerConnection.Synced)
        assertThrows(Exception::class.java) { guard.checkActive(local, false, MessengerConnection.Synced) }
        assertThrows(Exception::class.java) { guard.checkActive(local, true, MessengerConnection.Offline) }
        assertThrows(Exception::class.java) { guard.checkActive(null, true, MessengerConnection.Synced) }
        assertThrows(Exception::class.java) {
            HistoryExportGuard(MessengerSafetyPolicy(), MessengerErasure.revision.value)
        }
        assertThrows(Exception::class.java) {
            HistoryExportGuard(local, MessengerErasure.revision.value - 1).checkActive(local, true, MessengerConnection.Synced)
        }
        val next = listOf(local.hide(room, "event"), local.clear(room, 7L), local.phoneBlock(room, true, true),
            local.copy(incomingTimers = local.incomingTimers.change(room, ChatExpiry.Hour, 7L)))
        for (policy in next) {
            val output = temp.newFile()
            var active = local
            assertThrows(Exception::class.java) {
                publishHistory(archive(2), { active = policy; output.outputStream() }, output::inputStream) {
                    guard.checkActive(active, true, MessengerConnection.Synced)
                }
            }
            assertEquals(0L, output.length())
        }
    }

    @Test fun aCheckedBackupWithUnavailableAttachmentsRequiresFreshForegroundConsent() = runBlocking<Unit> {
        val staged = temp.newFile()
        val output = temp.newFile()
        HistoryWriter(staged.outputStream(), owner, code).use { writer ->
            writer.append(HistoryLine(room, "Test", "\$present", peer, 7L, "Available message"), null)
            writer.finish(2)
        }
        val counts = readHistoryIndex(staged, owner, code).counts
        var asked = 0
        suspend fun save(automatic: Boolean, accept: Boolean) {
            counts.checkMediaConsent(automatic) {
                asked++
                assertSame(counts, it)
                assertEquals(2, it.unavailable)
                assertEquals(1, it.messages)
                accept
            }
            publishHistory(staged, output::outputStream, output::inputStream) {}
        }
        val scheduled = runCatching { save(automatic = true, accept = true) }.exceptionOrNull()
        assertEquals(HistoryProblem.MissingMedia, (scheduled as HistoryExportStopped).problem)
        assertEquals(0, asked)
        val declined = runCatching { save(automatic = false, accept = false) }.exceptionOrNull()
        assertEquals(HistoryProblem.MissingMedia, (declined as HistoryExportStopped).problem)
        assertEquals(1, asked)
        assertEquals(0L, output.length())
        save(automatic = false, accept = true)
        assertEquals(2, asked)
        assertArrayEquals(staged.readBytes(), output.readBytes())
        assertEquals(2, readHistoryIndex(output, owner, code).counts.unavailable)
        assertTrue(runCatching { save(automatic = false, accept = false) }.isFailure)
        assertEquals(3, asked)
        val full = readHistoryIndex(archive(4), owner, code).counts
        full.checkMediaConsent(false) { error("Complete backup prompted for missing attachments") }
        full.checkMediaConsent(true) { error("Scheduled backups must never prompt") }
        val cancelled = runCatching {
            counts.checkMediaConsent(false) { throw java.util.concurrent.CancellationException() }
        }.exceptionOrNull()
        assertTrue(cancelled is java.util.concurrent.CancellationException)
    }

    @Test fun aBackupWithNothingToRestoreIsRejectedEvenIfMediaCouldBeSkipped() {
        for (missing in listOf(0, 1)) {
            val stage = temp.newFile()
            val issue = assertThrows(HistoryExportStopped::class.java) {
                HistoryWriter(stage.outputStream(), owner, code).use { it.finish(missing) }
            }
            assertEquals(if (missing == 0) HistoryProblem.Empty else HistoryProblem.OnlyMissingMedia, issue.problem)
            assertThrows(Exception::class.java) { readHistoryIndex(stage, owner, code) }
        }
    }

    @Test fun initialTimelineAndOutstandingKeysMustActuallyArrive() {
        val wait = HistoryKeyWait()
        assertTrue(wait.ready(false, false))
        assertFalse(wait.ready(true, false))
        assertEquals(HistoryProblem.Timeline, wait.problem())
        wait.update("event1", true)
        wait.update("event1", true)
        wait.update("event2", true)
        assertFalse(wait.ready(true, true))
        wait.update("event1", false)
        assertFalse(wait.ready(true, true))
        assertEquals(HistoryProblem.Keys, wait.problem())
        wait.update("event2", false)
        assertTrue(wait.ready(true, true))
        wait.update("event3", true)
        wait.clear()
        assertFalse(wait.ready(true, false))
        assertTrue(wait.ready(true, true))
        val request = MessengerMessage("\$request", peer, "Request to join a group", 7, false,
            MessengerDelivery.Received, groupRequest = MessengerGroupRequest("synthetic"))
        assertFalse(request.eligibleForHistory())
    }
}
