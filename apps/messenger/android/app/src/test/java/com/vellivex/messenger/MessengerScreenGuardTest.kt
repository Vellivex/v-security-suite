// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerScreenGuardTest {
    private val seen = RecordingVisibility.Visible
    private val clear = RecordingVisibility.NotVisible
    private val unknown = RecordingVisibility.Unknown

    @Test fun legacyAndroidNeverPretendsToHaveObservedTheScreen() {
        val watch = RecordingWatch(false) { fail() }
        watch.subscribe { fail() }.update(clear)
        assertEquals(RecordingVisibility.Unsupported, watch.status)
        assertFalse(watch.blocked)
        assertFalse(watch.requestReturn(true))
    }

    @Test fun registrationFailureLeavesNormalPlatformProtectionsInPlace() {
        val watch = RecordingWatch(true) { fail() }
        watch.subscribe { fail() }
        assertEquals(unknown, watch.status)
        assertFalse(watch.blocked)
    }

    @Test fun recordingStopsMediaOnceAndDoesNotAutoUnlock() {
        var stops = 0
        var covers = 0
        val watch = RecordingWatch(true) { stops++ }
        val first = watch.subscribe { covers++ }
        first.update(clear)
        repeat(3) { first.update(seen) }
        assertTrue(watch.blocked)
        assertEquals(1, stops)
        assertEquals(1, covers)
        assertFalse(watch.requestReturn(true))
        first.update(clear)
        assertTrue(watch.blocked)
        assertFalse(watch.requestReturn(false))
        assertTrue(watch.requestReturn(true))
        assertFalse(watch.blocked)
        assertFalse(watch.requestReturn(true))
        first.update(seen)
        assertEquals(2, stops)
        assertEquals(2, covers)
    }

    @Test fun directAndRingingWindowsMustBothReportClear() {
        val watch = RecordingWatch(true) {}
        var covered = 0
        val main = watch.subscribe { covered++ }
        val ring = watch.subscribe { covered++ }
        main.update(clear)
        ring.update(seen)
        assertEquals(2, covered)
        assertFalse(watch.requestReturn(true))
        main.update(seen)
        ring.update(clear)
        assertFalse(watch.requestReturn(true))
        main.update(unknown)
        assertFalse(watch.requestReturn(true))
        main.update(clear)
        assertTrue(watch.requestReturn(true))
    }

    @Test fun rotationCannotDismissIncidentAndStaleCallbacksAreIgnored() {
        val watch = RecordingWatch(true) {}
        val old = watch.subscribe {}
        old.update(seen)
        old.detach()
        old.update(clear)
        assertEquals(unknown, watch.status)
        assertFalse(watch.requestReturn(true))
        var covers = 0
        val current = watch.subscribe { covers++ }
        assertEquals(1, covers)
        assertFalse(watch.requestReturn(true))
        current.update(clear)
        assertTrue(watch.requestReturn(true))
        old.update(seen)
        assertFalse(watch.blocked)
    }

    @Test fun anInconclusiveStatusAfterDetectionKeepsTheCoverUp() {
        val watch = RecordingWatch(true) {}
        val main = watch.subscribe {}
        main.update(seen)
        main.update(unknown)
        assertTrue(watch.blocked)
        assertFalse(watch.requestReturn(true))
        val ring = watch.subscribe {}
        ring.update(clear)
        assertFalse(watch.requestReturn(true))
        main.detach()
        assertTrue(watch.blocked)
        assertTrue(watch.requestReturn(true))
    }
}
