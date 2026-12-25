// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class VGuardIndicatorsTest {
    private val data get() = File("src/main/assets/" + VGuardIndicators.FILE).readBytes()

    @Test fun referenceIsIntactAndUnambiguous() {
        val rules = VGuardIndicators.load(data)
        assertEquals(615, rules.packages.size)
        assertEquals(473, rules.fingerprints.size)
        assertTrue(rules.fingerprints.all { it.matches(Regex("[0-9A-F]{40}")) })
        assertTrue(rules.packages.all { vGuardAppId(it) == it })
        assertFalse("com.vellivex.messenger.alpha" in rules.packages)
    }

    @Test fun rejectCorruptedReference() {
        val bytes = data
        bytes[9] = 0
        assertTrue(runCatching { VGuardIndicators.load(bytes) }.isFailure)
        assertTrue(runCatching { VGuardIndicators.load(byteArrayOf()) }.isFailure)
    }

    @Test fun distinguishUnknownAndNegative() {
        fun result(n: Int) = VGuardIndicators.results(setOf("org.example.app"), setOf("org.example"), emptySet(), n).single()
        assertEquals(VGuardStatus.OK, result(1).status)
        assertEquals(VGuardStatus.UNKNOWN, result(0).status)
        assertEquals(VGuardStatus.UNKNOWN, VGuardIndicators.results(emptySet(),emptySet(),emptySet(),0).single().status)
    }

    @Test fun alertEvenIfSignaturesAreMissingOrNameWasChanged() {
        val names = setOf("test.a", "test.b")
        val match = VGuardIndicators.results(names, setOf("test.a"), setOf("test.b", "hidden.app"), 1)
        assertEquals(listOf(VGuardStatus.REVIEW, VGuardStatus.UNKNOWN), match.map { it.status })
        assertTrue("test.a · app ID" in match.first().detail)
        assertTrue("test.b · signing record" in match.first().detail)
        assertFalse("hidden.app" in match.first().detail)
        assertFalse("test.a" in match.toString())
        val both = VGuardIndicators.results(names, names, names, 2).single()
        assertTrue("ID and signing record" in both.detail)
        assertTrue("does not confirm" in both.detail)
    }

    @Test fun boundedDisplayAndNoControlCodes() {
        val names = (1..20).map { "app.$it" }.toSet() + "a\nbad"
        val row = VGuardIndicators.results(names, names, emptySet(), names.size).single()
        assertTrue("9 more" in row.detail)
        assertFalse("\nbad" in row.detail)
    }
}
