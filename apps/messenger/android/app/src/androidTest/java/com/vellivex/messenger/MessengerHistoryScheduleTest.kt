package com.vellivex.messenger

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

/** Exercises a synthetic sign-in in its own namespace. No tree grants, accounts or worker are needed. */
@RunWith(AndroidJUnit4::class)
class MessengerHistoryScheduleTest {
    @get:Rule val compose = createComposeRule()

    @Test fun multiFilePickerRejectsMixedSchemesAndExcessFilesWithoutTruncatingTheSelection() {
        val uris = List(4) { Uri.parse("content://documents.test/document/$it") }
        val selected = Intent().apply {
            data = uris[0]
            clipData = ClipData.newRawUri("Backups", uris[0]).also { clip ->
                clip.addItem(ClipData.Item(uris[1]))
                clip.addItem(ClipData.Item(uris[2]))
            }
        }
        assertEquals(uris.take(3), historyPickerCopies(selected))
        selected.data = null
        assertEquals(uris.take(3), historyPickerCopies(selected))
        selected.data = uris[3]
        assertTrue(historyPickerCopies(selected).isEmpty())
        selected.data = null
        checkNotNull(selected.clipData).addItem(ClipData.Item(uris[3]))
        assertTrue(historyPickerCopies(selected).isEmpty())
        selected.data = uris.first()
        selected.clipData = ClipData.newRawUri("Invalid", Uri.parse("file:///unsupported.vxh"))
        assertTrue(historyPickerCopies(selected).isEmpty())
        selected.clipData = null
        assertEquals(listOf(uris.first()), historyPickerCopies(selected))
        assertTrue(historyPickerCopies(null).isEmpty())
    }

    @Test fun missingMediaRequiresAnExplicitDecisionAndLeavingThePanelDeclines() {
        var visible by mutableStateOf(true)
        var decision by mutableStateOf(CompletableDeferred<Boolean>())
        compose.setContent {
            MaterialTheme {
                val current = decision
                if (visible) androidx.compose.runtime.key(current) {
                    HistoryMediaConfirmation(HistoryCount(4, 1, 2)) { current.complete(it) }
                }
            }
        }
        compose.onNodeWithText("Missing media messages · 2").assertExists()
        compose.runOnIdle { assertFalse(decision.isCompleted) }
        compose.onNodeWithText("Stop backup").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(decision.isCompleted)
            assertFalse(runBlocking { decision.await() })
            decision = CompletableDeferred()
        }
        compose.onNodeWithText("Save partial backup").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(decision.isCompleted)
            assertTrue(runBlocking { decision.await() })
            decision = CompletableDeferred()
        }
        compose.runOnIdle {
            assertFalse(decision.isCompleted)
            visible = false
        }
        compose.runOnIdle {
            assertTrue(decision.isCompleted)
            assertFalse(runBlocking { decision.await() })
        }
    }

    @Test fun freshPhoneTransferShowsVerifiedCountsAndRequiresAChoiceWhileVisible() {
        var review by mutableStateOf(HistoryPhoneReview(HistoryCount(4, 1, 2), 1024, 1, 3))
        var visible by mutableStateOf(true)
        compose.setContent {
            VxTheme {
                if (visible) androidx.compose.runtime.key(review) { HistoryPhoneReviewPanel(review) }
            }
        }
        for (label in listOf("Messages · 4", "Attachments · 1", "Included from restored history · 1",
            "Unavailable media messages left out · 2", "Restored messages left out because of privacy settings or chat access · 3"))
            compose.onNodeWithText(label).assertExists()
        compose.runOnIdle { assertFalse(review.decision.isCompleted) }
        compose.onNodeWithText("Choose transfer app").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(review.decision.isCompleted)
            assertTrue(runBlocking { review.decision.await() })
            review = HistoryPhoneReview(HistoryCount(2, 0, 0), 512, null, 0)
        }
        compose.onNodeWithText("Included from restored history", substring = true).assertDoesNotExist()
        compose.onNodeWithText("left out", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Cancel transfer").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(review.decision.isCompleted)
            assertFalse(runBlocking { review.decision.await() })
            review = HistoryPhoneReview(HistoryCount(1, 0, 0), 256, null, 0)
        }
        compose.runOnIdle {
            assertFalse(review.decision.isCompleted)
            visible = false
        }
        compose.runOnIdle {
            assertTrue(review.decision.isCompleted)
            assertFalse(runBlocking { review.decision.await() })
        }
    }

    @Test fun restoreDistinguishesBackupOmissionsFromTemporaryAccessRestrictions() {
        var available by mutableStateOf(HistoryAvailability(3, 1))
        compose.setContent { VxTheme { HistoryAvailabilityPanel(HistoryCount(5, 2, 4), available) } }
        compose.onNodeWithText("Messages available · 3 of 5").assertExists()
        compose.onNodeWithText("Attachments available · 1 of 2").assertExists()
        compose.onNodeWithText("Some messages are hidden", substring = true).assertExists()
        compose.runOnIdle { available = HistoryAvailability(5, 2) }
        compose.onNodeWithText("Messages available · 5 of 5").assertExists()
        compose.onNodeWithText("Attachments available · 2 of 2").assertExists()
        compose.onNodeWithText("Some messages are hidden", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Media messages left out at backup time · 4").assertExists()
    }

    @Test fun phoneGuideSeparatesOfflineTransfersLiveExportsAndReceiving() {
        var connected by mutableStateOf(false)
        var local by mutableStateOf(false)
        var route = ""
        compose.setContent {
            VxTheme {
                Column {
                    HistoryBackupSections(phone = { openFiles ->
                        HistoryPhoneGuide(connected, local, fresh = { route = if (it) "both" else "live" },
                            saved = { route = "saved" }, receive = { route = "receive" })
                        androidx.compose.material3.Button(onClick = openFiles) { androidx.compose.material3.Text("Cloud") }
                    }, files = { androidx.compose.material3.Text("File panel") },
                        daily = { androidx.compose.material3.Text("Daily panel") })
                }
            }
        }
        compose.onNodeWithText("Create and send backup").assertIsNotEnabled()
        compose.onNodeWithText("Send a saved backup").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("saved", route) }
        compose.onNodeWithText("New phone").performScrollTo().performClick()
        compose.onNodeWithText("Send a saved backup").assertDoesNotExist()
        compose.onNodeWithText("Check received backup").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("receive", route); connected = true; local = true }
        compose.onNodeWithText("Old phone").performScrollTo().performClick()
        compose.onNodeWithText("Send live chats").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("live", route) }
        compose.onNodeWithText("Send live and restored chats").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("both", route) }
        compose.onNodeWithText("Cloud").performScrollTo().performClick()
        compose.onNodeWithText("File panel").assertExists()
        compose.onNodeWithText("Send live chats").assertDoesNotExist()
        compose.onNodeWithText("Daily").performClick()
        compose.onNodeWithText("Daily panel").assertExists()
        compose.onNodeWithText("Move").performClick()
        compose.onNodeWithText("Send live chats").assertExists()
    }

    @Test fun onlyVerifiedBackupsOfferRestoreAndChoosingOneRequiresConfirmation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "@archive:chat.example"
        val code = newHistoryCode()
        val fixture = File.createTempFile("checked-history-", ".vxh", context.cacheDir)
        val check = try {
            HistoryWriter(fixture.outputStream(), owner, code).use { writer ->
                writer.append(HistoryLine("!private:chat.example", "Chat", "\$checked",
                    owner, 100L, "Sensitive verified body"), null)
                writer.finish(0)
            }
            CheckedHistory.inspect(context.cacheDir, owner, code, fixture::inputStream) {}
        } finally { fixture.delete() }
        val files = List(2) { Uri.parse("content://documents.test/document/$it") }
        val request = HistorySelection(owner, HistoryAction.Import, store = UUID.randomUUID().toString(), copies = files)
        val broken = HistoryChoice(request, files[0], "unreadable.vxh", null)
        val good = HistoryChoice(request, files[1], "second.vxh", check)
        var restored: HistoryChoice? = null
        var sending by mutableStateOf(false)
        compose.setContent {
            MaterialTheme { HistoryRecoveryResults(listOf(broken, good), {}, {}, toPhone = sending) { restored = it } }
        }
        compose.onNodeWithText("Verified 1 of 2 backups").assertExists()
        compose.onNodeWithText("Sensitive verified body").assertDoesNotExist()
        compose.onNodeWithText("Restore copy 1").assertDoesNotExist()
        compose.onNodeWithText("Restore copy 2").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertNull(restored) }
        compose.onNodeWithText("Restore copy 2").performScrollTo().performClick()
        compose.onNodeWithText("Restore now").performClick()
        compose.runOnIdle { assertSame(good, restored); restored = null; sending = true }
        compose.onNodeWithText("Restore copy 2").assertDoesNotExist()
        compose.onNodeWithText("Send copy 1").assertDoesNotExist()
        compose.onNodeWithText("Send copy 2").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertNull(restored) }
        compose.onNodeWithText("Send copy 2").performScrollTo().performClick()
        compose.onNodeWithText("Choose transfer app").performClick()
        compose.runOnIdle { assertSame(good, restored) }
    }

    @Test fun recoveringASetNeedsConfirmationAndCannotBeUsedToShareFiles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "@archive:chat.example"
        val code = newHistoryCode()
        val files = List(3) { Uri.parse("content://documents.test/document/set-$it") }
        val request = HistorySelection(owner, HistoryAction.Import, store = UUID.randomUUID().toString(), copies = files)
        val choices = files.mapIndexed { i, uri ->
            val checked = if (i == 1) null else {
                val copy = File.createTempFile("history-set-", ".vxh", context.cacheDir)
                try {
                    HistoryWriter(copy.outputStream(), owner, code).use { writer ->
                        writer.append(HistoryLine("!private:chat.example", "Chat", "\$part-$i",
                            owner, 100L, "Private content"), null)
                        writer.finish(0)
                    }
                    CheckedHistory.inspect(context.cacheDir, owner, code, copy::inputStream) {}
                } finally { copy.delete() }
            }
            HistoryChoice(request, uri, null, checked)
        }
        val answers = mutableListOf<String?>()
        var sharing by mutableStateOf(false)
        var hasLocal by mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                HistoryRecoveryResults(choices, {}, {}, toPhone = sharing,
                    combine = if (hasLocal) { _, _ -> fail("Unexpected single file merge") } else null,
                    recoverSet = { answers.add(it) }) { fail("Unexpected replacement") }
            }
        }
        compose.onNodeWithText("Private content").assertDoesNotExist()
        compose.onNodeWithText("Combine 2 verified backups").performScrollTo().performClick()
        compose.onNodeWithText("Verified copies to use · 1, 3").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertTrue(answers.isEmpty()) }
        compose.onNodeWithText("Combine 2 verified backups").performScrollTo().performClick()
        compose.onNodeWithText("Recover together").performClick()
        compose.runOnIdle { assertEquals(listOf<String?>(null), answers); hasLocal = true }
        compose.onNodeWithText("Combine 2 verified backups").performScrollTo().performClick()
        compose.onNodeWithText("Recover together").assertIsNotEnabled()
        compose.onNode(hasSetTextAction() and hasText("Current local archive code"))
            .performScrollTo().performTextReplacement(code)
        compose.onNodeWithText("Recover together").performClick()
        compose.runOnIdle { assertEquals(listOf(null, code), answers); sharing = true }
        compose.onNodeWithText("Combine 2 verified backups").assertDoesNotExist()
    }

    @Test fun dailyRecoveryAcceptsOnlyTheRecordedCopiesAndRequiresTheExistingCodeToCombine() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "@archive:chat.example"
        val store = UUID.randomUUID().toString()
        val folder = "content://documents.test/tree/fixture"
        val code = newHistoryCode()
        fun receipt(number: Int): Pair<HistoryReceipt, CheckedHistory> {
            val fixture = File.createTempFile("daily-", ".vxh", context.cacheDir)
            return try {
                HistoryWriter(fixture.outputStream(), owner, code).use { writer ->
                    writer.append(HistoryLine("!daily:chat.example", "Chat", "\$daily", owner,
                        100L, "Private daily body"), null)
                    writer.finish(0)
                }
                val digest = fixture.inputStream().use { copyHistory(it, null) {} }
                val name = "Vellivex-auto-$number-" + UUID.randomUUID() + ".vxh"
                HistoryReceipt("$folder/document/$number", name, digest) to
                    CheckedHistory.inspect(context.cacheDir, owner, code, fixture::inputStream) {}
            } finally { fixture.delete() }
        }
        val (older, first) = receipt(1)
        val (recent, second) = receipt(2)
        val original = HistoryPlan(UUID.randomUUID(), owner, folder, code)
        val plan = original.verified(older, older.digest, 1).first.verified(recent, recent.digest, 2).first
        val revision = AutomaticHistory.revision.value
        assertNull(DailyHistoryCopies.from(original, store, revision))
        val daily = requireNotNull(DailyHistoryCopies.from(plan, store, revision))
        val newest = Uri.parse(recent.document)
        val previous = Uri.parse(older.document)
        assertTrue(daily.matches(newest, second))
        // Both files authenticate using the same code and contain the same message. The bytes still matter.
        assertFalse(daily.matches(newest, first))
        assertFalse(daily.matches(Uri.parse("$folder/document/3"), first))
        assertFalse(daily.toString().contains(code))
        val all = daily.selection(true)
        assertTrue(all.valid())
        assertFalse(requireNotNull(DailyHistoryCopies.from(plan, store, revision + 1)).selection(true).valid())
        assertTrue(runCatching { daily.requireAccess(all, context.contentResolver) }.isFailure)
        fun fake(account: String = owner, session: String = store, file: Uri = newest, send: Boolean = false) =
            HistorySelection(account, HistoryAction.Import, store = session, copies = listOf(file),
                toPhone = send, daily = daily)
        assertFalse(fake(account = "@other:chat.example").valid())
        assertFalse(fake(session = UUID.randomUUID().toString()).valid())
        assertFalse(fake(file = Uri.parse("$folder/document/3")).valid())
        assertFalse(fake(send = true).valid())
        for (uri in listOf("content://documents.test/tree/other/document/2",
            "$folder/document/fixture", "$folder/document/2?other=1")) {
            val foreign = HistoryReceipt(uri, recent.name, recent.digest)
            val altered = original.verified(foreign, foreign.digest, 3).first
            assertTrue(runCatching { DailyHistoryCopies.from(altered, store, revision) }.isFailure)
        }

        val choices = listOf(HistoryChoice(all, newest, recent.name, null),
            HistoryChoice(all, previous, older.name, first))
        var request: HistorySelection? = null
        var review by mutableStateOf(false)
        var chosen: HistoryChoice? = null
        var merged = false
        val existing = newHistoryCode()
        compose.setContent {
            VxTheme {
                if (review) {
                    HistoryRecoveryResults(choices, {}, {}, combine = { choice, supplied ->
                        chosen = choice
                        merged = confirmedHistoryCode(existing, supplied)
                    }) { fail("Combine must never submit a replacement") }
                } else Column { HistoryDailyRecovery(daily, true) { request = it } }
            }
        }
        compose.onNodeWithText("Check latest backup").performClick()
        compose.runOnIdle { assertEquals(listOf(newest), request?.copies) }
        compose.onNodeWithText("Check all 2 daily backups").performClick()
        compose.runOnIdle { assertEquals(listOf(newest, previous), request?.copies); review = true }
        compose.onNodeWithText("Private daily body").assertDoesNotExist()
        compose.onNodeWithText("Combine copy 1").assertDoesNotExist()
        compose.onNodeWithText("Combine copy 2").performScrollTo().performClick()
        val field = compose.onNode(hasSetTextAction() and hasText("Current local archive code"))
        field.performScrollTo().performTextReplacement("z".repeat(64))
        compose.onNodeWithText("Combine now").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertNull(chosen) }
        compose.onNodeWithText("Combine copy 2").performScrollTo().performClick()
        compose.onNodeWithText("Combine now").assertIsNotEnabled()
        field.performScrollTo().performTextReplacement(existing.uppercase().chunked(8).joinToString("-"))
        compose.onNodeWithText("Combine now").performClick()
        compose.runOnIdle { assertSame(choices.last(), chosen); assertTrue(merged) }
    }

    @Test fun includingARestoredArchiveIsExplicitAndCannotOutliveTheSelection() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MessengerApplication
        val request = HistorySelection("@archive:chat.example", HistoryAction.Schedule,
            Uri.parse("content://documents.test/tree/fixture"), store = UUID.randomUUID().toString())
        var available by mutableStateOf(false)
        compose.setContent {
            MaterialTheme { HistoryScheduleSetup(app.repository, request, available) {} }
        }
        val option = compose.onNodeWithText("Include this phone’s restored archive")
        val field = compose.onNode(hasSetTextAction() and hasText("Existing archive code"))
        val warning = compose.onNodeWithText("Use the 64-character code from the existing archive.", substring = true)
        option.assertDoesNotExist()
        compose.runOnIdle { available = true }
        option.performScrollTo().assertIsOff()
        field.assertDoesNotExist()
        option.performClick().assertIsOn()
        field.performScrollTo().performTextReplacement("x".repeat(64))
        warning.assertExists()
        option.performScrollTo().performClick().assertIsOff()
        field.assertDoesNotExist()
        option.performClick().assertIsOn()
        warning.assertDoesNotExist()
        field.performScrollTo().performTextReplacement(newHistoryCode())
        compose.runOnIdle { available = false }
        option.assertDoesNotExist()
        field.assertDoesNotExist()
        compose.runOnIdle { available = true }
        option.assertIsOff()
        compose.onNodeWithText("I saved the code").performScrollTo().performClick()
        compose.onNodeWithText("Enable daily backups").assertIsNotEnabled()
    }

    @Test fun scheduleIsEncryptedWithTheCurrentSignInAndCannotBeReplayedAfterSignOut() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "history-" + UUID.randomUUID()
        val owner = "@archive:chat.example"
        val sessions = MessengerSessionStore(context, namespace)
        val record = sessions.newSession(Session(accessToken = "synthetic", refreshToken = null,
            userId = owner, deviceId = "fixture", homeserverUrl = "https://chat.example",
            oauthData = null, slidingSyncVersion = SlidingSyncVersion.NATIVE))
        val oldPlan = HistoryPlan(UUID.randomUUID(), owner, "content://documents.test/tree/hidden", newHistoryCode())
        val source = ScheduledArchive(newHistoryCode(), ByteArray(32) { it.toByte() })
        val plan = HistoryPlan(UUID.randomUUID(), owner, oldPlan.folder, newHistoryCode(), archive = source)
        try {
            sessions.write(record)
            val directory = sessions.sdkDirectory(record)
            val store = HistoryPlanStore(context, record.storeId, namespace)
            assertNull(store.load())
            store.save(oldPlan)
            assertNull(checkNotNull(store.load()).archive)
            store.save(plan)
            val file = directory.resolve("history-plan.gcm")
            val blob = file.readBytes()
            val disk = blob.decodeToString()
            assertFalse(disk.contains(plan.folder))
            assertFalse(disk.contains(plan.owner))
            assertFalse(disk.contains(plan.code))
            assertFalse(disk.contains(source.code))
            val loaded = checkNotNull(HistoryPlanStore(context, record.storeId, namespace).load())
            assertTrue(loaded.matches(plan.job, owner))
            assertFalse(loaded.matches(oldPlan.job, owner))
            val restored = checkNotNull(loaded.archive)
            assertTrue(confirmedHistoryCode(source.code, restored.code))
            assertTrue(restored.matches(source.digest))
            assertTrue(confirmedHistoryCode(plan.code, loaded.code))
            store.save(plan)
            assertFalse(file.readBytes().contentEquals(blob))
            val other = UUID.randomUUID().toString()
            val otherDir = directory.parentFile!!.resolve(other)
            assertTrue(otherDir.mkdirs())
            otherDir.resolve(file.name).writeBytes(blob)
            assertTrue(runCatching { HistoryPlanStore(context, other, namespace).load() }.isFailure)
            file.writeBytes(blob.clone().also { it[15] = (it[15].toInt() xor 1).toByte() })
            assertTrue(runCatching { store.load() }.isFailure)
            store.clear()
            assertNull(store.load())
            store.save(plan)
            sessions.clear()
            assertFalse(file.exists())
            assertNull(store.load())
            // Even if a stale copy were put back under the old path, the retired key is gone.
            sessions.write(record)
            sessions.sdkDirectory(record)
            file.writeBytes(blob)
            assertTrue(runCatching { store.load() }.isFailure)
        } finally {
            record.storeKey.fill(0)
            sessions.clear()
        }
    }
}
