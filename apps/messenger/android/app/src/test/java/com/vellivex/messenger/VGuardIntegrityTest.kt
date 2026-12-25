// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import com.vellivex.messenger.VGuardIntegrity.Protection
import com.vellivex.messenger.VGuardIntegrity.State
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class VGuardIntegrityTest {
    private class Fake(
        var status: State = State.EMPTY,
        val use: (Boolean) -> Protection = { Protection.TEE },
    ) : VGuardIntegrity.Slot {
        var unavailable = false
        var stuck = false
        val actions = mutableListOf<String>()
        override fun state(): State {
            if (unavailable) throw IllegalStateException("private provider details")
            return status
        }
        override fun exercise(strongBox: Boolean): Protection {
            check(status == State.EMPTY)
            actions += if (strongBox) "strongbox" else "default"
            status = State.OCCUPIED
            return use(strongBox)
        }
        override fun clear() {
            actions += "clear"
            if (!stuck) status = State.EMPTY
        }
    }

    @Test fun localLevelsAreInformationalAndDoNotClaimBootVerification() {
        for (level in Protection.entries) {
            val slot = Fake { level }
            val row = VGuardIntegrity.measure(slot, level == Protection.STRONGBOX)
            assertEquals("keystore", row.id)
            assertEquals(if (level == Protection.UNKNOWN) VGuardStatus.UNKNOWN else VGuardStatus.INFO, row.status)
            assertEquals(State.EMPTY, slot.status)
            assertEquals(2, slot.actions.size)
            assertEquals("clear", slot.actions.last())
            if (level != Protection.UNKNOWN) assertTrue("cannot verify" in row.detail)
            if (level == Protection.SOFTWARE) assertTrue("software" in row.detail)
        }
        assertTrue("GrapheneOS" in VGuardIntegrity.auditorGuide)
        assertTrue("trusted" in VGuardIntegrity.auditorGuide)
    }

    @Test fun strongBoxFailureCleansUpBeforeRetryAndReportsTheActualTier() {
        val slot = Fake { strongBox ->
            if (strongBox) throw IllegalStateException("hidden")
            Protection.TEE
        }
        val result = VGuardIntegrity.measure(slot, true)
        assertEquals(listOf("strongbox", "clear", "default", "clear"), slot.actions)
        assertTrue("StrongBox test was unavailable" in result.detail)
        assertTrue("trusted execution environment" in result.detail)
        assertFalse("hidden" in result.detail)
    }

    @Test fun failureDoesNotExposeProviderDetailsOrLeaveTheSlotOccupied() {
        val slot = Fake { throw SecurityException("private provider details") }
        val result = VGuardIntegrity.measure(slot, false)
        assertEquals(VGuardStatus.UNKNOWN, result.status)
        assertFalse("private" in result.detail)
        assertEquals(State.EMPTY, slot.status)
    }

    @Test fun unknownOrLiveEntryIsNeverTouched() {
        for (slot in listOf(Fake(State.OCCUPIED), Fake().also { it.unavailable = true })) {
            assertEquals(VGuardStatus.UNKNOWN, VGuardIntegrity.measure(slot, true).status)
            assertTrue(slot.actions.isEmpty())
        }
    }

    @Test fun expiredTestFromInterruptedProcessIsRemovedBeforeUse() {
        val slot = Fake(State.EXPIRED_TEST)
        assertEquals(VGuardStatus.INFO, VGuardIntegrity.measure(slot, false).status)
        assertEquals(listOf("clear", "default", "clear"), slot.actions)
        assertEquals(State.EMPTY, slot.status)
    }

    @Test fun failedRemovalStopsRetryAndNeverClaimsSuccess() {
        val first = Fake { throw SecurityException() }.apply { stuck = true }
        val second = Fake().apply { stuck = true }
        for (slot in listOf(first, second)) {
            val result = VGuardIntegrity.measure(slot, true)
            assertEquals(listOf("strongbox", "clear"), slot.actions)
            assertEquals(VGuardStatus.UNKNOWN, result.status)
            assertTrue("removal" in result.detail)
        }
    }

    @Test fun cancellationIsRethrownAfterCleanup() {
        val slot = Fake { throw CancellationException() }
        assertThrows(CancellationException::class.java) { VGuardIntegrity.measure(slot, true) }
        assertEquals(listOf("strongbox", "clear"), slot.actions)
        assertEquals(State.EMPTY, slot.status)
    }

    @Test fun simultaneousManualScansDoNotTouchEachOthersKeys() {
        val workers = Executors.newFixedThreadPool(2)
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val slot = Fake {
            first.countDown()
            check(second.await(5, TimeUnit.SECONDS))
            Protection.TEE
        }
        try {
            val a = workers.submit<VGuardFinding> { VGuardIntegrity.measure(slot, false) }
            assertTrue(first.await(5, TimeUnit.SECONDS))
            val b = workers.submit<VGuardFinding> {
                second.countDown()
                VGuardIntegrity.measure(slot, false)
            }
            assertEquals(VGuardStatus.INFO, a.get(5, TimeUnit.SECONDS).status)
            assertEquals(VGuardStatus.INFO, b.get(5, TimeUnit.SECONDS).status)
            assertEquals(listOf("default", "clear", "default", "clear"), slot.actions)
        } finally {
            second.countDown()
            workers.shutdownNow()
        }
    }
}
