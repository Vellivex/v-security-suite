// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.time.LocalDate
import java.util.concurrent.CancellationException

class VGuardFeedTest {
    private val raw = File("src/main/assets/" + VGuardFeed.FILE).readBytes()
    private val body get() = raw.copyOfRange(raw.indexOf(10.toByte()) + 1, raw.size)
    private val day = LocalDate.parse("2026-12-25")

    @Test fun signedListMergesTheReviewedPublicRecords() {
        val signed = VGuardFeed.verify(raw)
        val baseline = VGuardIndicators.load(File("src/main/assets/" + VGuardIndicators.FILE).readBytes())
        assertEquals(baseline.packages, signed.rules.packages)
        assertEquals(baseline.fingerprints, signed.rules.fingerprints)
        assertEquals(1429, signed.domains.size)
        assertEquals(2026122501L, signed.serial)
        assertEquals(day.minusDays(66), signed.observed)
        assertEquals(day.plusDays(90), signed.expires)
        assertEquals("dfb7202d5bc45fa79aa88f544fcd9b467b9dd2dbc1b580c20e723a09e65451e3", VGuardFeed.sha(raw))
    }

    @Test fun rejectTamperingInEverySectionAndTruncation() {
        val indexes = listOf(0, 30, raw.indexOf(10.toByte()) + 1, 294, 25118, raw.size-2)
        indexes.forEach { at ->
            val copy = raw.clone()
            copy[at] = (copy[at].toInt() xor 1).toByte()
            assertTrue(runCatching { VGuardFeed.verify(copy) }.isFailure)
        }
        for (b in listOf(raw.copyOf(raw.size - 1), raw + 10.toByte(), ByteArray(0),
            ByteArray(VGuardFeed.LIMIT + 1), body)) {
            assertTrue(runCatching { VGuardFeed.verify(b) }.isFailure)
        }
    }

    @Test fun faultBoundariesInsideAuthenticatedBody() {
        val src = body.toString(Charsets.US_ASCII)
        val p = src.lineSequence().first { it.startsWith("P ") }
        val c = src.lineSequence().first { it.startsWith("C ") }
        for (mutation in listOf(src.replaceFirst(p, p + "\n" + p), src.replaceFirst(p, "P app.unsafe\u202e"),
            src.replaceFirst(p,"P https://example.org"), src.replaceFirst(p,c),
            src.replaceFirst(c,"C bad"), src.replaceFirst("Echap CC-BY-4.0","uncredited"),
            src.replace("2027-03-25","2027-03-26"), src.replace("2026-10-20","2027-01-01"),
            src.replace("2026122501","2026122500"), src.replaceFirst("\n","\r\n"), src + "D bad\n",
            src.lineSequence().filterNot { it.startsWith("C ") }.joinToString("\n"))) {
            assertTrue(runCatching { VGuardFeed.parseVerified(mutation.toByteArray()) }.isFailure)
        }
    }

    @Test fun newerVersionOnlyAndNoFutureOrExpiredUpdate() {
        val old = VGuardFeed.verify(raw)
        fun sample(serial: Long, hash: String = "sample", observed: LocalDate = day) =
            VGuardReference(serial, day, day.plusDays(90), observed, hash, old.rules, old.domains)
        val next = sample(old.serial + 1)
        assertTrue(VGuardFeed.canReplace(old, old, day))
        assertTrue(VGuardFeed.canReplace(old, next, day))
        assertFalse(VGuardFeed.canReplace(next, old, day))
        assertFalse(VGuardFeed.canReplace(old, sample(old.serial), day))
        assertFalse(VGuardFeed.canReplace(old, sample(next.serial, observed = old.observed.minusDays(1)), day))
        assertFalse(VGuardFeed.canReplace(old, next, day.minusDays(1)))
        assertTrue(VGuardFeed.canReplace(old, next, day.plusDays(89)))
        assertFalse(VGuardFeed.canReplace(old, next, day.plusDays(90)))
    }

    @Test fun domainChecksAreBareAsciiExactAndCaseInsensitive() {
        val initial = VGuardFeed.verify(raw)
        val hash = requireNotNull(VGuardFeed.hostHash("example.org"))
        assertEquals("bfabc37432958b063360d3ad6461c9c4735ae7f8edd46592a5e0f01452b2e4b5", hash)
        val test = VGuardReference(1, day, day.plusDays(1), day, "demo", initial.rules, setOf(hash))
        assertEquals(true, test.domain("Example.ORG."))
        for (d in listOf("a.example.org", "example.org.example.com", "notexample.org")) {
            assertEquals(false, test.domain(d))
        }
        for (d in listOf("http://example.org", "example.org?q", "user@example.org", "example.org:443",
            "example.org\n", "a..b", "example.org..", "127.0.0.1", "[::1]", "192.0.2.1",
            ".example.org", "exämple.org", "exa\u200bmple.org", "example。org", "a".repeat(64)+".com",
            "1", "example.org/", "example.-org", "-fake.org", "example.org-")) {
            assertNull(test.domain(d))
        }
    }

    @Test fun strictResponsePolicyAndBoundedRead() {
        assertArrayEquals(raw, VGuardFeed.read(ByteArrayInputStream(raw)))
        val limit = VGuardFeed.LIMIT
        assertEquals(limit, VGuardFeed.read(ByteArray(limit).inputStream()).size)
        assertTrue(runCatching { VGuardFeed.read(ByteArray(limit+1).inputStream()) }.isFailure)
        assertTrue(VGuardUpdates.validResponse(200, -1, null))
        assertTrue(VGuardUpdates.validResponse(200, limit.toLong(), "identity"))
        assertFalse(VGuardUpdates.validResponse(200, limit + 1L, null))
        assertFalse(VGuardUpdates.validResponse(200, 0, null))
        assertFalse(VGuardUpdates.validResponse(200, 500, "gzip"))
        for (code in listOf(201, 204, 301, 302, 307, 404, 429, 500)) assertFalse(VGuardUpdates.validResponse(code, 100, null))
        var calls = 0
        val result = runCatching { VGuardFeed.read(raw.inputStream()) { if (++calls == 2) throw CancellationException() } }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(2, calls)
    }

    @Test fun noAutomaticContactWithoutOptInAndDailyThrottle() {
        val now = 2_000_000_000_000L
        assertFalse(VGuardUpdates.due(null, now))
        assertTrue(VGuardUpdates.due(0L, now))
        assertFalse(VGuardUpdates.due(now, now))
        assertFalse(VGuardUpdates.due(now-86_399_999L, now))
        assertTrue(VGuardUpdates.due(now-86_400_000L, now))
        assertFalse(VGuardUpdates.due(-1, now))
    }

    @Test fun unknownAccessAndRevocationStopEveryStage() {
        runBlocking {
            for (until in 0..3) {
                var checked = 0
                var requests = 0
                var installed = 0
                val value = runCatching {
                    VGuardUpdates.gated({ checked++ < until }, { requests++; raw },
                        { installed++; VGuardFeed.verify(it).serial })
                }
                assertEquals(if (until > 0) 1 else 0, requests)
                assertEquals(if (until > 1) 1 else 0, installed)
                assertEquals(until == 3, value.isSuccess)
                if (until == 3) assertEquals(VGuardFeed.FIRST, value.getOrThrow())
            }
        }
    }
}
