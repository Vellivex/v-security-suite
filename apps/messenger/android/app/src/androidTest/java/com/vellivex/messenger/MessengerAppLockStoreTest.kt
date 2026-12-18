package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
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

    @Test fun answeringWithoutAppPinIsExplicitAndBoundToTheEnrolledLock() {
        assertFalse(store().allowCallAnswer)
        assertFalse(store().setAllowCallAnswer(NORMAL, true))
        assertTrue(store().enroll(NORMAL))
        assertEquals(1, file.readBytes().first().toInt())
        assertFalse(store().allowCallAnswer)
        assertFalse(store().setAllowCallAnswer(OTHER, true))
        assertTrue(store().setEmergencyPin(NORMAL, EMERGENCY, EMERGENCY))
        assertEquals(2, file.readBytes().first().toInt())
        assertFalse(store().allowCallAnswer)
        assertFalse(store().setAllowCallAnswer(EMERGENCY, true))
        assertFalse(store().emergencyPending)
        assertFalse(store().allowCallAnswer)
        assertTrue(store().setAllowCallAnswer(NORMAL, true))
        assertTrue(store().allowCallAnswer)
        assertTrue(store().emergencyEnabled)
        assertFalse(store().biometricEnabled)
        assertTrue(store().setBiometricEnabled(NORMAL, true))
        assertTrue(store().changePin(NORMAL, OTHER))
        assertTrue(store().allowCallAnswer)
        assertFalse(store().setAllowCallAnswer(NORMAL, false))
        assertTrue(store().allowCallAnswer)
        assertTrue(store().setAllowCallAnswer(OTHER, false))
        assertFalse(store().allowCallAnswer)
        assertTrue(store().biometricEnabled)
        assertTrue(store().removeEmergencyPin(OTHER))
        assertTrue(store().setAllowCallAnswer(OTHER, true))
        assertTrue(store().allowCallAnswer)
        assertTrue(store().disable(OTHER))
        assertFalse(store().allowCallAnswer)
        assertTrue(store().enroll(NORMAL))
        assertFalse(store().allowCallAnswer)
    }

    @Test fun changingTheRecordTypeAloneCannotEnableCallAnswering() {
        assertTrue(store().enroll(NORMAL))
        val bytes = file.readBytes()
        bytes[0] = 3
        file.writeBytes(bytes)
        assertTrue(store().enabled)
        assertFalse(store().allowCallAnswer)
        assertFalse(store().setAllowCallAnswer(NORMAL, true))
        assertFalse(store().verify(NORMAL))
    }

    @Test fun correctPinCannotBypassPersistedThrottle() {
        assertTrue(store().enroll("654321"))
        repeat(5) { assertFalse(store().verify("111111")) }
        assertTrue(store().retryAfterMillis() in 1L..30_000L)
        assertFalse(store().verify("654321"))
        assertFalse(store().setBiometricEnabled("654321", true))
        assertFalse(store().setAllowCallAnswer("654321", true))
        assertFalse(store().allowCallAnswer)
        assertFalse(store().disable("654321"))
        assertTrue(store().enabled)
    }

    @Test fun corruptOrMissingVerifierFailsClosed() {
        assertTrue(store().enroll("012345"))
        assertTrue(store().setBiometricEnabled("012345", true))
        assertTrue(store().setAllowCallAnswer("012345", true))
        val bytes = file.readBytes()
        bytes[5] = (bytes[5].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertTrue(store().enabled)
        assertFalse(store().biometricEnabled)
        assertFalse(store().allowCallAnswer)
        assertFalse(store().verify("012345"))
        assertFalse(store().enroll("111111"))
        assertTrue(file.delete())
        assertTrue(store().enabled)
        assertFalse(store().allowCallAnswer)
        assertFalse(store().enroll("111111"))
    }

    @Test fun emergencyRequiresTwoMatchingDistinctCodesAndNormalPinForSettings() {
        assertTrue(store().enroll(NORMAL))
        assertEquals(1, file.readBytes().first().toInt()) // Existing Alpha12/13 format.
        assertFalse(store().setEmergencyPin(NORMAL, EMERGENCY, OTHER))
        assertFalse(store().setEmergencyPin(NORMAL, NORMAL, NORMAL))
        assertFalse(store().setEmergencyPin(NORMAL, "１２３４５６", "１２３４５６"))
        assertFalse(store().setEmergencyPin(OTHER, EMERGENCY, EMERGENCY))
        assertFalse(store().emergencyEnabled)
        assertTrue(store().setEmergencyPin(NORMAL, EMERGENCY, EMERGENCY))
        assertTrue(store().emergencyEnabled)
        assertFalse(store().changePin(NORMAL, EMERGENCY))
        assertFalse(store().disable(NORMAL))
        assertFalse(store().verify(EMERGENCY))
        assertFalse(store().setBiometricEnabled(EMERGENCY, true))
        assertFalse(store().removeEmergencyPin(EMERGENCY))
        assertFalse(store().emergencyPending)
        assertTrue(store().changePin(NORMAL, OTHER))
        assertTrue(store().setEmergencyPin(OTHER, NORMAL, NORMAL))
        assertEquals(MessengerUnlockResult.Denied, store().unlock(EMERGENCY))
        assertEquals(MessengerUnlockResult.Unlocked, store().unlock(OTHER))
        assertTrue(store().removeEmergencyPin(OTHER))
        assertFalse(store().emergencyEnabled)
        assertEquals(MessengerUnlockResult.Denied, store().unlock(NORMAL))
        assertTrue(store().disable(OTHER))
    }

    @Test fun onlyLockScreenCommitsEmergencyAndPendingSurvivesRestart() {
        assertTrue(store().enroll(NORMAL))
        assertTrue(store().setBiometricEnabled(NORMAL, true))
        assertTrue(store().setAllowCallAnswer(NORMAL, true))
        assertTrue(store().setEmergencyPin(NORMAL, EMERGENCY, EMERGENCY))
        assertTrue(store().allowCallAnswer)
        assertFalse(store().verify(EMERGENCY))
        assertFalse(store().emergencyPending)
        assertEquals(MessengerUnlockResult.Unlocked, store().unlock(NORMAL))
        assertEquals(MessengerUnlockResult.Emergency, store().unlock(EMERGENCY))
        assertTrue(store().emergencyPending)
        assertTrue(store().enabled)
        assertFalse(store().biometricEnabled)
        assertFalse(store().allowCallAnswer)
        assertFalse(store().setAllowCallAnswer(NORMAL, true))
        assertEquals(MessengerUnlockResult.Denied, store().unlock(NORMAL))
        assertFalse(store().removeEmergencyPin(NORMAL))
        assertFalse(store().verify(NORMAL))
        assertFalse(store().enroll(OTHER))
        assertTrue(store().clearAfterEmergencyHandoff())
        assertTrue(store().clearAfterEmergencyHandoff())
        assertFalse(store().enabled)
        assertFalse(store().allowCallAnswer)
        assertFalse(store().emergencyPending)
    }

    @Test fun ordinaryAndEmergencyCodesShareThrottle() {
        assertTrue(store().enroll(NORMAL))
        assertTrue(store().setEmergencyPin(NORMAL, EMERGENCY, EMERGENCY))
        repeat(3) { assertEquals(MessengerUnlockResult.Denied, store().unlock(OTHER)) }
        repeat(2) { assertFalse(store().verify(EMERGENCY)) }
        assertTrue(store().retryAfterMillis() > 0)
        assertEquals(MessengerUnlockResult.Denied, store().unlock(EMERGENCY))
        assertEquals(MessengerUnlockResult.Denied, store().unlock(NORMAL))
        assertFalse(store().emergencyPending)
    }

    @Test fun tamperedEmergencyRecordCannotUnlockOrInitiateErasure() {
        assertTrue(store().enroll(NORMAL))
        assertTrue(store().setEmergencyPin(NORMAL, EMERGENCY, EMERGENCY))
        val bytes = file.readBytes()
        bytes[bytes.size - 33] = 1 // Change the pending flag without a valid MAC.
        file.writeBytes(bytes)
        assertTrue(store().enabled)
        assertFalse(store().emergencyPending)
        assertEquals(MessengerUnlockResult.Denied, store().unlock(EMERGENCY))
        assertEquals(MessengerUnlockResult.Denied, store().unlock(NORMAL))
    }

    private companion object {
        const val NORMAL = "917026"
        const val EMERGENCY = "485207"
        const val OTHER = "603194"
    }
}
