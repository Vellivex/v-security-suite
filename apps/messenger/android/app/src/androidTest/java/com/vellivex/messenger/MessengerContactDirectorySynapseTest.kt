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

    @Test fun strictFirstContactCanUseTheManuallyComparedPairWithoutSas() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().take(10)
        val senderKey = "strict-a-$suffix"
        val recipientKey = "strict-b-$suffix"
        val sender = MatrixRepository(context, senderKey)
        val recipient = MatrixRepository(context, recipientKey)
        try {
            for ((client, name) in listOf(sender to senderKey, recipient to recipientKey)) {
                fixture.signIn(client, "$name@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
                withTimeout(60_000) {
                    client.state.first { it.recovery == MessengerRecovery.Ready &&
                        it.connection == MessengerConnection.Synced }
                }
                assertTrue(client.setVerifiedOnly(requireNotNull(client.state.value.userId), true))
            }
            val room = directRoom(sender, recipient)
            val from = requireNotNull(sender.state.value.userId)
            val to = requireNotNull(recipient.state.value.userId)
            assertTrue(sender.openRoom(room))
            assertTrue(recipient.openRoom(room))
            assertFalse(sender.state.value.canSend)
            assertFalse(sender.sendMessage("Must stay paused $suffix"))
            val left = checkNotNull(sender.contactCode(from, room, to))
            val right = checkNotNull(recipient.contactCode(to, room, from))
            assertEquals(left.display, right.display)
            assertEquals(ContactCodeResult.Match, left.check(right.qr, left))
            assertFalse(sender.rememberContactComparison(from, room, to, right))
            assertFalse(sender.state.value.canSend)
            assertTrue(sender.rememberContactComparison(from, room, to, left))
            assertFalse(recipient.state.value.canSend)
            assertTrue(recipient.rememberContactComparison(to, room, from, right))
            awaitAutomaticContact(sender, room)
            awaitAutomaticContact(recipient, room)
            // Both snapshots must preserve SDK first-use status even when the exact
            // pair satisfies ordinary strict mode. Maximum Protection still blocks it.
            for ((client, owner) in listOf(sender to from, recipient to to)) {
                val current = checkNotNull(client.state.value.selectedRoom)
                assertEquals(room, current.id)
                assertEquals(ContactComparison.Same, current.contactComparison)
                assertFalse(current.automaticContactCheck)
                assertTrue(current.firstContact)
                assertTrue(client.state.value.canSend)
                assertNull(MaximumDelivery.Regular.block(owner, current))
                assertEquals(MAXIMUM_CONTACT_BLOCK, MaximumDelivery.VerifiedOnly.block(owner, current))
                assertEquals(MAXIMUM_PAUSE, MaximumDelivery.Suspended.block(owner, current))
            }
            val text = "Strict first contact $suffix"
            assertTrue(sender.sendMessage(text))
            withTimeout(60_000) {
                recipient.state.first { it.messages.any { row -> row.text == text && row.automaticProtected } }
            }
            assertNull(sender.state.value.verification)
        } finally {
            sender.close()
            recipient.close()
            for (name in listOf(senderKey, recipientKey)) {
                MessengerSessionStore(context, name).clear()
                MessengerAlertPreferences(context, name).clearForSignOut()
            }
        }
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
