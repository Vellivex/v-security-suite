package com.vellivex.messenger

import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

/** Only the local, private-mailbox dev server can supply this independently generated test issuer. */
@RunWith(AndroidJUnit4::class)
class MessengerProfileLifecycleTest {
    @Test fun keepEmailRequiresConfirmationAndStartsWithFreshRecovery() = runBlocking<Unit>(Dispatchers.IO) {
        val fixture = localFixture()
        check(fixture.matrix == "http://127.0.0.1:8008")
        val issuer = Base64.getDecoder().decode(checkNotNull(
            InstrumentationRegistry.getArguments().getString("messengerProfileTestIssuer")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "rotate-" + UUID.randomUUID()
        val sessions = MessengerSessionStore(context, namespace)
        val lock = MessengerAppLockStore(context, namespace)
        val access = MessengerHardenedAccess(context, namespace) { issuer }
        val journal = MessengerErasure(context, namespace, access, {}) { _, _ -> }
        val client = MatrixRepository(context, namespace)
        val email = "rotate@example.test"
        val pin = "418652"
        var oldKey = charArrayOf()
        var newKey = charArrayOf()
        try {
            fixture.signIn(client, email)
            val old = checkNotNull(client.state.value.userId)
            oldKey = fixture.createRecoveryFor(client)
            withTimeout(60_000) {
                client.state.first { it.recovery == MessengerRecovery.Ready &&
                    it.connection == MessengerConnection.Synced && !it.busy }
            }
            val notes = client.personalNotesRoom() ?: withTimeout(60_000) {
                client.state.first { it.rooms.any { item -> item.selfNotes } }.rooms.single { it.selfNotes }.id
            }
            check(client.openRoom(notes))
            val note = checkNotNull(client.state.value.selectedRoom)
            check(note.encrypted && note.selfNotes && note.id == notes)
            client.closeRoom()
            val previousInbox = checkNotNull(client.readPersonalInbox(old)).editFolder(null, "Prior", setOf(notes))
            check(client.savePersonalInbox(old, previousInbox))
            check(client.readPersonalInbox(old) == previousInbox)
            val saved = checkNotNull(sessions.read())
            saved.storeKey.fill(0)
            val sdk = sessions.sdkDirectory(saved)
            check(sdk.exists() && fixture.isAuthenticated(saved.session.accessToken))
            check(MessengerSafetyHttp(MessengerEmailAuth(context), saved.session).list().size == 2)
            check(lock.enroll(pin))
            check(access.refresh(old).complimentary)
            check(journal.profileReplacementAvailable(old))
            // Honour the real email cooldown. The linked host session predates the current hour.
            delay(63_000)
            val challenge = journal.requestProfileReplacement(old, email)
            val code = fixture.mailboxCode(challenge)
            val keep = FreshProfileChoice.KeepEmail
            fun confirm(consent: Boolean) {
                confirmFreshClosure(keep, old, challenge, code, pin, true, consent, {
                    requireFreshClosure(keep, old, client.state.value, false, access.validUntil(old) != null,
                        lock.enabled, journal.phase(), journal.profileReplacementAvailable(old))
                }, { journal.voluntarySetup(old) }, lock::verify, journal::reconcileVoluntaryClosure,
                    true, journal::confirmProfileReplacement)
            }
            check(runCatching { confirm(false) }.exceptionOrNull() is MessengerFailure)
            check(journal.voluntarySetup(old)?.submitted == false && fixture.isAuthenticated(saved.session.accessToken))
            confirm(true)
            check(journal.phase() == ErasurePhase.LocalPurgeRequired && journal.isProfileReplacement())
            check(client.purgeForEmergency())
            check(!sessions.exists() && !sdk.exists() && client.state.value.userId == null)
            check(lock.clearAfterEmergencyHandoff())
            journal.localPurgeCompleted()
            withTimeout(55_000) { while (!journal.submitPending()) delay(1_000) }
            check(journal.phase() == ErasurePhase.Completed && journal.isProfileReplacement())
            check(!fixture.isAuthenticated(saved.session.accessToken))
            journal.dismissCompleted()
            delay(63_000)
            fixture.signIn(client, email)
            val fresh = checkNotNull(client.state.value.userId)
            check(fresh != old && !lock.enabled)
            check(access.validUntil(fresh) == null)
            newKey = fixture.createRecoveryFor(client)
            withTimeout(60_000) {
                client.state.first { it.recovery == MessengerRecovery.Ready &&
                    it.connection == MessengerConnection.Synced && !it.busy }
            }
            check(!oldKey.contentEquals(newKey))
            check(checkNotNull(client.readPersonalInbox(fresh)).folders.isEmpty())
            check(client.readPersonalInbox(old) == null)
            check(client.state.value.rooms.isEmpty() && client.state.value.messages.isEmpty())
            check(access.refresh(fresh).complimentary && access.validUntil(fresh) != null)
            check(access.validUntil(old) == null)
        } finally {
            oldKey.fill('\u0000')
            newKey.fill('\u0000')
            client.close()
            sessions.clear()
            check(lock.clearAfterEmergencyHandoff())
            ErasureTicketFile(context, namespace, closureDraft = true).clearClosureDraft()
            AtomicFile(File(context.noBackupFilesDir, "messenger-erasure-$namespace")).delete()
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                deleteEntry("com.vellivex.messenger.erasure.$namespace")
            }
        }
    }
}
