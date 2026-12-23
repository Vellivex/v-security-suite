package com.vellivex.messenger

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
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
            // A verified room may be ready to send while the verification result
            // dialog still owns the screen. Restored content must remain unavailable
            // until Done dismisses that dialog, exactly as in MainActivity.
            withTimeout(60_000L) {
                source.state.first { state ->
                    val result = state.verification
                    result?.stage == MessengerVerificationStage.Done &&
                        result.userId == peer.state.value.userId &&
                        state.connection == MessengerConnection.Synced && state.canSend && !state.busy
                }
                source.blockSync.first { it.current }
            }
            val store = requireNotNull(source.historyStoreId(owner))
            assertFalse(source.restoredAccess(owner, store).containsKey(room))
            source.cancelVerification()
            assertNull(source.state.value.verification)
            withTimeout(60_000L) {
                source.state.first { it.rooms.any { item -> item.id == room && !item.sharedTimerUnavailable } }
            }
            assertTrue(source.restoredAccess(owner, store).containsKey(room))
            val regular = "Ordinary $id"
            val timed = "Timed $id"
            val attachment = "Example file $id".encodeToByteArray()
            assertTrue(peer.sendMessage(regular))
            assertTrue(peer.sendTimedText(room, timed, ChatExpiry.Hour))
            assertTrue(peer.sendAttachment(room, "temporary.txt", "text/plain", timed.encodeToByteArray(),
                mediaExpiry = ChatExpiry.Hour))
            assertTrue(peer.sendAttachment(room, "sample.txt", "text/plain", attachment))
            val received = withTimeout(60_000L) {
                source.state.first { state ->
                    state.connection == MessengerConnection.Synced &&
                        state.messages.any { it.text == regular } &&
                        state.messages.any { it.text == timed && it.expiresAt != null } &&
                        state.messages.any { it.attachment?.name == "temporary.txt" && it.expiresAt != null } &&
                        state.messages.any { it.attachment?.name == "sample.txt" }
                }
            }
            // The same live callback that rendered these events must suppress a
            // matching backup copy before a timer can expire or a user unlocks it.
            val hidden = requireNotNull(source.restoredGuard.value?.hiddenFor(owner, store, room))
            assertTrue(received.messages.first { it.text == timed }.id in hidden)
            assertTrue(received.messages.first { it.attachment?.name == "temporary.txt" }.id in hidden)
            // Even a backup that omits a timer cannot expose this observed event.
            val timedMessage = received.messages.first { it.text == timed }
            val stale = HistoryLine(room, "Earlier", timedMessage.id, timedMessage.sender,
                timedMessage.timestampMillis, "Before expiry")
            assertFalse(source.historyCopyAllowed(owner, stale, store))
            source.closeRoom()
            assertNull(source.restoredGuard.value)
            verifyPortableBackup(source, owner, room, received.messages.first { it.text == regular },
                received.messages.first { it.text == timed },
                received.messages.first { it.attachment?.name == "temporary.txt" })
            val historyCode = newHistoryCode()
            val saved = source.historyFile(owner)
            HistoryWriter(saved.outputStream(), owner, historyCode).use { writer ->
                source.writeHistory(owner, writer) {}
            }
            assertNull(source.state.value.selectedRoomId)
            val index = readHistoryIndex(saved, owner, historyCode)
            assertTrue(index.rows.any { it.body == regular })
            assertFalse(index.rows.any { it.body == timed })
            assertFalse(index.rows.any { it.attachment?.name == "temporary.txt" })
            assertFalse(index.rows.any { it.id == "\$archive-file" })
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
                    it.rooms.any { record -> record.id == room && record.canArchiveHistory() && !record.sharedTimerUnavailable } }
                target.blockSync.first { it.current }
            }
            val local = target.historyFile(owner)
            verifyRecoveryChoices(target, owner, room, saved, local, historyCode)
            verifyPhoneTransfer(source, target, owner, saved, local, historyCode)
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
            // The explicit all-chats option can prepare read-only rows without
            // opening an SDK room, selecting a conversation or generating events.
            val grant = requireNotNull(RestoredChatScope.verifiedChats(target.state.value,
                target.historyStoreId(owner), policy, target.blockSync.value.current))
            val unlocked = requireNotNull(UnlockedHistory.prepare(target, grant, localIndex, historyCode))
            assertTrue(unlocked.hasAdditionalCopies(room))
            assertEquals(eligible, unlocked.index.chatRows(owner, target.historyStoreId(owner), chat, policy))
            assertNull(unlocked.pending)
            assertNull(target.state.value.selectedRoomId)
            assertNull(RestoredChatScope.active(target.state.value, target.historyStoreId(owner), policy,
                target.blockSync.value.current))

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
                verifyLocalSearch(target, owner, room, historyCode, after, extra.id, extra.body)
            } finally { incoming.delete() }
            target.signOut()
            assertFalse(target.consentCurrent(grant))
            assertNull(UnlockedHistory.prepare(target, grant, localIndex, historyCode))
            assertTrue(localIndex.chatRows(owner, target.historyStoreId(owner), chat, policy).isEmpty())
            assertFalse(local.exists())
            assertTrue(saved.exists())
        } finally {
            recovery.fill('\u0000')
            clients.forEach { it.close() }
            names.forEach { MessengerSessionStore(context, it).clear() }
        }
    }

    private suspend fun verifyLocalSearch(
        repository: MatrixRepository, owner: String, room: String, code: String, index: HistoryIndex,
        event: String, text: String,
    ) {
        val current = repository.state.value
        val chat = current.rooms.single { it.id == room }
        val store = requireNotNull(repository.historyStoreId(owner))
        val policy = requireNotNull(repository.safetyPolicy(owner))
        val consent = requireNotNull(RestoredChatScope.verifiedChats(current, store, policy,
            repository.blockSync.value.current))
        val unlock = requireNotNull(UnlockedHistory.prepare(repository, consent, index, code))
        var result = InboxMessagePage()
        searchInboxPage(owner, listOf(chat), policy, null, text, ChatSearchFilter.All,
            InboxSearchDepth.Recent, null, unlock.copies, read = { source, requestedStore ->
                assertEquals(store, requestedStore)
                repository.localInboxSnapshot(owner, source, false, InboxSearchDepth.Recent, requestedStore)
            }, progress = { result = it })
        assertEquals(0, result.unavailable)
        assertEquals(1, result.total)
        assertNull(repository.state.value.selectedRoomId)
        assertNull(repository.restoredGuard.value)
        val hit = result.results.single() as InboxRestoredHit
        assertEquals(event, hit.cursor.event)
        assertNull(hit.resolve(null, owner, chat, policy, null))
        val line = requireNotNull(hit.resolve(unlock.copies, owner, chat, policy, null))
        val target = requireNotNull(RestoredChatTarget.from(unlock.index, line, repository.state.value, store,
            policy, repository.blockSync.value.current))
        assertTrue(repository.openRestoredChat(target))
        try {
            val hidden = withTimeout(10_000L) {
                repository.restoredGuard.first { it?.hiddenFor(owner, store, room) != null }
            }?.hiddenFor(owner, store, room)
            val live = repository.state.value.messages
            assertFalse(live.any { it.text == text || it.id == event })
            val rows = RestoredTimelineRows(unlock.index.chatRows(owner, store, chat, policy))
            val visible = unlock.copies.merge(room, rows, live, requireNotNull(hidden))
            val position = target.match(unlock.index, visible)
            assertTrue(position >= 0)
            assertSame(line, (visible[position] as ChatTimelineItem.Restored).line)
            assertEquals(-1, target.match(index, visible))
        } finally { repository.closeRoom() }
    }

    /** Exercise the real read-only provider from a second recovered store.
     * No selector is launched and no external app sees this private test file. */
    private suspend fun verifyPhoneTransfer(
        source: MatrixRepository, target: MatrixRepository, owner: String, saved: File, local: File, code: String,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val original = saved.readBytes()
        val request = HistorySelection(owner, HistoryAction.Import, store = source.historyStoreId(owner),
            copies = listOf(Uri.fromFile(saved)), toPhone = true)
        val choice = source.checkHistoryCopies(resolver, request, code) {}.single()
        assertNotNull(choice.check)
        assertTrue(runCatching { source.transferHistory(resolver, request, code) {} }.isFailure)
        assertTrue(runCatching {
            source.transferHistory(resolver, request, code, localCode = code, choice = choice) {}
        }.isFailure)
        val copy = requireNotNull(source.transferHistory(resolver, request, code, choice = choice) {}.phoneFile)
        val uri = copy.uri
        fun unreadable(handle: Uri, mode: String = "r") =
            runCatching { resolver.openFileDescriptor(handle, mode)?.use { true } }.getOrNull() != true
        try {
            assertTrue(unreadable(uri))
            val sharing = copy.shareIntent(context)
            assertEquals(Intent.ACTION_SEND, sharing.action)
            assertEquals("application/octet-stream", sharing.type)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, sharing.flags)
            assertEquals(setOf(Intent.EXTRA_STREAM), sharing.extras?.keySet())
            assertEquals(1, sharing.clipData?.itemCount)
            assertEquals(uri, sharing.clipData?.getItemAt(0)?.uri)
            assertNull(sharing.clipData?.getItemAt(0)?.text)
            assertEquals("content", uri.scheme)
            assertEquals(context.packageName + ".history-transfer", uri.authority)
            assertFalse(uri.toString().contains(owner))
            assertFalse(uri.toString().contains(code))
            assertTrue(unreadable(uri, "w"))
            assertTrue(unreadable(uri, "rw"))
            assertTrue(unreadable(uri.buildUpon().appendPath("other.vxh").build()))
            assertTrue(unreadable(uri.buildUpon().appendQueryParameter("other", "1").build()))
            requireNotNull(resolver.query(uri, null, null, null, null)).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Vellivex-Chat-Backup.vxh", cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
                assertEquals(saved.length(), cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)))
                assertFalse(cursor.moveToNext())
            }
            assertArrayEquals(original, requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() })
            val receive = HistorySelection(owner, HistoryAction.Import, store = target.historyStoreId(owner), copies = listOf(uri))
            assertNull(target.checkHistoryCopies(resolver, receive, newHistoryCode()) {}.single().check)
            val selected = target.checkHistoryCopies(resolver, receive, code) {}.single()
            assertEquals(1, requireNotNull(selected.check).counts.attachments)
            val restored = target.transferHistory(resolver, receive, code, choice = selected) {}
            assertEquals(receive.store, requireNotNull(restored.history).storeId)
            assertArrayEquals(original, local.readBytes())
        } finally { copy.stop() }
        assertTrue(unreadable(uri))
        assertNull(HistoryPhoneFile.size(uri))
        assertTrue(runCatching { copy.shareIntent(context) }.isFailure)
        assertArrayEquals(original, saved.readBytes())
        assertNull(source.state.value.selectedRoomId)
        assertNull(target.state.value.selectedRoomId)
    }

    private suspend fun verifyRecoveryChoices(
        target: MatrixRepository, owner: String, room: String, saved: File, local: File, code: String,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val damaged = File.createTempFile("bad-", ".vxh", context.cacheDir)
        val alternative = File.createTempFile("second-", ".vxh", context.cacheDir)
        val store = checkNotNull(target.historyStoreId(owner))
        fun request() = HistorySelection(owner, HistoryAction.Import, store = store,
            copies = listOf(damaged, saved, alternative).map { Uri.fromFile(it) })
        try {
            check(!local.exists())
            val original = saved.readBytes()
            damaged.writeBytes(original.copyOf(original.size - 1))
            HistoryWriter(alternative.outputStream(), owner, code).use {
                it.append(HistoryLine(room, "Test", "\$other", owner, 99L, "Earlier copy"), null)
                it.finish(0)
            }
            // On a fresh phone the two good files recover in one operation, without first
            // replacing the local archive or opening a chat. The broken copy stays unused.
            val fresh = request()
            val candidates = target.checkHistoryCopies(resolver, fresh, code) {}
            assertTrue(runCatching {
                target.transferHistory(resolver, request(), code, checkedSet = candidates) {}
            }.isFailure)
            assertTrue(runCatching {
                target.transferHistory(resolver, fresh, code, checkedSet = candidates.reversed()) {}
            }.isFailure)
            assertFalse(local.exists())
            val recovered = target.transferHistory(resolver, fresh, code, checkedSet = candidates) {}
            assertEquals(1, recovered.summary.attachments)
            assertEquals(requireNotNull(candidates[1].check).counts.messages + 1, recovered.summary.messages)
            val again = target.transferHistory(resolver, HistorySelection(owner, HistoryAction.Reopen), code) {}
            assertEquals(1, requireNotNull(again.history).rows.count { it.id == "\$other" })
            assertEquals(1, again.summary.attachments)
            assertNull(target.state.value.selectedRoomId)
            alternative.copyTo(local, overwrite = true)
            val before = local.readBytes()
            val selection = request()
            val checks = target.checkHistoryCopies(resolver, selection, code) {}
            assertEquals(listOf(false, true, true), checks.map { it.check != null })
            assertEquals(1, requireNotNull(checks[1].check).counts.attachments)
            assertEquals(0, requireNotNull(checks[2].check).counts.attachments)
            assertTrue(target.checkHistoryCopies(resolver, selection, newHistoryCode()) {}.all { it.check == null })
            assertArrayEquals(before, local.readBytes())
            assertTrue(runCatching { target.transferHistory(resolver, selection, code) {} }.isFailure)
            assertTrue(runCatching {
                target.transferHistory(resolver, selection, code, choice = checks[0]) {}
            }.isFailure)
            // A new picker result, even for the same documents, must be checked separately.
            assertTrue(runCatching {
                target.transferHistory(resolver, request(), code, choice = checks[1]) {}
            }.isFailure)
            // The provider swapped one valid backup for another with the same code.
            alternative.writeBytes(original)
            assertTrue(runCatching {
                target.transferHistory(resolver, selection, code, localCode = code, checkedSet = checks) {}
            }.isFailure)
            assertArrayEquals(before, local.readBytes())
            assertTrue(runCatching {
                target.transferHistory(resolver, selection, code, choice = checks[2]) {}
            }.isFailure)
            assertTrue(runCatching {
                target.transferHistory(resolver, selection, code, localCode = code, choice = checks[2]) {}
            }.isFailure)
            assertTrue(runCatching {
                target.transferHistory(resolver, selection, code, localCode = newHistoryCode(), choice = checks[1]) {}
            }.isFailure)
            assertArrayEquals(before, local.readBytes())
            val combined = target.transferHistory(resolver, selection, code, localCode = code, choice = checks[1]) {}
            val combinedRows = requireNotNull(combined.history).rows
            assertEquals(requireNotNull(checks[1].check).counts.messages + 1, combinedRows.size)
            assertEquals(1, combinedRows.count { it.id == "\$other" })
            assertEquals(1, readHistoryIndex(local, owner, code).counts.attachments)
            assertArrayEquals(original, saved.readBytes())
            val result = target.transferHistory(resolver, selection, code, choice = checks[1]) {}
            assertEquals(store, requireNotNull(result.history).storeId)
            assertArrayEquals(original, local.readBytes())
            assertArrayEquals(original, saved.readBytes())
            alternative.writeBytes(before)
            // A file appeared since the fresh-phone review. Without explicit local
            // consent even a correct incoming code cannot overwrite it.
            assertTrue(runCatching {
                target.transferHistory(resolver, fresh, code, checkedSet = candidates) {}
            }.isFailure)
            assertArrayEquals(original, local.readBytes())
            val union = target.transferHistory(resolver, selection, code, localCode = code, checkedSet = checks) {}
            assertEquals(recovered.summary.messages, union.summary.messages)
            assertEquals(1, union.summary.attachments)
            assertEquals(1, readHistoryIndex(local, owner, code).rows.count { it.id == "\$other" })
            assertNull(target.state.value.selectedRoomId)
        } finally {
            damaged.delete()
            alternative.delete()
        }
    }

    private suspend fun verifyPortableBackup(
        source: MatrixRepository, owner: String, room: String, current: MessengerMessage, timed: MessengerMessage,
        timedFile: MessengerMessage,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val restoreCode = newHistoryCode()
        val newCode = newHistoryCode()
        val oldFile = "Only in the archive".encodeToByteArray()
        val media = MessengerAttachment(MessengerAttachmentKind.File, "archive.txt", "text/plain", oldFile.size.toLong())
        val local = source.historyFile(owner)
        check(!local.exists())
        val out = File.createTempFile("portable-", ".vxh", context.cacheDir)
        try {
            // An imported file cannot override a current edit or reintroduce a timed message.
            HistoryWriter(local.outputStream(), owner, restoreCode).use { writer ->
                writer.append(HistoryLine(room, "Old", current.id, current.sender, current.timestampMillis, "Earlier"), null)
                writer.append(HistoryLine(room, "Old", timed.id, timed.sender, timed.timestampMillis, "Old timed copy"), null)
                writer.append(HistoryLine(room, "Old", timedFile.id, timedFile.sender,
                    timedFile.timestampMillis, "Old timed file", media), oldFile)
                writer.append(HistoryLine(room, "Old", "\$archive-file", owner, 100, "Older file", media), oldFile)
                writer.finish(0)
            }
            val sourceBytes = local.readBytes()
            withTimeout(60_000L) { source.blockSync.first { it.current } }
            val request = HistorySelection(owner, HistoryAction.ExportWithRestored, Uri.fromFile(out),
                store = checkNotNull(source.historyStoreId(owner)))
            assertTrue(runCatching { source.transferHistory(resolver, request, newCode) {} }.isFailure)
            assertTrue(runCatching {
                source.transferHistory(resolver, request, newCode, localCode = newHistoryCode()) {}
            }.isFailure)
            assertTrue(runCatching {
                source.transferHistory(resolver, request, newCode, HistoryOutput({}, { Uri.fromFile(out) }), restoreCode) {}
            }.isFailure)
            assertEquals(0L, out.length())
            val result = source.transferHistory(resolver, request, newCode, localCode = restoreCode) {}
            assertEquals(1, result.restoredAdded)
            assertArrayEquals(checkNotNull(result.written), checkNotNull(result.readBack))
            val portable = readHistoryIndex(out, owner, newCode)
            assertEquals(current.text, portable.rows.single { it.id == current.id }.body)
            assertTrue(portable.rows.none { it.id == timed.id || it.id == timedFile.id || it.attachment?.name == "temporary.txt" })
            assertArrayEquals(oldFile, readHistoryAttachment(out, owner, newCode, portable.rows.single { it.id == "\$archive-file" }))
            assertTrue(runCatching { readHistoryIndex(out, owner, restoreCode) }.isFailure)
            val first = out.readBytes()
            assertTrue(runCatching {
                source.transferHistory(resolver, request, newHistoryCode(), localCode = restoreCode) {}
            }.isFailure)
            assertArrayEquals(first, out.readBytes())
            // Even a valid archive code cannot opt an ordinary export into adding old records.
            val ordinary = File.createTempFile("live-only-", ".vxh", context.cacheDir)
            try {
                val liveCode = newHistoryCode()
                val onlyLive = HistorySelection(owner, HistoryAction.Export, Uri.fromFile(ordinary), store = request.store)
                val receipt = source.transferHistory(resolver, onlyLive, liveCode, localCode = restoreCode,
                    confirmMissingMedia = { error("Timed and private omissions must not trigger media confirmation") }) {}
                assertEquals(0, receipt.summary.unavailable)
                assertEquals(0, receipt.restoredAdded)
                val live = readHistoryIndex(ordinary, owner, liveCode)
                assertTrue(live.rows.any { it.id == current.id })
                assertTrue(live.rows.none { it.id == "\$archive-file" || it.id == timedFile.id || it.id == timed.id })
                val priorBytes = ordinary.readBytes()
                assertTrue(runCatching {
                    source.transferHistory(resolver, onlyLive, newHistoryCode(), confirmMissingMedia = { true }) {}
                }.isFailure)
                assertArrayEquals(priorBytes, ordinary.readBytes())
            } finally { ordinary.delete() }
            val direct = HistorySelection(owner, HistoryAction.ExportWithRestored, store = request.store, toPhone = true)
            val directCode = newHistoryCode()
            val shared = source.transferHistory(resolver, direct, directCode, localCode = restoreCode) {}
            val offered = requireNotNull(shared.phoneFile)
            try {
                assertEquals(1, shared.restoredAdded)
                offered.shareIntent(context)
                val sent = File.createTempFile("received-", ".vxh", context.cacheDir)
                try {
                    requireNotNull(resolver.openInputStream(offered.uri)).use { input ->
                        sent.outputStream().use { output -> input.copyTo(output) }
                    }
                    val rows = readHistoryIndex(sent, owner, directCode).rows
                    assertTrue(rows.any { it.id == current.id })
                    assertTrue(rows.any { it.id == "\$archive-file" })
                    assertTrue(rows.none { it.id == timed.id || it.id == timedFile.id })
                } finally { sent.delete() }
            } finally { offered.stop() }
            verifyScheduledArchive(source, request, local, restoreCode, current, timed, timedFile, oldFile)
            assertArrayEquals(sourceBytes, local.readBytes())
            assertNull(source.state.value.selectedRoomId)
        } finally {
            out.delete()
            local.delete()
        }
    }

    /** Exercise the worker's transfer path using a private temporary file in place of a tree grant. */
    private suspend fun verifyScheduledArchive(
        source: MatrixRepository, request: HistorySelection, local: File, restoreCode: String,
        current: MessengerMessage, timed: MessengerMessage, timedFile: MessengerMessage, oldFile: ByteArray,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val original = local.readBytes()
        val archive = ScheduledArchive(restoreCode, original.inputStream().use { copyHistory(it, null) {} })
        val plan = HistoryPlan.decode(HistoryPlan(UUID.randomUUID(), request.owner,
            "content://documents.test/tree/schedule", newHistoryCode(), archive = archive).encode())
        val scheduled = HistorySelection(plan.owner, HistoryAction.ExportWithRestored, store = request.store)
        val destination = File.createTempFile("automatic-", ".vxh", context.cacheDir)
        var created = 0
        val output = HistoryOutput({}, { created++; Uri.fromFile(destination) }, plan.archive)
        try {
            val wrongSignIn = HistorySelection(plan.owner, HistoryAction.ExportWithRestored,
                store = UUID.randomUUID().toString())
            assertTrue(runCatching {
                source.transferHistory(resolver, wrongSignIn, plan.code, output, restoreCode) {}
            }.isFailure)
            assertTrue(runCatching {
                source.transferHistory(resolver, scheduled, plan.code, output, newHistoryCode()) {}
            }.isFailure)
            assertTrue(runCatching {
                source.transferHistory(resolver, scheduled, plan.code, HistoryOutput({}, output.create), restoreCode) {}
            }.isFailure)
            assertEquals(0, created)
            val result = source.transferHistory(resolver, scheduled, plan.code, output, plan.archive?.code) {}
            assertEquals(1, created)
            assertEquals(1, result.restoredAdded)
            assertEquals(0, result.summary.unavailable)
            assertArrayEquals(checkNotNull(result.written), checkNotNull(result.readBack))
            val index = readHistoryIndex(destination, plan.owner, plan.code)
            assertEquals(current.text, index.rows.single { it.id == current.id }.body)
            assertTrue(index.rows.none { it.id == timed.id || it.id == timedFile.id })
            assertArrayEquals(oldFile, readHistoryAttachment(destination, plan.owner, plan.code,
                index.rows.single { it.id == "\$archive-file" }))
            assertTrue(runCatching { readHistoryIndex(destination, plan.owner, restoreCode) }.isFailure)
            assertArrayEquals(original, local.readBytes())
            val verified = destination.readBytes()
            // A replacement is a valid archive from the same account with the same code.
            // Stale consent must fail before asking the provider for a new destination.
            HistoryWriter(local.outputStream(), plan.owner, restoreCode).use { writer ->
                writer.append(HistoryLine(index.rows.single { it.id == current.id }.room, "Replacement", "\$replacement",
                    plan.owner, 300, "Changed archive"), null)
                writer.finish(0)
            }
            assertEquals(1, readHistoryIndex(local, plan.owner, restoreCode).counts.messages)
            assertTrue(runCatching {
                source.transferHistory(resolver, scheduled, plan.code, output, restoreCode) {}
            }.isFailure)
            assertEquals(1, created)
            assertArrayEquals(verified, destination.readBytes())
            assertNull(source.state.value.selectedRoomId)
        } finally {
            local.writeBytes(original)
            destination.delete()
        }
    }
}
