package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

@RunWith(AndroidJUnit4::class)
class MessengerScheduledStorageTest {
    @Test fun encryptedScheduledStateIsDeviceSessionBoundAndClearsWithSignOut() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "queue-" + UUID.randomUUID()
        val sessions = MessengerSessionStore(context, namespace)
        val record = sessions.newSession(Session(accessToken = "synthetic", refreshToken = null,
            userId = "@test:example.test", deviceId = "QA", homeserverUrl = "https://example.test",
            oauthData = null, slidingSyncVersion = SlidingSyncVersion.NATIVE))
        val row = ScheduledText(UUID.randomUUID(), "!group:example.test", 1300L,
            "Synthetic future message", "recipient fingerprint", ChatExpiry.Week, 0)
        try {
            sessions.write(record)
            val dir = sessions.sdkDirectory(record)
            val queue = ScheduledStorage(context, namespace, record.storeId)
            // Neither a legacy file nor a recovery copy may feed the new inbox or workers.
            val marker = ByteArray(80) { (it + 1).toByte() }
            for (legacy in listOf("scheduled.gcm", "inbox-v1.gcm", "group-drafts-v1.gcm")) {
                dir.resolve(legacy).writeBytes(marker)
                dir.resolve(legacy + ".bak").writeBytes(marker)
            }
            assertTrue(sessions.loadInbox(record.storeId).folders.isEmpty())
            assertTrue(sessions.groupDrafts(record.storeId).isEmpty())
            assertTrue(queue.read().isEmpty())
            queue.write(listOf(row))
            val file = dir.resolve("scheduled45.gcm")
            val data = file.readBytes()
            assertFalse(data.decodeToString().contains(row.body))
            assertFalse(data.decodeToString().contains(row.room))
            assertEquals(listOf(row), ScheduledStorage(context, namespace, record.storeId).read())
            // Use the actual Keystore file with no signed-in network client. The
            // scheduler callback must see the previous record until it succeeds.
            var enqueued: ScheduledText? = null
            assertTrue(replaceScheduledTime(queue.read(), row, 4_500L, 1_000L, enqueue = {
                assertEquals(listOf(row), queue.read())
                enqueued = it
            }, save = queue::write))
            val reopened = ScheduledStorage(context, namespace, record.storeId)
            val updated = reopened.read().single()
            assertTrue(updated.id != row.id)
            assertEquals(enqueued, updated)
            assertEquals(row.copy(id = updated.id, whenMillis = 4_500L), updated)
            assertFalse(replaceScheduledTime(reopened.read(), row, 6_000L, 1_000L,
                enqueue = { fail("Old queue entry was scheduled") }, save = reopened::write))
            assertEquals(listOf(updated), reopened.read())
            assertEquals(ScheduleAction.Wait, updated.action(row.whenMillis, true, row.defaultDuration))
            assertEquals(ScheduleAction.Hold, updated.action(updated.whenMillis, false, row.defaultDuration))
            assertEquals(ScheduleAction.Hold, updated.action(updated.whenMillis, true, ChatExpiry.Week.millis))
            val replacement = file.readBytes()
            assertFalse(data.contentEquals(replacement))
            for (value in listOf(row.body, row.room, row.audience, updated.id.toString()))
                assertFalse(replacement.decodeToString().contains(value))

            val waiting = updated.copy(id = UUID.randomUUID(), expiry = null, defaultDuration = 0L,
                waitingForEncryption = true)
            val revision = ScheduledStorage.revisions.value
            reopened.write(listOf(updated, waiting))
            assertTrue(ScheduledStorage.revisions.value > revision)
            assertEquals(listOf(updated, waiting), queue.read())
            val waitingFile = file.readBytes().decodeToString()
            for (value in listOf(waiting.body, waiting.room, waiting.audience, waiting.id.toString(), "waitingForEncryption"))
                assertFalse(waitingFile.contains(value))
            queue.write(queue.read() - waiting)
            assertEquals(listOf(updated), reopened.read())

            val automatic = "Synthetic private folder"
            val settings = PersonalInbox().editFolder(null, "Manual", setOf(row.room))
                .editFolder(null, automatic, emptySet(), FolderRules(true, true, setOf(row.room)), 0)
            sessions.saveInbox(record.storeId, settings)
            val restored = MessengerSessionStore(context, namespace).loadInbox(record.storeId)
            assertEquals(settings, restored)
            assertEquals(listOf(automatic, "Manual"), restored.folderOrder)
            val local = dir.resolve("inbox45-v1.gcm").readBytes()
            assertFalse(local.decodeToString().contains(automatic))
            assertFalse(local.decodeToString().contains(row.room))
            for (legacy in listOf("scheduled.gcm", "inbox-v1.gcm", "group-drafts-v1.gcm")) {
                assertArrayEquals(marker, dir.resolve(legacy).readBytes())
                assertArrayEquals(marker, dir.resolve(legacy + ".bak").readBytes())
            }
            val other = UUID.randomUUID().toString()
            val otherDir = dir.parentFile!!.resolve(other)
            assertTrue(otherDir.mkdirs())
            otherDir.resolve("inbox45-v1.gcm").writeBytes(local)
            assertTrue(runCatching { sessions.loadInbox(other) }.isFailure)
            otherDir.resolve("scheduled45.gcm").writeBytes(data)
            assertTrue(runCatching { ScheduledStorage(context, namespace, other).read() }.isFailure)
            queue.write(listOf(row.copy(status = OutboxStatus.Unconfirmed)))
            assertEquals(OutboxStatus.Unconfirmed, queue.read().single().status)
            queue.write(emptyList())
            assertTrue(queue.read().isEmpty())
            file.writeBytes(data.also { it[15] = (it[15].toInt() xor 1).toByte() })
            assertTrue(runCatching { queue.read() }.isFailure)
            sessions.clear()
            assertFalse(dir.exists())
            assertFalse(otherDir.exists())
        } finally {
            record.storeKey.fill(0)
            sessions.clear()
        }
    }
}
