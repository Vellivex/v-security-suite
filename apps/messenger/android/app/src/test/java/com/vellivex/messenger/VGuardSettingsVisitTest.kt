// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.provider.Settings
import org.junit.Assert.*
import org.junit.Test

class VGuardSettingsVisitTest {
    private val first = Settings.ACTION_ACCESSIBILITY_SETTINGS
    private val second = Settings.ACTION_WIFI_SETTINGS
    private val grant = VGuardVisitGrant("one","local",10000L)
    private val steps = checkNotNull(VGuardSettingsSteps.start(listOf(first,second).map {
        VGuardFinding("test", "private", VGuardStatus.REVIEW, "private result", it)
    }, first))
    private val trip = checkNotNull(VGuardSettingsVisit.begin(grant, steps, 1200L))

    @Test fun oneUnlockOnlyWhenReturningToTheApp() {
        assertTrue(trip.retainOnPause())
        assertNull(trip.finish())
        assertNull(trip.next(second))
        val returned = checkNotNull(trip.returned())
        assertTrue(returned.visibleBeforeUnlock())
        assertFalse(returned.retainOnPause())
        assertNull(returned.returned())
        assertNull(returned.next("unknown"))
        val after = checkNotNull(returned.next(second)?.returned())
        assertTrue(after.visibleBeforeUnlock())
        assertEquals(setOf(first,second),after.steps.visited)
        val end = checkNotNull(after.finish())
        assertFalse(end.visibleBeforeUnlock())
        assertFalse(end.retainOnPause())
        assertNull(end.next(first))
        assertNull(end.returned())
    }

    @Test fun noNewTimeOnRepeats() {
        var stage = trip
        repeat(40) { stage = checkNotNull(stage.returned()?.next(second)) }
        assertTrue(stage.accepts(grant,601199L,2000L))
        assertFalse(stage.accepts(grant,601200L,2000L))
        assertFalse(stage.accepts(grant,1199L,2000L))
    }

    @Test fun wrongAccountOrNewSessionCannotContinue() {
        for (stage in listOf(trip, trip.returned()!!, trip.returned()!!.finish()!!)) {
            assertFalse(stage.accepts(null,1200,999))
            assertFalse(stage.accepts(VGuardVisitGrant("two","local",10000),1200,999))
            assertFalse(stage.accepts(VGuardVisitGrant("one","other",10000),1200,999))
        }
    }

    @Test fun bothOriginalAndCurrentGrantMustRemainValid() {
        val ready = trip.returned()!!
        assertTrue(ready.accepts(grant,1200,9999))
        assertFalse(ready.accepts(VGuardVisitGrant("one","local",10001),1200,10000))
        assertFalse(ready.accepts(VGuardVisitGrant("one","local",9999),1200,9999))
        assertFalse(ready.accepts(grant,1200,10000))
    }

    @Test fun noImplicitActivationOrArbitraryActions() {
        assertNull(VGuardSettingsVisit.begin(grant,VGuardSettingsSteps(listOf("foreign"),setOf("foreign"),"foreign"),1200))
        assertNull(VGuardSettingsVisit.begin(VGuardVisitGrant("", "local",10000),steps,1200))
        assertNull(VGuardSettingsVisit.begin(VGuardVisitGrant("one", "",10000),steps,1200))
        assertNull(VGuardSettingsVisit.begin(grant,steps,-1))
    }
}
