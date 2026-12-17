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
            assertTrue(queue.read().isEmpty())
            queue.write(listOf(row))
            val file = dir.resolve("scheduled.gcm")
            val data = file.readBytes()
            assertFalse(data.decodeToString().contains(row.body))
            assertFalse(data.decodeToString().contains(row.room))
            assertEquals(listOf(row), ScheduledStorage(context, namespace, record.storeId).read())
            val other = UUID.randomUUID().toString()
            val otherDir = dir.parentFile!!.resolve(other)
            assertTrue(otherDir.mkdirs())
            otherDir.resolve("scheduled.gcm").writeBytes(data)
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
