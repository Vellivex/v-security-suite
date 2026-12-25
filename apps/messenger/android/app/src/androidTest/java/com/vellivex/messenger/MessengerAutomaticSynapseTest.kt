// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Two isolated Android Keystore and SDK namespaces on the local synthetic stack. */
@RunWith(AndroidJUnit4::class)
class MessengerAutomaticSynapseTest {
    @Test fun automaticConversationSurvivesRestartWithoutManualVerification() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val run = UUID.randomUUID().toString().take(12)
        val senderKey = "automatic-a-$run"
        val recipientKey = "automatic-b-$run"
        val sender = MatrixRepository(context,sessionNamespace = senderKey)
        var recipient = MatrixRepository(context,sessionNamespace = recipientKey)
        val storage = MessengerSessionStore(context,recipientKey)
        try {
            for ((client,namespace) in listOf(sender to senderKey,recipient to recipientKey)) {
                fixture.signIn(client,"$namespace@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
                withTimeout(60_000) {
                    client.state.first { it.recovery == MessengerRecovery.Ready &&
                        it.connection == MessengerConnection.Synced }
                }
            }
            val room = directRoom(sender,recipient)
            val from = checkNotNull(sender.state.value.userId)
            val to = checkNotNull(recipient.state.value.userId)
            assertTrue(sender.openRoom(room))
            assertTrue(recipient.openRoom(room))
            awaitAutomaticContact(sender,room)
            awaitAutomaticContact(recipient,room)

            val first = "Automatic opening $run"
            val response = "Automatic reply $run"
            assertTrue(sender.sendMessage(first))
            val received = expectProtected(recipient,from,first)
            assertTrue(recipient.sendMessage(response))
            expectProtected(sender,to,response)
            assertNull(sender.state.value.verification)
            assertNull(recipient.state.value.verification)

            recipient.close()
            val record = checkNotNull(storage.read())
            record.storeKey.fill(0)
            val serverCopy = fixture.readEvent(record.session.accessToken,room,received.id)
            assertEquals("m.room.encrypted",serverCopy.getString("type"))
            assertFalse(serverCopy.toString().contains(first))
            assertTrue(serverCopy.getJSONObject("content").getString("ciphertext").isNotBlank())
            // Inspect the existing authenticated record without changing it.
            val api = MessengerSafetyHttp(MessengerEmailAuth(context),record.session)
            val pair = api.protectedPairs(room,mapOf(from to api.checkContactCode(from))).getValue(from)
            val reopened = checkNotNull(storage.protectedStore(record.storeId,automaticStoreRoom(room,from))
                .readAutomatic(pair))
            assertTrue(reopened.ready)
            assertFalse(reopened.pending)
            val other = ProtectedPair(to,from,room,pair.mine,pair.other,pair.tag,protectedDigest("other device"))
            assertTrue(runCatching {
                storage.protectedStore(record.storeId,automaticTrustRoom(from)).pinAutomaticTrust(other)
            }.isFailure)
            storage.protectedStore(record.storeId,automaticTrustRoom(from)).pinAutomaticTrust(pair)

            val offline = "Offline automatic message $run"
            assertTrue(sender.sendMessage(offline))
            recipient = MatrixRepository(context,sessionNamespace = recipientKey)
            assertTrue(recipient.restore())
            withTimeout(60_000) {
                recipient.state.first { state -> state.recovery == MessengerRecovery.Ready &&
                    state.rooms.any { it.id == room && it.membership == MessengerMembership.Joined && it.encrypted } }
            }
            assertTrue(recipient.openRoom(room))
            awaitAutomaticContact(recipient,room)
            val later = expectProtected(recipient,from,offline)
            assertNotEquals(received.id,later.id)
            assertEquals(received.id,expectProtected(recipient,from,first).id)
            assertNull(recipient.state.value.verification)
            val resumed = "Reopened automatic reply $run"
            assertTrue(recipient.sendMessage(resumed))
            expectProtected(sender,to,resumed)
            // Enabling strict mode applies to an existing trusted-on-first-use
            // relationship, including a direct repository call outside the UI.
            sender.closeRoom()
            assertTrue(sender.setVerifiedOnly(from, true))
            assertTrue(MessengerAlertPreferences(context, senderKey).verifiedOnly)
            assertTrue(sender.openRoom(room))
            assertFalse(sender.state.value.canSend)
            val rejected = "Unconfirmed message $run"
            assertFalse(sender.sendMessage(rejected))
            assertFalse(sender.state.value.messages.any { it.text == rejected })
            // A voluntary comparison must not strand a working conversation
            // on the Matrix session created before the contact was verified.
            verifyPair(sender,recipient,room)
            val checked = "After comparison $run"
            val returned = "Confirmed reply $run"
            assertTrue(sender.sendMessage(checked))
            expectProtected(recipient,from,checked)
            assertFalse(recipient.state.value.messages.any { it.text == rejected })
            assertTrue(recipient.sendMessage(returned))
            expectProtected(sender,to,returned)
            recipient.closeRoom()
            assertTrue(recipient.openRoom(room))
            assertEquals(received.id,expectProtected(recipient,from,first).id)
            expectProtected(recipient,from,checked)
        } finally {
            sender.close()
            recipient.close()
            for (namespace in listOf(senderKey,recipientKey)) {
                MessengerSessionStore(context,namespace).clear()
                MessengerAlertPreferences(context,namespace).clearForSignOut()
            }
        }
    }

    @Test fun restrictedGroupExchangesKeysWithoutGivingReadersPostingRights() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val run = UUID.randomUUID().toString().take(12)
        val names = listOf("writer","reader1","reader2").map { "restricted-$run-$it" }
        val clients = names.map { MatrixRepository(context,sessionNamespace = it) }
        val owner = clients.first()
        val readers = clients.drop(1)
        try {
            for ((index,client) in clients.withIndex()) {
                fixture.signIn(client,names[index] + "@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
                withTimeout(60_000) {
                    client.state.first { it.recovery == MessengerRecovery.Ready &&
                        it.connection == MessengerConnection.Synced }
                }
            }
            val actor = checkNotNull(owner.state.value.userId)
            for (reader in readers) {
                val contact = directRoom(owner,reader)
                assertTrue(owner.openRoom(contact))
                awaitAutomaticContact(owner,contact)
                // Synapse charges room creation, setup events and posts against the same
                // limit. Leave a refill interval after each new direct conversation.
                delay(5_200)
            }
            val group = checkNotNull(owner.createGroup("Read only $run",readers.map { checkNotNull(it.state.value.userId) }))
            withTimeout(60_000) { owner.state.first { view -> view.rooms.any { it.id == group && it.members.size == 3 } } }
            assertTrue(owner.openRoom(group))
            val permissions = checkNotNull(owner.groupDetails(group))
            assertTrue(owner.editGroup(permissions,GroupChange(GroupEdit.AdminPosting)))
            withTimeout(60_000) {
                while (owner.groupDetails(group)?.roles?.restricted != true) delay(300L)
            }
            for (reader in readers) {
                withTimeout(60_000) { reader.state.first { view ->
                    view.rooms.any { it.id == group && it.membership == MessengerMembership.Invited }
                } }
                assertTrue(reader.joinRoom(group))
                assertTrue(reader.openRoom(group))
                withTimeout(60_000) { reader.state.first {
                    it.selectedRoom?.let { room -> room.id == group && !room.canPost &&
                        room.membership == MessengerMembership.Joined } == true
                } }
            }
            withTimeout(90_000) { owner.state.first { view ->
                view.selectedRoom?.members?.count { it.membership == MessengerMembership.Joined } == 3
            } }
            awaitAutomaticContact(owner,group)
            val ready = RestrictedAnnouncementReadiness(actor, group,
                clients.map { checkNotNull(it.state.value.userId) }.toSet())
            val settled = kotlinx.coroutines.withTimeoutOrNull(90_000L) {
                do {
                    delay(5_200)
                    owner.refreshRooms()
                    val state = owner.state.value
                    assertNull("Unexpected verification while settling the group", state.verification)
                } while (!ready.observe(state, owner.timerRefreshPending(group)))
                true
            }
            check(settled == true) { "Restricted group did not settle. " + owner.setupTestStatus(group) }
            // A failed send may already have committed. Never retry this announcement.
            val body = "Protected announcement $run"
            check(owner.sendMessage(body)) { "Restricted send failed. " + owner.setupTestStatus(group) }
            for (reader in readers) {
                expectProtected(reader,actor,body)
                assertFalse(reader.state.value.canSend)
                assertFalse(reader.sendMessage("reader post $run"))
                assertNull(reader.state.value.verification)
            }
            assertFalse(owner.state.value.messages.any { it.text == "reader post $run" })
        } finally {
            clients.forEach { it.close() }
            for (namespace in names) {
                MessengerSessionStore(context,namespace).clear()
                MessengerAlertPreferences(context,namespace).clearForSignOut()
            }
        }
    }

    private suspend fun expectProtected(client: MatrixRepository, sender: String, text: String): MessengerMessage {
        val view = kotlinx.coroutines.withTimeoutOrNull(60_000) {
            client.state.first { state ->
                state.messages.any { it.text == text && it.delivery == MessengerDelivery.Received }
            }
        }
            ?: error("Protected event absent. " + client.setupTestStatus(checkNotNull(client.state.value.selectedRoomId)))
        assertFalse(view.messages.any { it.text == AUTOMATIC_NOTICE })
        val row = view.messages.single { it.text == text }
        assertEquals(sender,row.sender)
        assertFalse(row.own)
        assertTrue(row.automaticProtected)
        assertTrue(row.id.startsWith('$'))
        return row
    }
}

internal suspend fun awaitAutomaticContact(client: MatrixRepository, room: String) {
    val completed = kotlinx.coroutines.withTimeoutOrNull(90_000) {
        while (true) {
            val state = client.state.value
            assertNull("First contact opened a verification dialog",state.verification)
            val current = state.selectedRoom
            if (current?.id == room && current.automaticReady && current.firstContact && state.canSend) break
            delay(1_000)
            client.refreshRooms()
        }
        true
    }
    check(completed == true) { "Automatic contact setup timed out: " + client.setupTestStatus(room) }
}
