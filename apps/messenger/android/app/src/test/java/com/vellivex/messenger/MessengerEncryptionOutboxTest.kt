// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.util.UUID
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class MessengerEncryptionOutboxTest {
    private val queued = ScheduledText(UUID.randomUUID(), "!room:test", 500L, "Private text", "audience", null,
        0, sharedTimerId = "$" + "timer", waitingForEncryption = true)

    @Test fun onlyAnUnchangedPendingMessageCanSendWithinItsOriginalWindow() {
        val limit = 500L + SCHEDULE_MAX_AGE
        assertEquals(ScheduleAction.Send, queued.action(limit - 1, true, 0L, queued.sharedTimerId))
        assertEquals(ScheduleAction.Hold, queued.action(limit, true, 0L, queued.sharedTimerId))
        assertEquals(ScheduleAction.Hold, queued.action(499L, true, 0L, queued.sharedTimerId))
        assertEquals(ScheduleAction.Hold, queued.action(501L, false, 0L, queued.sharedTimerId))
        assertEquals(ScheduleAction.Hold, queued.action(501L, true, 1000L, queued.sharedTimerId))
        assertEquals(ScheduleAction.Hold, queued.action(501L, true, 0L, null))
        assertFalse(queued.canReschedule(501L))
        assertFalse(replaceScheduledTime(listOf(queued), queued, 900L, 501L, { fail("requeued") }, { fail("saved") }))
        for (status in listOf(OutboxStatus.Unconfirmed, OutboxStatus.Held))
            assertEquals(ScheduleAction.Stop, queued.copy(status = status).action(501L, true, 0L, queued.sharedTimerId))
    }

    @Test fun encryptedStorageKeepsWaitingSeparateFromOlderSchedulesAndRejectsMixedStates() {
        val old = queued.copy(waitingForEncryption = false)
        val legacy = JSONArray(packScheduled(listOf(old)).decodeToString())
        legacy.getJSONObject(0).remove("waitingForEncryption")
        assertEquals(listOf(old), unpackScheduled(legacy.toString().encodeToByteArray()))
        for (status in OutboxStatus.entries) {
            val row = queued.copy(status = status)
            assertEquals(listOf(row), unpackScheduled(packScheduled(listOf(row))))
        }
        val pending = JSONArray(packScheduled(listOf(queued)).decodeToString())
        assertNotEquals(OutboxStatus.Pending.name, pending.getJSONObject(0).getString("status"))
        for (value in listOf(false, "true", 1)) {
            pending.getJSONObject(0).put("waitingForEncryption", value)
            assertTrue(runCatching { unpackScheduled(pending.toString().encodeToByteArray()) }.isFailure)
        }
        assertThrows(IllegalArgumentException::class.java) { queued.copy(expiry = ChatExpiry.Hour) }
        assertThrows(IllegalArgumentException::class.java) { queued.copy(defaultDuration = 1000L) }
        assertFalse(queued.toString().contains(queued.body))
    }

    @Test fun uncertainOrHeldEntriesTakePrecedenceInVisibleQueue() {
        assertNull(encryptionQueueLabel(emptyList()))
        assertTrue(requireNotNull(encryptionQueueLabel(List(2) { OutboxStatus.Pending })).contains("2"))
        assertTrue(requireNotNull(encryptionQueueLabel(listOf(OutboxStatus.Pending, OutboxStatus.Held))).contains("paused"))
        assertTrue(requireNotNull(encryptionQueueLabel(OutboxStatus.entries)).contains("unconfirmed"))
    }
}
