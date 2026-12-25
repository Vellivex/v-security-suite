// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VGuardIntegrityDeviceTest {
    @Test fun actualAndroidKeystoreWorksTwiceWithoutLeavingAProbe() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertFalse(store.containsAlias(VGuardIntegrity.ALIAS))
        repeat(2) {
            val row = VGuardIntegrity.check(app).single()
            assertFalse(store.containsAlias(VGuardIntegrity.ALIAS))
            assertEquals("keystore", row.id)
            // A software-only emulator can exercise the key. No physical hardware tier is assumed.
            assertEquals(VGuardStatus.INFO, row.status)
            assertTrue("temporary key" in row.detail)
            assertTrue("cannot verify" in row.detail)
            assertFalse(VGuardIntegrity.ALIAS in row.detail)
        }
    }
}
