// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VGuardFeedDeviceTest {
    @Test fun signedBaselineSurvivesInvalidDataWithoutCreatingConsent() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val before = VGuardFeed.local(app)
        assertEquals(1429, before.domains.size)
        assertNull(VGuardUpdates.read(app, "@nonexistent:example.test"))
        assertNull(VGuardFeed.domainHit(app, "https://example.org"))
        assertEquals(false, VGuardFeed.domainHit(app, "example.org"))
        val invalid = app.assets.open(VGuardFeed.FILE).use { it.readBytes() }
        invalid[invalid.lastIndex - 2] = 0
        assertTrue(runCatching { VGuardFeed.install(app, invalid) {} }.isFailure)
        assertEquals(before.bodyHash, VGuardFeed.local(app).bodyHash)
    }

    @Test fun certificatePassHonoursCancellationBeforeAndDuringEnumeration() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        for (stop in 1..3) {
            var passes = 0
            val result = runCatching {
                VGuardIndicators.check(app, setOf(app.packageName)) {
                    if (++passes == stop) throw java.util.concurrent.CancellationException()
                }
            }
            assertTrue(result.exceptionOrNull() is java.util.concurrent.CancellationException)
            assertEquals(stop, passes)
        }
    }

    @Test fun localGrantAndExpiryRecheckedOnEitherSideOfTheDownload() {
        runBlocking {
            for (limit in 0..3) {
                var received = 0
                var count = 0
                var saves = 0
                val result = runCatching {
                    VGuardUpdates.gated({ count++ < limit }, { received++; byteArrayOf(1) }, { saves++; 1 })
                }
                assertEquals(limit == 3, result.isSuccess)
                assertEquals(if (limit >= 1) 1 else 0, received)
                assertEquals(if (limit >= 2) 1 else 0, saves)
            }
        }
    }
}

/** Explicit CI-only network check. It never reads a user account or uses scanner input. */
@RunWith(AndroidJUnit4::class)
class VGuardFeedTransportTest {
    @Test fun signedPublicFileDownloadsWithoutADeviceInventory() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("guardTestDownload") == "public-reference")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val baseline = VGuardFeed.local(app)
        val downloaded = runBlocking { VGuardUpdates.gated({ true }, { VGuardUpdates.download() }, { VGuardFeed.verify(it) }) }
        assertTrue(downloaded.serial >= baseline.serial)
        if (downloaded.serial == baseline.serial) assertEquals(baseline.bodyHash, downloaded.bodyHash)
    }
}
