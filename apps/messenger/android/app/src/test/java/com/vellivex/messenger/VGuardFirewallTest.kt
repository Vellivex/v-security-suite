// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class VGuardFirewallTest {
    private val now = 1_798_000_000_000L
    private val first = GuardAppIdentity(12001, "Example", setOf("example.one"), true, true, false, now)
    private val shared = GuardAppIdentity(12002, "Pair", setOf("example.two", "example.linked"), true, true, true, now)
    private val system = GuardAppIdentity(1000, "System", setOf("example.default"), true, false, true, now)
    private val tool = GuardAppIdentity(12003, "Keyboard", setOf("example.essential"), true, true, true, now)
    private val offline = GuardAppIdentity(12004, "Other", setOf("example.misc"), false, true, false, now)
    private val apps = listOf(first, shared, system, tool, offline)

    @Test fun draftSkipsRecognisedEssentialSharedOfflineAndSystemApps() {
        assertEquals(first.packages, VGuardFirewall.proposal(apps))
        assertTrue(VGuardFirewall.proposal(apps.drop(1)).isEmpty())
        assertTrue(VGuardFirewall.proposal(emptyList()).isEmpty())
        assertTrue(first.proposed())
        assertFalse(shared.proposed())
        assertFalse(tool.proposed())
        assertFalse(system.proposed())
        assertFalse(offline.proposed())
    }

    @Test fun bulkProposalRequiresAllEligibilityInputs() {
        for (internet in listOf(true, false)) for (download in listOf(true, false))
            for (manual in listOf(true, false)) for (identified in listOf(true, false)) {
                val row = GuardAppIdentity(12005,"Example",if (identified) first.packages else emptySet(),
                    internet,download,manual,now)
                assertEquals(identified && internet && download && !manual, row.proposed())
            }
    }

    @Test fun missingAndPartialIdentitiesNeverExpandOnRefresh() {
        val old = setOf("example.unknown", "example.linked", "example.one")
        assertEquals(first.packages, VGuardFirewall.complete(apps, old))
        assertEquals(first.packages + shared.packages, VGuardFirewall.complete(apps, old + "example.two"))
        assertTrue(VGuardFirewall.complete(emptyList(), old).isEmpty())
        assertTrue(VGuardFirewall.complete(apps, emptySet()).isEmpty())
        assertTrue(VGuardFirewall.complete(apps, shared.packages.drop(1).toSet()).isEmpty())
    }

    @Test fun packageSearchAndFiltersAreIndependentOfSelection() {
        assertTrue(first.matches("EXAMPLE"))
        assertTrue(shared.matches("linked"))
        assertFalse(first.matches("linked"))
        fun show(filter: GuardFilter) = apps.filter { VGuardFirewall.visible(it, filter, shared.packages, now - 1, now) }
        assertEquals(apps, show(GuardFilter.All))
        assertEquals(apps.dropLast(1), show(GuardFilter.Internet))
        assertEquals(apps.dropLast(1), show(GuardFilter.Recent))
        assertEquals(listOf(shared), show(GuardFilter.Selected))
    }

    @Test fun installationWindowNeverInfersUnknownOrFutureDates() {
        assertTrue(first.isNew(now - 1, now))
        assertFalse(first.isNew(now, now))
        assertFalse(first.isNew(now - 5, now - 1))
        assertFalse(first.isNew(0, now))
        assertFalse(offline.isNew(now - 1, now))
        assertEquals(now - VGuardFirewall.WEEK, VGuardFirewall.reviewSince(0L, now))
        assertEquals(now - VGuardFirewall.WEEK, VGuardFirewall.reviewSince(now + 1L, now))
        assertEquals(now - 20L, VGuardFirewall.reviewSince(now - 20L, now))
    }

    @Test fun interruptedProtectionRequiresExplicitStartMarkerAndInactiveState() {
        for (state in listOf("OFF","ERROR","UNKNOWN","")) {
            assertTrue(VGuardFirewall.interrupted(true,state))
            assertFalse(VGuardFirewall.interrupted(false,state))
            assertTrue("interrupted" in VGuardFirewall.alertText(state,true,2,20L,500L))
            assertFalse("500" in VGuardFirewall.alertText(state,true,2,20L,500L))
        }
        assertFalse(VGuardFirewall.interrupted(true,"ACTIVE"))
        assertTrue(VGuardFirewall.interrupted(true,"STARTING"))
        assertTrue("unconfirmed" in VGuardFirewall.alertText("STARTING",true,2,20L,500L))
        assertTrue("500 bytes" in VGuardFirewall.alertText("ACTIVE",true,2,20L,500L))
        assertFalse("500" in VGuardFirewall.alertText("ACTIVE", false,2,20L,500L))
        assertFalse("500" in VGuardFirewall.alertText("ACTIVE", true,0,20L,500L))
    }

    @Test fun meterResetsAndUnsupportedCountsNeverLookLikeAnIdlePhone() {
        assertEquals(0L to 10L, GuardTraffic(50L,20L).since(GuardTraffic(50L,10L)))
        assertEquals(null to 10L, GuardTraffic(1L,20L).since(GuardTraffic(50L,10L)))
        assertEquals(100L to null, GuardTraffic(150L,-1L).since(GuardTraffic(50L,10L)))
        assertEquals(null to null, GuardTraffic(1L,10L).since(GuardTraffic(-1L,-1L)))
        assertEquals(Long.MAX_VALUE to 0L, GuardTraffic(Long.MAX_VALUE,0).since(GuardTraffic(0L,0L)))
    }

    @Test fun untrustedNamesAreBoundedAndNeverEnterAlerts() {
        assertEquals("Test", VGuardFirewall.label("T\u202Ees\nt\u0000"))
        assertEquals(80, VGuardFirewall.label("a".repeat(8000)).length)
        assertFalse("example" in VGuardFirewall.genericAlert("example.one"))
        assertFalse("example" in first.toString())
    }
}
