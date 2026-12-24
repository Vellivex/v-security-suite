// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.ClientBuilder

/** Real SDK, Android Keystore and loopback Synapse. Only the two public sidecars are replaced. */
@RunWith(AndroidJUnit4::class)
class MessengerSealedSynapseTest {
    private val MatrixRepository.account get() = checkNotNull(state.value.userId)
    private val MatrixRepository.selection get() = checkNotNull(state.value.selectedRoom)

    private suspend fun MatrixRepository.synced() = withTimeout(60_000L) {
        state.first { it.recovery == MessengerRecovery.Ready && it.connection == MessengerConnection.Synced }
    }

    private suspend fun MatrixRepository.openSealed(room: String) {
        if (state.value.selectedRoomId != room) assertTrue(openRoom(room))
        awaitAutomaticContact(this,room)
        withTimeout(90_000L) {
            while (sealedState(account,selection)?.ready != true) {
                delay(500L)
                assertNull(state.value.verification)
            }
        }
    }

    private suspend fun connect(left: MatrixRepository, right: MatrixRepository): String {
        val id = directRoom(left,right)
        assertTrue(left.openRoom(id))
        assertTrue(right.openRoom(id))
        left.openSealed(id)
        right.openSealed(id)
        return id
    }

    private suspend fun MatrixRepository.received(from: String, text: String): String {
        val messages = withTimeout(60_000L) {
            state.first { view -> view.messages.any { it.text == text && it.delivery == MessengerDelivery.Received } }
        }.messages
        val row = messages.single { it.text == text }
        assertTrue(row.sender == from && !row.own && row.automaticProtected && row.sealedDelivery)
        assertTrue(row.id.startsWith("\$sealed-"))
        assertFalse(messages.any { it.text == AUTOMATIC_NOTICE })
        return row.id
    }

    private suspend fun MatrixRepository.awaitGroup(id: String, predicate: (PrivateRoster) -> Boolean) {
        withTimeout(90_000L) {
            while (privateGroups().none { it.id == id && predicate(it) }) {
                assertNull(state.value.selectedRoomId)
                assertNull(state.value.verification)
                delay(500L)
            }
        }
    }

    @Test fun sealedTransportSurvivesLostReplyRestartAndPrivateGroupFanOut() = runBlocking<Unit> {
        val local = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val nonce = UUID.randomUUID().toString().take(12)
        val names = listOf("owner","reader","writer").map { "sealed-fixture-$nonce-$it" }
        val box = InMemoryMailbox()
        fun repository(name: String) = MatrixRepository(context,name,{ ClientBuilder() },sealedFixture = box)
        assertThrows(IllegalArgumentException::class.java) { repository("default") }
        assertThrows(IllegalArgumentException::class.java) { repository("other-namespace") }
        val clients = names.map(::repository).toMutableList()
        val sender = clients.first()
        var reader = clients[1]
        val writer = clients.last()
        try {
            for ((index, client) in clients.withIndex()) {
                local.signIn(client,names[index]+"@example.test")
                local.createRecoveryFor(client).fill('\u0000')
                client.synced()
            }
            val room = connect(sender,reader)
            val first = "Sealed direct $nonce"
            assertTrue(sender.sendMessage(first))
            val firstId = reader.received(sender.account,first)
            assertTrue(sender.state.value.messages.single { it.text == first }.let {
                it.own && it.automaticProtected && it.sealedDelivery && it.id == firstId
            })

            // The mailbox accepted a message but its reply was lost. Retrying
            // must use precisely the original ID and ciphertext, including offline.
            val recipient = reader.account
            reader.close()
            val offline = "Sealed offline $nonce"
            box.loseReply(recipient)
            assertFalse(sender.sendMessage(offline))
            val outstanding = checkNotNull(sender.sealedState(sender.account,sender.selection)?.pending)
            assertFalse(sender.sendMessage("Other draft $nonce"))
            assertTrue(sender.resolveSealed(sender.account,sender.selection,outstanding,true))
            assertNull(sender.sealedState(sender.account,sender.selection)?.pending)
            assertTrue(box.retried())
            reader = repository(names[1])
            clients[1] = reader
            assertTrue(reader.restore())
            reader.synced()
            reader.openSealed(room)
            assertEquals(firstId, reader.received(sender.account,first))
            assertEquals(outstanding, reader.received(sender.account,offline))
            val response = "Sealed reply $nonce"
            assertTrue(reader.sendMessage(response))
            sender.received(recipient,response)
            assertFalse(reader.state.value.messages.any { it.text == "Other draft $nonce" })
            sender.closeRoom()
            reader.closeRoom()

            // Establish all three direct relationships. Invitations and posts
            // travel over sealed direct channels while all chats remain closed.
            for (other in listOf(sender,reader)) {
                connect(other,writer)
                other.closeRoom()
                writer.closeRoom()
            }
            val members = clients.map { it.account }.toSet()
            val audience = groupInviteContacts(sender.state.value).filter { it.id in members }
            assertEquals(2,audience.size)
            val group = checkNotNull(sender.createPrivateGroup("Sealed group $nonce",audience))
            for (guest in clients.drop(1)) {
                guest.awaitGroup(group) { it.status == PrivateRosterStatus.Invited && it.creator == sender.account }
                assertTrue(guest.acceptPrivateGroup(group))
                sender.awaitGroup(group) { guest.account in it.members }
            }
            for (client in clients) client.awaitGroup(group) {
                it.direct && it.status == PrivateRosterStatus.Joined && it.members.toSet() == members
            }
            sender.awaitGroup(group) { it.awaiting.isEmpty() }
            val prior = clients.drop(1).associate { it.account to box.count(it.account) }
            val text = "Sealed roster post $nonce"
            assertTrue(sender.postPrivateGroup(group, JSONObject().put("msgtype","m.text").put("body",text),
                System.currentTimeMillis() + ChatExpiry.Hour.millis))
            for (guest in clients.drop(1)) {
                guest.awaitGroup(group) { g ->
                    g.messages.count { it.sender == sender.account && it.content.optString("body") == text } == 1
                }
                assertTrue(box.count(guest.account) > prior.getValue(guest.account))
            }
            reader.openSealed(room)
            assertEquals(outstanding, reader.received(sender.account,offline))
            assertFalse(reader.state.value.messages.any { it.text == text || it.text.contains("Sealed group $nonce") })
            withTimeout(45_000L) { while (!box.drained()) delay(250L) }
            assertTrue(box.hasThreePairs())
        } finally {
            clients.forEach { it.close() }
            names.forEach {
                MessengerSessionStore(context,it).clear()
                MessengerAlertPreferences(context,it).clearForSignOut()
            }
            box.clear()
        }
    }
}

/** Holds synthetic ciphertext only. Never takes a Matrix credential or an endpoint. */
private class InMemoryMailbox : SealedTestMailbox {
    private class Box(val owner: String, val device: String, val read: String, val access: String) {
        val accepted = mutableMapOf<String,String>()
        val inbox = linkedMapOf<String,String>()
    }
    private val boxes = mutableMapOf<String,Box>()
    private val account = Regex("@vx_[0-9a-f]{32}:vellivex-dev[.]local")
    private var failFor: String? = null
    private var dropped: String? = null
    private var duplicate = false
    @Synchronized fun loseReply(recipient: String) { failFor = recipient }
    @Synchronized fun retried() = duplicate
    @Synchronized fun drained() = boxes.values.all { it.inbox.isEmpty() }
    @Synchronized fun hasThreePairs() = boxes.values.groupingBy { it.owner }.eachCount().let {
        it.size == 3 && it.values.all { count -> count == 2 }
    }
    @Synchronized fun count(user: String) = boxes.values.filter { it.owner == user }.sumOf { it.accepted.size }
    @Synchronized fun clear() { boxes.clear(); dropped = null; failFor = null }

    @Synchronized override fun manage(operation: String, owner: String, device: String, payload: JSONObject): JSONObject {
        check(account.matches(owner) && device.isNotBlank())
        sealedRequestFields(operation,"synthetic",payload)
        val name = payload.getString("mailbox")
        val read = payload.getString("read")
        val raw = Base64.getUrlDecoder().decode(read)
        check(raw.size == 32 && Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(raw)) == name)
        val box = if (operation == "provision") boxes.getOrPut(name) {
            Box(owner,device,read,payload.getString("access"))
        } else boxes.getValue(name)
        check(box.owner == owner && box.device == device && box.read == read)
        when (operation) {
            "provision" -> check(box.access == payload.getString("access"))
            "poll" -> {
                val messages = JSONArray()
                for ((id,data) in box.inbox.entries.take(1)) messages.put(JSONObject().put("id",id).put("data",data))
                return JSONObject().put("messages",messages).put("more",box.inbox.size > 1)
            }
            "ack" -> {
                val ids = payload.getJSONArray("ids")
                check(ids.length() in 1..32)
                for (index in 0 until ids.length()) {
                    val id = ids.getString(index)
                    check(id in box.accepted)
                    box.inbox.remove(id)
                }
            }
            else -> error("Unexpected management call")
        }
        return JSONObject().put("ok",true)
    }

    @Synchronized override fun deposit(payload: JSONObject) {
        check("Authorization" !in sealedRequestFields("send",null,payload))
        val box = boxes.getValue(payload.getString("mailbox"))
        check(box.access == payload.getString("access"))
        val id = payload.getString("id")
        val data = payload.getString("data")
        check(Base64.getUrlDecoder().decode(id).size == 16)
        check(Base64.getUrlDecoder().decode(data).size in 32..65_536)
        if (id in box.accepted) {
            check(box.accepted[id] == data)
            if (id == dropped) duplicate = true
            return
        }
        check(boxes.values.none { id in it.accepted })
        box.accepted[id] = data
        box.inbox[id] = data
        if (box.owner == failFor) {
            failFor = null
            dropped = id
            throw IOException("Simulated lost reply")
        }
    }

    // Empty public test vector from MessengerTransparencyTest. The actual
    // snapshot verifier, SDK identities and checkpoint comparisons still run.
    override fun snapshot(previous: String?) = MessengerTransparency(
        "messenger.vellivex.com/keys/v1+55668213+AaLipfpxikc1JwJo3RY00UZwIA9bUVnLdLjaroLwkEek"
    ).verify(JSONObject().put("leaves","").put("checkpoint",
        "messenger.vellivex.com/keys/v1\n0\n47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU=\n\n" +
        "— messenger.vellivex.com/keys/v1 VWaCEwjlRpUJX+iszG2Cj3DnMqinvX0QqgCt9CgbqN0ZjLSdXJxszf6nhnQ6GdN8YS9dvpkAvptKCtUsR5+Hvd6syg8=\n"
    ),previous)

    override fun syntheticLogId(localId: String): String {
        check(account.matches(localId))
        return localId.substringBefore(':') + ":messenger.vellivex.com"
    }
}
