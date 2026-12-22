package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class MessengerQuietHoursTest {
    private fun QuietHours.at(instant: String, zone: String = "UTC") =
        active(Instant.parse(instant).toEpochMilli(), ZoneId.of(zone))

    @Test fun weekdaysOwnTheFollowingMorningButNotMondayMorning() {
        val schedule = QuietHours(days = QuietHours.WEEKDAYS)
        assertFalse(schedule.at("2026-12-21T05:00:00Z"))
        assertFalse(schedule.at("2026-12-21T21:59:59Z"))
        assertTrue(schedule.at("2026-12-21T22:00:00Z"))
        assertTrue(schedule.at("2026-12-26T06:59:59Z"))
        assertFalse(schedule.at("2026-12-26T07:00:00Z"))
        assertFalse(schedule.at("2026-12-26T23:00:00Z"))
    }

    @Test fun daytimeAndSundayOvernightUseTheLocalZone() {
        val schedule = QuietHours(540, 1020, 1)
        assertTrue(schedule.at("2026-12-21T09:00:00Z"))
        assertFalse(schedule.at("2026-12-21T17:00:00Z"))
        assertFalse(schedule.at("2026-12-22T09:00:00Z"))
        assertFalse(schedule.at("2026-12-21T09:00:00Z", "America/New_York"))
        assertTrue(QuietHours(days = 64).at("2026-12-21T06:00:00Z"))
    }

    @Test fun repeatedAndSkippedHoursFollowWallTime() {
        val repeated = QuietHours(60, 120, 64)
        assertTrue(repeated.at("2026-10-25T00:30:00Z", "Europe/London"))
        assertTrue(repeated.at("2026-10-25T01:30:00Z", "Europe/London"))
        assertFalse(repeated.at("2026-03-29T01:30:00Z", "Europe/London"))
    }

    @Test fun malformedOrEmptySchedulesCannotSilentlyEnableAlerts() {
        val custom = QuietHours(0, 1, 36, true)
        assertEquals(custom, QuietHours.decode(custom.encode()))
        for (raw in listOf("", "1/0/1/0/true", "1/0/1440/4/false", "1/1/1/5/false", "1/1/4/128/true",
            "1/1/4/1/yes", "2/12/3/45/true", "1/0/1/36/false/false")) {
            assertTrue(runCatching { QuietHours.decode(raw) }.isFailure)
        }
    }
}
