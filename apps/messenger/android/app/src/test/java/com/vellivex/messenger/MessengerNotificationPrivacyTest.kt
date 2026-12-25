// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.junit.Assert.assertEquals
import org.junit.Test

class MessengerNotificationPrivacyTest {
    private val now = 1_800_000_000_000L
    private val generic = MessageAlertExposure(false, 0L)

    @Test fun aRecordingCoverAlwaysWinsAndNeverExtendsADisappearingMessage() {
        for (hasText in listOf(false, true)) for (time in listOf(null, now, now + 1L)) {
            assertEquals(generic, messageAlertExposure(hasText, null, time, now, screenBlocked = true))
            for (timeout in listOf(0L, 1L, 42_000L, 86_400_000L)) {
                for (blocked in listOf(false, true)) {
                    assertEquals(MessageAlertExposure(false, timeout),
                        messageAlertExposure(hasText, timeout, time, now, blocked))
                }
            }
        }
        assertEquals(generic, messageAlertExposure(false, null, now, now, screenBlocked = false))
        assertEquals(generic, messageAlertExposure(true, -1L, now, now, screenBlocked = false))
    }

    @Test fun androidExpiryIsBoundedEvenForCardsWithoutQuickReply() {
        fun decision(stamp: Long?) = messageAlertExposure(true, null, stamp, now, screenBlocked = false)
        val maximum = MessageAlertExposure(true, 300_000L)
        assertEquals(maximum, decision(null))
        assertEquals(maximum, decision(now))
        assertEquals(maximum, decision(now + 30_000L))
        assertEquals(MessageAlertExposure(true, 123L), decision(now - 300_000L + 123L))
        assertEquals(MessageAlertExposure(true, 1L), decision(now - 300_000L + 1L))
        for (invalid in listOf(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, now + 30_001L, now - 300_000L))
            assertEquals(generic, decision(invalid))
        assertEquals(generic, messageAlertExposure(true, null, null, 0L, screenBlocked = false))
    }
}
