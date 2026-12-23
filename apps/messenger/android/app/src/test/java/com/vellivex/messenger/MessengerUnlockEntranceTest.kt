package com.vellivex.messenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerUnlockEntranceTest {
    @Test fun theWholeMarkMeetsBeforeAnyOfTheScreenIsRevealed() {
        assertEquals(840, UnlockDurationMillis)
        val start = unlockMotion(0f)
        assertEquals(1f, start.approach, 0f)
        assertEquals(0f, start.markAlpha, 0f)
        assertEquals(UnlockMotion(0f, 0f, 1f, 0f, 1f, 1f), unlockMotion(.45f))
        var last = start
        for (millis in 1..UnlockDurationMillis) {
            val m = unlockMotion(millis.toFloat() / UnlockDurationMillis)
            assertTrue(m.approach <= last.approach && m.inset <= last.inset && m.opening >= last.opening)
            if (m.opening > 0f) {
                assertEquals(0f, m.approach, 0f)
                assertEquals(0f, m.insetAlpha, 0f)
                assertEquals(0f, m.light, 0f)
            }
            last = m
        }
        assertEquals(UnlockMotion(0f, 0f, 0f, 1f, 0f, 0f), last)
    }

    @Test fun callsReducedMotionAndBackgroundSkipTheEffect() {
        assertTrue(playUnlockMotion(true, true, false, false, false))
        assertFalse(playUnlockMotion(false, true, false, false, false))
        assertFalse(playUnlockMotion(true, false, false, false, false))
        assertFalse(playUnlockMotion(true, true, true, false, false))
        assertFalse(playUnlockMotion(true, true, false, true, false))
        assertFalse(playUnlockMotion(true, true, false, false, true))
    }
}
