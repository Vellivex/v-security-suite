package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerAppLockStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val namespace = "test-${UUID.randomUUID()}"
    private val file = File(context.noBackupFilesDir, "messenger-app-lock-$namespace")
    private val keyAlias = "com.vellivex.messenger.app-lock.$namespace"
    private fun store() = MessengerAppLockStore(context, namespace)

    @After fun cleanUp() {
        android.util.AtomicFile(file).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(keyAlias) }
    }

    @Test fun authenticatesChangesAcrossFreshInstances() {
        assertFalse(store().enabled)
        assertFalse(store().enroll("１２３４５６"))
        assertFalse(store().enroll("12345"))
        assertTrue(store().enroll("012345"))
        assertTrue(store().enabled)
        assertFalse(store().enroll("111111"))
        assertFalse(store().setBiometricEnabled("654321", true))
        assertFalse(store().biometricEnabled)
        assertTrue(store().setBiometricEnabled("012345", true))
        assertTrue(store().biometricEnabled)
        assertFalse(store().disable("000000"))
        assertTrue(store().changePin("012345", "111111"))
        assertFalse(store().verify("012345"))
        assertTrue(store().verify("111111"))
        assertTrue(store().disable("111111"))
        assertFalse(store().enabled)
        assertFalse(store().biometricEnabled)
        assertTrue(store().enroll("222222"))
        assertFalse(store().biometricEnabled)
    }

    @Test fun correctPinCannotBypassPersistedThrottle() {
        assertTrue(store().enroll("654321"))
        repeat(5) { assertFalse(store().verify("111111")) }
        assertTrue(store().retryAfterMillis() in 1L..30_000L)
        assertFalse(store().verify("654321"))
        assertFalse(store().setBiometricEnabled("654321", true))
        assertFalse(store().disable("654321"))
        assertTrue(store().enabled)
    }

    @Test fun corruptOrMissingVerifierFailsClosed() {
        assertTrue(store().enroll("012345"))
        assertTrue(store().setBiometricEnabled("012345", true))
        val bytes = file.readBytes()
        bytes[5] = (bytes[5].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertTrue(store().enabled)
        assertFalse(store().biometricEnabled)
        assertFalse(store().verify("012345"))
        assertFalse(store().enroll("111111"))
        assertTrue(file.delete())
        assertTrue(store().enabled)
        assertFalse(store().enroll("111111"))
    }
}
