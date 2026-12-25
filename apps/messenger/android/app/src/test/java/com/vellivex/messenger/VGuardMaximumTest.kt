// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class VGuardMaximumTest {
    private val own = SafetyDevice("LOCAL", "private label",true,null)
    private val other = SafetyDevice("SECOND", "second",false,null)

    @Test fun singleExactPhoneRequired() {
        assertEquals(MaximumStatus.Active, MaximumPolicy.singlePhone(listOf(own), "LOCAL"))
        assertEquals(MaximumStatus.Unknown, MaximumPolicy.singlePhone(listOf(own), "SECOND"))
        assertEquals(MaximumStatus.Unknown, MaximumPolicy.singlePhone(listOf(other), "SECOND"))
        assertEquals(MaximumStatus.Unknown, MaximumPolicy.singlePhone(listOf(own), ""))
        assertEquals(MaximumStatus.Unknown, MaximumPolicy.singlePhone(emptyList(), "LOCAL"))
    }

    @Test fun newAndDuplicateDevicesPauseProtection() {
        for (phones in listOf(listOf(own,own), listOf(own,other), listOf(other,own),listOf(other,other)))
            assertEquals(MaximumStatus.ExtraDevice, MaximumPolicy.singlePhone(phones,"LOCAL"))
    }

    @Test fun noImplicitUpgradeOrSilentDowngrade() {
        val states = MaximumStatus.entries.toList() + null
        for (mask in 0..31) for (state in states) for (age in listOf(-1L, 0L, 1L, 299999L, 300000L, Long.MAX_VALUE)) {
            val selected = mask and 1 != 0
            val current = mask and 2 != 0
            val locked = mask and 4 != 0
            val stopped = mask and 8 != 0
            val same = mask and 16 != 0
            val result = MaximumPolicy.evaluate(selected, current, locked, stopped, same, age, state)
            assertEquals(!selected,result == MaximumStatus.Off)
            assertEquals(selected && current && locked && !stopped && same && age in 0L..299999L &&
                state == MaximumStatus.Active, result == MaximumStatus.Active)
        }
    }

    @Test fun diagnosticPriority() {
        assertEquals(MaximumStatus.Access, MaximumPolicy.evaluate(true,false,false,true,false,0,null))
        assertEquals(MaximumStatus.Lock, MaximumPolicy.evaluate(true,true,false,true,false,0,null))
        assertEquals(MaximumStatus.Interrupted, MaximumPolicy.evaluate(true,true,true,true,false,0,null))
        assertEquals(MaximumStatus.Unchecked, MaximumPolicy.evaluate(true,true,true,false,false,0,MaximumStatus.Active))
        assertEquals(MaximumStatus.ExtraDevice, MaximumPolicy.evaluate(true,true,true,false,true,400000,MaximumStatus.ExtraDevice))
        assertEquals(MaximumStatus.Unknown, MaximumPolicy.evaluate(true,true,true,false,true,0,null))
    }

    @Test fun resultsCarryNoDeviceDetails() {
        assertTrue(MaximumPolicy.REFRESH_MS < MaximumPolicy.FRESH_MS)
        assertTrue(MaximumPolicy.RETRY_MS in 1..MaximumPolicy.REFRESH_MS)
        for (item in MaximumStatus.entries) {
            assertFalse(item.label.contains(own.id))
            assertFalse(item.label.contains(own.name))
        }
    }
}
