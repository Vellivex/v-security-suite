package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Two independent Android SDK stores on the synthetic loopback Synapse fixture. */
@RunWith(AndroidJUnit4::class)
class MessengerDeviceDeliverySynapseTest {
    @Test fun backgroundReceiptFromVerifiedPeerDoesNotMarkMessageRead() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val run = UUID.randomUUID().toString().take(12)
        val namespaces = listOf("delivery-a-$run", "delivery-b-$run")
        val clients = namespaces.map { MatrixRepository(context, it) }
        val (sender, receiver) = clients
        try {
            for ((index, client) in clients.withIndex()) {
                fixture.signIn(client, "${namespaces[index]}@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
                withTimeout(60_000) { client.state.first { it.recovery == MessengerRecovery.Ready } }
            }
            val room = directRoom(sender, receiver)
            verifyPair(sender, receiver, room)
            val senderId = checkNotNull(sender.state.value.userId)
            val receiverId = checkNotNull(receiver.state.value.userId)
            val before = "Default off $run"
            assertTrue(sender.sendMessage(before))
            withTimeout(60_000) { receiver.state.first { s -> s.messages.any { it.text == before } } }
            assertTrue(receiver.setChatSharing(receiverId, room, ChatSharing(delivery = true)))
            receiver.closeRoom()
            val observe = ChatSharing(read = true)
            assertTrue(sender.setChatSharing(senderId, room, observe))
            for (client in clients) withTimeout(60_000) {
                client.state.first { it.connection == MessengerConnection.Synced }
            }
            // Keep a margin between the emulator opt-in time and the host event timestamp.
            kotlinx.coroutines.delay(5_200)
            val text = "Background confirmation $run"
            assertTrue(sender.sendMessage(text))
            val confirmed = withTimeout(60_000) {
                sender.state.first { s -> s.messages.any { it.text == text && it.deviceDelivered } }
            }
            val message = confirmed.messages.single { it.text == text }
            assertTrue(message.own)
            assertEquals(MessengerDelivery.Sent, message.delivery)
            assertFalse(confirmed.messages.single { it.text == before }.deviceDelivered)
            assertFalse(confirmed.messages.any { it.text == "Device delivery confirmation" })
            val counts = sender.updateChatActivity(ChatVisit(senderId, room), null, false, observe).readCounts
            assertFalse(message.id in counts)
            assertNull(receiver.state.value.selectedRoomId)
            assertEquals(ChatSharing(delivery = true), receiver.chatSharing(receiverId, room))

            assertTrue(receiver.openRoom(room))
            assertTrue(receiver.setChatSharing(receiverId, room, ChatSharing(attachmentDelivery = true)))
            receiver.closeRoom()
            kotlinx.coroutines.delay(5_200)
            assertTrue(sender.sendAttachment(room, "fixture.txt", "text/plain", "sample".encodeToByteArray()))
            val delivered = withTimeout(60_000) {
                sender.state.first { s -> s.messages.any { it.attachment?.name == "fixture.txt" && it.deviceDelivered } }
            }.messages.single { it.attachment?.name == "fixture.txt" }
            assertNull(receiver.state.value.selectedRoomId)
            assertFalse(delivered.id in sender.updateChatActivity(ChatVisit(senderId, room), null, false, observe).readCounts)

            val contact = checkNotNull(sender.state.value.selectedRoom)
            val copy = ProfileCopy(name = "Test $run")
            assertTrue(sender.savePersonalInbox(senderId, PersonalInbox(name = "Test $run", about = "Excluded")))
            assertFalse(sender.sendProfileUpdate(senderId, contact, ProfileCopy(about = "Stale")))
            assertTrue(sender.sendProfileUpdate(senderId, contact, copy))
            assertTrue(receiver.openRoom(room))
            withTimeout(60_000) { receiver.state.first { s -> s.messages.any { it.text == copy.label(senderId) } } }
            assertFalse(receiver.state.value.messages.any { it.text.contains("Excluded") })
        } finally {
            clients.forEachIndexed { index, client ->
                client.close()
                MessengerSessionStore(context, namespaces[index]).clear()
                MessengerAlertPreferences(context, namespaces[index]).clearForSignOut()
            }
        }
    }
}
