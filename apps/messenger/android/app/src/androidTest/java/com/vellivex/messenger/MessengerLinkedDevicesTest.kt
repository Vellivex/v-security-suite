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
            original.await("the original phone to receive the first message") { it.messages.any { event -> event.text == oldMessage } }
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
            val peerMessage = "For both trusted phones $id"
            assertTrue(peer.sendMessage(peerMessage))
            for ((label, receiver) in listOf("original" to original, "linked" to linked)) {
                receiver.await("the $label phone to receive the verified peer's message") {
                    it.messages.any { event -> event.text == peerMessage && event.delivery == MessengerDelivery.Received }
                }
            }
            assertTrue(original.state.value.messages.any { it.text == oldMessage })
            val linkedMessage = "From linked phone $id"
            assertTrue(linked.sendMessage(linkedMessage))
            for ((label, receiver) in listOf("peer" to peer, "original" to original)) {
                receiver.await("the $label phone to receive the linked phone's message") {
                    it.messages.any { event -> event.text == linkedMessage }
                }
            }

            val contact = checkNotNull(peer.state.value.userId)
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
            peer.await("the peer to receive a message after the second phone signs out") { it.messages.any { event -> event.text == remaining } }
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
