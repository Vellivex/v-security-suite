package com.vellivex.messenger

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Two independent device stores for one synthetic account and a separately verified peer. */
@RunWith(AndroidJUnit4::class)
class MessengerLinkedDevicesTest {
    @Test fun recoveryKeyLinksSecondPhoneAndBothCanExchangeAuthenticatedMessages() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString().take(12)
        val email = "owner-$id@example.test"
        val firstStore = MessengerSessionStore(context, "original-$id")
        val linkedStore = MessengerSessionStore(context, "linked-$id")
        val peerStore = MessengerSessionStore(context, "peer-$id")
        val original = MatrixRepository(context, "original-$id")
        val linked = MatrixRepository(context, "linked-$id")
        val peer = MatrixRepository(context, "peer-$id")
        var key = charArrayOf()
        var wrongKey = charArrayOf()
        try {
            fixture.signIn(original, email)
            val nextCode = SystemClock.elapsedRealtime() + 62_000
            fixture.signIn(peer, "peer-$id@example.test")
            key = fixture.createRecoveryFor(original)
            wrongKey = fixture.createRecoveryFor(peer)
            val room = directRoom(original, peer)
            verifyPair(original, peer, room)
            val oldMessage = "Original session $id"
            assertTrue(peer.sendMessage(oldMessage))
            original.await("the original phone to receive the first message") {
                it.messages.any { event -> event.text == oldMessage && event.automaticProtected }
            }
            val oldSession = checkNotNull(firstStore.read()).let { it.storeKey.fill(0); it.session }

            delay((nextCode - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            fixture.signIn(linked, email)
            linked.await("the second phone to prompt for the recovery key") { it.recovery == MessengerRecovery.KeyRequired }
            val newSession = checkNotNull(linkedStore.read()).let { it.storeKey.fill(0); it.session }
            assertEquals(oldSession.userId, newSession.userId)
            assertNotEquals(oldSession.deviceId, newSession.deviceId)
            assertFalse(linked.openRoom(room))
            assertFalse(linked.recoverWithKey(wrongKey.concatToString()))
            assertTrue(linked.state.value.messages.isEmpty())
            assertTrue(linked.state.value.rooms.isEmpty())
            assertFalse(linked.state.value.canSend)
            assertTrue(fixture.isAuthenticated(oldSession.accessToken))

            assertTrue("The second phone could not apply the owner's recovery key", linked.recoverWithKey(key.concatToString()))
            linked.await("the recovered phone to find the existing room") {
                it.recovery == MessengerRecovery.Ready && it.rooms.any { entry -> entry.id == room }
            }
            assertTrue(linked.openRoom(room))
            linked.await("the recovered phone to trust the previously verified peer") { it.selectedRoom?.peerVerified == true && it.canSend }
            assertNull(MessengerHardenedAccess(context, "linked-$id").validUntil(newSession.userId))
            // Automatic sessions are pinned to one phone. Adding a second phone must never
            // downgrade a send, share the original session, or import its earlier plaintext.
            assertFalse(peer.sendMessage("Blocked peer send $id"))
            assertFalse(original.sendMessage("Blocked owner send $id"))
            assertFalse(linked.sendMessage("Blocked linked send $id"))
            assertFalse(linked.sendAttachment(room, "test.txt", "text/plain", byteArrayOf(1)))
            assertFalse(linked.state.value.messages.any { it.text == oldMessage })
            val peerMessage = "For both trusted phones $id"
            peer.seedLegacyText(room, peerMessage)
            for ((label, receiver) in listOf("original" to original, "linked" to linked)) {
                receiver.await("the $label phone to receive the verified peer's message") {
                    it.messages.any { event -> event.text == peerMessage && !event.automaticProtected && event.delivery == MessengerDelivery.Received }
                }
            }
            assertTrue(original.state.value.messages.any { it.text == oldMessage })
            val linkedMessage = "From linked phone $id"
            linked.seedLegacyText(room, linkedMessage)
            for ((label, receiver) in listOf("peer" to peer, "original" to original)) {
                receiver.await("the $label phone to receive the linked phone's message") {
                    it.messages.any { event -> event.text == linkedMessage }
                }
            }

            val contact = checkNotNull(peer.state.value.userId)
            // Delete for me defaults to this phone. An explicit linked request must only
            // hide the selected event, never redact it in the original conversation.
            val received = original.state.value.messages.first { it.text == peerMessage }
            val localOnly = original.state.value.messages.first { it.text == linkedMessage }
            peer.await("the peer to retain its sent copy") { it.messages.any { m -> m.id == received.id } }
            assertTrue(original.removeMessage(oldSession.userId, room, localOnly.id, everyone = false))
            assertFalse(original.removeMessage(oldSession.userId, room, null, everyone = false, linked = true))
            assertFalse(original.removeMessage(oldSession.userId, room, received.id, everyone = true, linked = true))
            val notes = original.personalNotesRoom() ?: original.await("the personal room to sync") {
                it.rooms.any { r -> r.selfNotes }
            }.rooms.single { it.selfNotes }.id
            linked.await("the private Notes channel on the second phone") {
                it.rooms.any { r -> r.id == notes && r.privateNotesForDeletion() } &&
                    it.messages.any { m -> m.id == localOnly.id } && it.messages.any { m -> m.id == received.id }
            }
            val requested = original.removeMessage(oldSession.userId, room, received.id, everyone = false, linked = true)
            assertTrue("Linked deletion failed. " + original.state.value.error.orEmpty(), requested)
            linked.await("the exact encrypted deletion without opening Notes") {
                it.selectedRoomId == room && it.messages.none { m -> m.id == received.id } &&
                    it.messages.any { m -> m.id == localOnly.id } &&
                    linked.safetyPolicy(newSession.userId)?.deleted(room, received.id, received.timestampMillis) == true
            }
            assertFalse(original.state.value.messages.any { it.id == received.id || it.id == localOnly.id })
            assertTrue(peer.state.value.messages.any { it.id == received.id })
            assertTrue(peer.state.value.rooms.none { it.id == notes })
            assertTrue(linked.openRoom(notes))
            assertTrue(linked.openRoom(room))
            linked.await("the local-only event to survive reopening on the linked device") {
                it.messages.any { m -> m.id == localOnly.id }
            }
            assertFalse(linked.state.value.messages.any { it.id == received.id })
            // A clear needs a separate explicit choice. A message received while
            // the confirmation is open must never silently expand its range.
            val previous = checkNotNull(LinkedClear.selected(room, original.state.value.messages))
            val latest = "Through this message $id"
            peer.seedLegacyText(room, latest)
            for (receiver in listOf(original, linked)) {
                receiver.await("the message at the clear boundary") {
                    it.messages.any { m -> m.text == latest && m.delivery == MessengerDelivery.Received }
                }
            }
            val clear = checkNotNull(LinkedClear.selected(room, original.state.value.messages))
            assertNotEquals(previous, clear)
            assertFalse(original.removeMessage(oldSession.userId, room, null, everyone = false, linked = true, clear = previous))
            assertFalse(original.removeMessage(oldSession.userId, room, null, everyone = false, clear = clear))
            assertFalse(original.removeMessage(oldSession.userId, room, null, everyone = true, linked = true, clear = clear))
            assertFalse(original.removeMessage(oldSession.userId, room, clear.event, everyone = false, linked = true, clear = clear))
            assertFalse(original.removeMessage(oldSession.userId, room, null, everyone = false, linked = true, clear = clear.copy(room = notes)))
            assertTrue(original.state.value.messages.any { it.text == latest })
            val cleared = original.removeMessage(oldSession.userId, room, null, everyone = false, linked = true, clear = clear)
            assertTrue("Linked chat clear failed. " + original.state.value.error.orEmpty(), cleared)
            linked.await("the linked phone to hide the same chat history without opening Notes") {
                it.selectedRoomId == room && it.messages.isEmpty() &&
                    linked.safetyPolicy(newSession.userId)?.clearedThrough?.get(room) == clear.through
            }
            assertTrue(original.state.value.messages.isEmpty())
            assertTrue(peer.state.value.messages.any { it.id == received.id })
            assertTrue(peer.state.value.messages.any { it.text == latest })
            val later = "After clearing $id"
            peer.seedLegacyText(room, later)
            for (receiver in listOf(original, linked)) {
                receiver.await("new messages after a linked clear") { it.messages.singleOrNull()?.text == later }
            }
            assertTrue(linked.openRoom(notes))
            assertTrue(linked.openRoom(room))
            linked.await("replaying Notes to preserve later messages") { it.messages.singleOrNull()?.text == later }
            assertTrue(peer.state.value.messages.any { it.text == latest })
            assertTrue(peer.state.value.rooms.none { it.id == notes })
            assertTrue(original.changeBlock(oldSession.userId, contact, group = false, block = true))
            assertTrue(linked.refreshBlocks(newSession.userId))
            assertTrue("Local-only rules must never be uploaded", linked.state.value.rooms.any { it.id == room })
            assertTrue(original.changeBlock(oldSession.userId, contact, group = false, block = true, accountWide = true))
            linked.await("the account block on the other phone") { it.rooms.none { entry -> entry.id == room } }
            assertFalse(linked.checkCallPeer(room, contact))
            assertFalse(linked.sendMessage("Blocked"))
            assertNull(linked.createDirectMessage(contact))
            assertTrue(linked.changeBlock(newSession.userId, contact, group = false, block = false, accountWide = true))
            original.await("the account unblock on the original phone") { it.rooms.any { entry -> entry.id == room } }
            assertTrue(original.openRoom(room))
            original.await("the conversation to resume") { it.canSend }
            linked.signOut()
            assertFalse(linkedStore.exists())
            assertFalse(fixture.isAuthenticated(newSession.accessToken))
            assertTrue(fixture.isAuthenticated(oldSession.accessToken))
            val remaining = "From original phone $id"
            assertTrue(original.sendMessage(remaining))
            peer.await("the peer to receive a message after the second phone signs out") { it.messages.any { event -> event.text == remaining && event.automaticProtected } }
        } finally {
            key.fill('\u0000')
            wrongKey.fill('\u0000')
            for (client in listOf(linked, original, peer)) client.close()
            for (store in listOf(firstStore, linkedStore, peerStore)) store.clear()
        }
    }

    private suspend fun MatrixRepository.await(label: String, matches: (MessengerState) -> Boolean) =
        checkNotNull(withTimeoutOrNull(45_000) { state.first(matches) }) {
            val current = state.value
            "Timed out waiting for $label (connection=${current.connection}, recovery=${current.recovery}, " +
                "rooms=${current.rooms.size}, verified=${current.selectedRoom?.peerVerified}, messages=${current.messages.size})"
        }
}
