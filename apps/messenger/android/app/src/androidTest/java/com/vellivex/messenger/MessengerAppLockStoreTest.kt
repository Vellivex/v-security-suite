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
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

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

    @Test fun coverIsNeverASettingsPinAndCannotBeAnErasurePin() {
        assertTrue(store().enroll(NORMAL))
        assertTrue(store().setBiometricEnabled(NORMAL, true))
        assertTrue(store().setAllowCallAnswer(NORMAL, true))
        assertTrue(store().setEmergencyPin(NORMAL, EMERGENCY, EMERGENCY))
        assertFalse(store().setCoverPin(NORMAL, NORMAL, NORMAL))
        assertFalse(store().setCoverPin(NORMAL, EMERGENCY, EMERGENCY))
        assertFalse(store().setCoverPin(NORMAL, OTHER, NORMAL))
        assertTrue(store().setCoverPin(NORMAL, OTHER, OTHER))
        assertFalse(store().changePin(NORMAL, OTHER))
        assertFalse(store().setEmergencyPin(NORMAL, OTHER, OTHER))
        assertFalse(store().verify(OTHER))
        assertFalse(store().removeCoverPin(OTHER))
        assertFalse(store().emergencyPending)
        assertEquals(MessengerUnlockResult.Decoy, store().unlock(OTHER))
        assertTrue(store().quietUntilPin)
        assertFalse(store().biometricEnabled)
        assertFalse(store().allowCallAnswer)
        assertFalse(store().emergencyPending)
        assertEquals(MessengerUnlockResult.Unlocked, store().unlock(NORMAL))
        assertTrue(store().biometricEnabled)
        assertTrue(store().allowCallAnswer)
        assertFalse(store().quietUntilPin)
        assertEquals(MessengerUnlockResult.Emergency, store().unlock(EMERGENCY))
        assertTrue(store().emergencyPending)
        assertEquals(MessengerUnlockResult.Denied, store().unlock(OTHER))
    }

    @Test fun coverDoesNotResetFailuresAndCannotEraseAfterSubscriptionExpiry() {
        assertTrue(store().enroll(NORMAL))
        assertTrue(store().setCoverPin(NORMAL, OTHER, OTHER))
        assertTrue(store().setEmergencyPin(NORMAL, EMERGENCY, EMERGENCY))
        repeat(4) {
            assertEquals(MessengerUnlockResult.Denied, store().unlock(EMERGENCY, acceptEmergency = false))
            assertFalse(store().emergencyPending)
            assertEquals(MessengerUnlockResult.Decoy, store().unlock(OTHER, acceptEmergency = false))
        }
        assertEquals(MessengerUnlockResult.Denied, store().unlock("000001"))
        assertTrue(store().retryAfterMillis() > 0L)
        assertEquals(MessengerUnlockResult.Denied, store().unlock(OTHER))
        assertEquals(MessengerUnlockResult.Denied, store().unlock(NORMAL))
    }

    @Test fun strictPauseAndLockdownSurviveRestartAndPinChanges() {
        assertFalse(store().lockdown())
        assertTrue(store().enroll(NORMAL))
        assertFalse(store().lockOnPause)
        assertFalse(store().decoyEnabled)
        assertTrue(store().setLockOnPause(NORMAL, true))
        assertTrue(store().setCoverPin(NORMAL, OTHER, OTHER))
        assertTrue(store().changePin(NORMAL, "805371"))
        assertTrue(store().lockOnPause)
        assertTrue(store().lockdown())
        assertTrue(store().quietUntilPin)
        assertEquals(MessengerUnlockResult.Denied, store().unlock(NORMAL))
        assertEquals(MessengerUnlockResult.Decoy, store().unlock(OTHER))
        assertEquals(MessengerUnlockResult.Unlocked, store().unlock("805371"))
        assertTrue(store().removeCoverPin("805371"))
        assertEquals(MessengerUnlockResult.Denied, store().unlock(OTHER))
        assertTrue(store().setLockOnPause("805371", false))
        assertFalse(store().lockOnPause)
        assertFalse(store().decoyEnabled)
        assertFalse(store().quietUntilPin)
    }

    @Test fun historyGrantRequiresSameLockAndNeverSurvivesEmergency() {
        assertTrue(store().historyEnrolment == null)
        assertTrue(store().enroll(NORMAL))
        val before = checkNotNull(store().historyEnrolment)
        assertEquals(MessengerUnlockResult.Unlocked, store().unlock(NORMAL))
        assertEquals(before, store().historyEnrolment)
        assertTrue(store().changePin(NORMAL, OTHER))
        val changed = checkNotNull(store().historyEnrolment)
        assertFalse(before == changed)
        assertTrue(store().disable(OTHER))
        assertTrue(store().historyEnrolment == null)
        assertTrue(store().enroll(OTHER))
        assertFalse(changed == checkNotNull(store().historyEnrolment))
        assertTrue(store().setEmergencyPin(OTHER, EMERGENCY, EMERGENCY))
        assertEquals(MessengerUnlockResult.Emergency, store().unlock(EMERGENCY))
        assertTrue(store().historyEnrolment == null)
    }

    @Test fun rememberedHistoryUsesSessionKeystoreAndForgettingLeavesArchiveIntact() {
        assertTrue(store().enroll(NORMAL))
        assertEquals(MessengerUnlockResult.Unlocked, store().unlock(NORMAL))
        val reference = checkNotNull(store().historyEnrolment)
        val account = "@me:example.test"
        val peer = "@peer:example.test"
        val scopes = MessengerSessionStore(context, namespace)
        val session = scopes.newSession(Session(accessToken = "synthetic", refreshToken = null, userId = account,
            deviceId = "QA", homeserverUrl = "https://example.test", oauthData = null,
            slidingSyncVersion = SlidingSyncVersion.NATIVE))
        try {
            scopes.write(session)
            val root = scopes.sdkDirectory(session)
            val archive = File(root, "personal-history.vxh")
            val key = newHistoryCode()
            val room = MessengerRoom("!room:example.test", "Title", peer, MessengerMembership.Joined,
                encrypted = true, peerVerified = true, contactKeyRevision = ContactKeyRevision("test"))
            val state = MessengerState(account, recovery = MessengerRecovery.Ready,
                connection = MessengerConnection.Synced, rooms = listOf(room))
            val policy = MessengerSafetyPolicy(accountBlocks = AccountBlocks(emptySet(), emptySet()))
            val id = session.storeId
            val consent = checkNotNull(RestoredChatScope.verifiedChats(state, id, policy, true))
            HistoryWriter(archive.outputStream(), account, key).use {
                it.append(HistoryLine(room.id, "Title", "\$test", peer, 50L, "Restored text"), null)
                it.finish(0)
            }
            val rows = checkNotNull(consent.project(readHistoryIndex(archive, account, key), policy))
            val plan = HistoryResumePlan.create(archive, rows, key, consent, state, policy, true,
                reference, {}) { true }
            assertFalse(scopes.hasHistoryResume(id))
            val interrupted = runCatching {
                scopes.writeHistoryResume(id, plan) { throw java.util.concurrent.CancellationException("Locked") }
            }
            assertTrue(interrupted.exceptionOrNull() is java.util.concurrent.CancellationException)
            assertFalse(scopes.hasHistoryResume(id))
            assertFalse(File(root, "history-resume-v1.gcm.new").exists())
            scopes.writeHistoryResume(id, plan)
            val reopened = MessengerSessionStore(context, namespace)
            val saved = checkNotNull(reopened.readHistoryResume(id))
            assertTrue(saved.sameGrant(plan))
            val record = File(root, "history-resume-v1.gcm")
            val sealed = record.readBytes()
            assertFalse(sealed.decodeToString().contains(key))
            assertFalse(sealed.decodeToString().contains(account))
            assertEquals("Restored text", saved.read(archive, consent) {}.rows.single().body)
            sealed[sealed.lastIndex] = (sealed.last().toInt() xor 1).toByte()
            record.writeBytes(sealed)
            assertTrue(runCatching { reopened.readHistoryResume(id) }.isFailure)
            reopened.forgetHistoryResume(id)
            assertTrue(archive.isFile)
            assertFalse(reopened.hasHistoryResume(id))
            assertTrue(reopened.readHistoryResume(id) == null)
            reopened.writeHistoryResume(id, plan)
            reopened.clear()
            assertFalse(archive.exists())
            assertFalse(record.exists())
        } finally {
            session.storeKey.fill(0)
            scopes.clear()
        }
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
