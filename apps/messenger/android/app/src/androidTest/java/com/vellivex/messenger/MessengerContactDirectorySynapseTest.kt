package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerContactDirectorySynapseTest {
    private fun <T> DirectoryResult<T>.ready(): T = when (this) {
        is DirectoryResult.Ready -> value
        is DirectoryResult.Failed -> error("Synthetic contact request failed · $reason")
    }

    @Test fun revocationAndRenameInvalidatePendingReviewsAndTheRecipientStillControlsAcceptance() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
        val hostKey = "directory-host-$suffix"
        val guestKey = "directory-guest-$suffix"
        val host = MatrixRepository(context, hostKey)
        val guest = MatrixRepository(context, guestKey)
        try {
            for ((client, name) in listOf(host to hostKey, guest to guestKey)) {
                fixture.signIn(client, "$name@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
                withTimeout(40_000) { client.state.first { it.connection == MessengerConnection.Synced } }
            }
            val owner = requireNotNull(host.state.value.userId)
            val caller = requireNotNull(guest.state.value.userId)
            val original = host.contactSettings(owner).ready()
            val set = ContactChange(ContactEdit.SetName, original, "social_$suffix")
            val named = host.contactSettings(owner, set).ready()
            val alias = requireNotNull(ContactLookup.parse(requireNotNull(named.username)))
            val priorReview = guest.lookUpContact(caller, alias).ready()
            assertEquals(owner, priorReview.peer)
            assertNull(priorReview.existingRoom)
            assertEquals(DirectoryProblem.Changed, (host.contactSettings(owner, set) as DirectoryResult.Failed).reason)
            val renamed = host.contactSettings(owner, ContactChange(ContactEdit.SetName, named, "other_$suffix")).ready()
            assertEquals(DirectoryProblem.Missing, (guest.confirmContact(priorReview) as DirectoryResult.Failed).reason)
            val linked = host.contactSettings(owner, ContactChange(ContactEdit.Reset, renamed)).ready()
            val link = requireNotNull(ContactLookup.parse(requireNotNull(linked.created).url()))
            val pending = guest.lookUpContact(caller, link).ready()
            assertEquals(owner, pending.peer)
            assertNull(host.contactSettings(owner).ready().created)
            val revoked = host.contactSettings(owner, ContactChange(ContactEdit.Revoke, linked)).ready()
            assertFalse(revoked.linkActive)
            assertEquals(DirectoryProblem.Missing, (guest.confirmContact(pending) as DirectoryResult.Failed).reason)
            assertTrue(host.state.value.rooms.none { it.peerId == caller })
            val current = guest.lookUpContact(caller, requireNotNull(ContactLookup.parse(requireNotNull(renamed.username)))).ready()
            val id = guest.confirmContact(current).ready()
            val incoming = withTimeout(45_000) {
                host.state.first { it.rooms.any { r -> r.id == id } }.rooms.single { it.id == id }
            }
            assertEquals(caller, incoming.peerId)
            assertEquals(MessengerMembership.Invited, incoming.membership)
            assertFalse(incoming.peerVerified)
        } finally {
            guest.close()
            host.close()
            MessengerSessionStore(context, guestKey).clear()
            MessengerSessionStore(context, hostKey).clear()
        }
    }
}
