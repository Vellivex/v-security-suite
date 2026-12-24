// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Three isolated Android accounts, three existing direct chats, no pair comparison.
 * The companion script checks the entire persisted room history after shutdown.
 */
@RunWith(AndroidJUnit4::class)
class MessengerPrivateRosterSynapseTest {
    @get:Rule val compose = createComposeRule()

    private val MatrixRepository.account get() = checkNotNull(state.value.userId)

    private suspend fun MatrixRepository.awaitRoster(id: String, step: String,
        condition: (PrivateRoster) -> Boolean): PrivateRoster {
        var result: PrivateRoster? = null
        withTimeoutOrNull(60_000L) {
            while (result == null) {
                assertNull("Unexpected pairing request", state.value.verification)
                assertNull("A direct conversation opened during group delivery", state.value.selectedRoomId)
                result = privateGroups().singleOrNull { it.id == id && condition(it) }
                if (result == null) delay(500L)
            }
        }
        return checkNotNull(result) { "Roster update did not arrive at step $step" }
    }

    private suspend fun MatrixRepository.sendText(id: String, text: String): Boolean =
        postPrivateGroup(id, JSONObject().put("msgtype", "m.text").put("body", text),
            System.currentTimeMillis() + ChatExpiry.Hour.millis)

    private fun PrivateRoster.hasText(sender: String, text: String): Boolean =
        messages.count { it.sender == sender && it.content.optString("body") == text } == 1

    @Test fun groupUsesOnlyExistingEncryptedContactsWithoutOpeningDirectMessages() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val nonce = UUID.randomUUID().toString().take(12)
        val namespaces = listOf("owner", "reader", "writer").map { "roster-$nonce-$it" }
        val clients = namespaces.map { MatrixRepository(context, sessionNamespace = it) }.toMutableList()
        var owner = clients.first()
        val reader = clients[1]
        val writer = clients[2]
        var active by mutableStateOf<MatrixRepository?>(null)
        var opened by mutableStateOf(false)
        val evidence = context.cacheDir.resolve("private-roster-test.json")
        evidence.delete()
        try {
            for ((index, client) in clients.withIndex()) {
                fixture.signIn(client, namespaces[index] + "@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
                withTimeout(60_000L) {
                    client.state.first { it.recovery == MessengerRecovery.Ready &&
                        it.connection == MessengerConnection.Synced }
                }
            }
            val contacts = clients.drop(1).associate { directRoom(owner, it) to it.account }
            assertEquals(2, contacts.size)
            val peerRoom = directRoom(writer,reader)
            assertFalse(peerRoom in contacts)
            clients.forEach { it.closeRoom() }
            val roomsBefore = clients.map { client -> client.state.value.rooms.map { it.id }.toSet() }
            assertEquals(listOf(2, 2, 2), roomsBefore.map { it.size })
            // Wait for normal background key setup, including unselected contacts.
            for ((index, client) in clients.withIndex()) {
                withTimeout(90_000L) {
                    do {
                        client.refreshRooms()
                        val state = client.state.value
                        assertNull(state.verification)
                        assertNull(state.selectedRoomId)
                        if (state.rooms.count { it.id in roomsBefore[index] && it.automaticReady && it.firstContact &&
                                it.peerVerified && it.contactKeyRevision != null && !it.isGroup &&
                                !it.contactKeyChanged } == roomsBefore[index].size &&
                            state.connection == MessengerConnection.Synced) break
                        delay(1_000L)
                    } while (true)
                }
            }
            val creator = owner.account
            val writerId = writer.account
            val participants = clients.map { it.account }.toSet()
            val title = "Hidden roster $nonce"
            val announce = "Protected group content $nonce"
            val reply = "Independent reply $nonce"
            val afterRemoval = "After removal $nonce"
            val name = "restricted-$nonce.txt"
            val caption = "Private file caption $nonce"
            val contents = "Confidential attachment $nonce"
            val audience = groupInviteContacts(owner.state.value).filter { it.id in contacts.values }
            assertEquals(2, audience.size)
            assertNull(owner.createPrivateGroup(title, audience + audience[0]))
            assertNull(owner.createPrivateGroup(title, audience.map {
                if (it.id == reader.account) it.copy(revision = ContactKeyRevision("obsolete")) else it
            }))
            assertTrue(owner.privateGroups().isEmpty())
            val id = checkNotNull(owner.createPrivateGroup(title, audience)) { "Group creation failed" }
            assertFalse(id in contacts)
            // Render the same inbox row and dialog used by MainActivity with real SDK state.
            compose.setContent {
                VxTheme {
                    active?.let { client ->
                        key(client) {
                            val state by client.state.collectAsState()
                            val groups by client.rosterGroups.collectAsState()
                            groups.singleOrNull { it.id == id }?.let { group ->
                                if (opened) PrivateRosterDialog(state, client, group) { opened = false }
                                else PrivateRosterRow(group) { opened = true }
                            }
                        }
                    }
                }
            }
            for (guest in clients.drop(1)) {
                guest.awaitRoster(id, "invitation") {
                    it.status == PrivateRosterStatus.Invited && it.creator == creator && it.title == title
                }
                assertFalse(guest.sendText(id, "Before approval $nonce"))
                if (guest === reader) {
                    compose.runOnIdle { active = reader }
                    compose.onNodeWithText("Review").assertIsDisplayed().performClick()
                    compose.onNodeWithText("Send").assertDoesNotExist()
                    compose.onNodeWithText("Join private group").assertIsEnabled().performClick()
                } else assertTrue(guest.acceptPrivateGroup(id))
                // Process each acceptance before the next one. Server send quotas still apply.
                owner.awaitRoster(id, "acceptance") { guest.account in it.members }
            }
            for (client in clients) client.awaitRoster(id, "full roster") {
                it.direct && it.status == PrivateRosterStatus.Joined && it.members.toSet() == participants
            }
            assertFalse(writer.removePrivateMember(id, reader.account))
            assertFalse(reader.privateReadOnly(id, writer.account, true))
            delay(10_500L)
            assertTrue(owner.privateReadOnly(id, reader.account, true))
            reader.awaitRoster(id, "read only") { reader.account in it.readOnly }
            assertFalse(reader.sendText(id, "Reader $nonce"))
            compose.onNodeWithText("Only other members can post.").assertIsDisplayed()
            compose.onNodeWithText("Send").assertDoesNotExist()
            compose.onNodeWithText("Attach").assertDoesNotExist()
            compose.onNodeWithText("Group voice call").assertDoesNotExist()
            compose.onNodeWithText("Group video call").assertDoesNotExist()
            compose.onNodeWithText("Members · 3").performClick()
            compose.onNodeWithText("Remove").assertDoesNotExist()
            compose.onNodeWithText("Chat").performClick()
            compose.onNodeWithText("Back").performClick()
            delay(10_500L)
            compose.runOnIdle { active = owner }
            compose.onNodeWithText("Open").assertIsDisplayed().performClick()
            compose.onNodeWithText("Attach").assertIsEnabled()
            compose.onNodeWithText("Voice").assertIsEnabled()
            compose.onNodeWithText("Group voice call").assertIsEnabled()
            compose.onNodeWithText("Group video call").assertIsEnabled()
            compose.onNodeWithText("28 days").performClick()
            compose.onNodeWithText("1 hour").assertIsDisplayed()
            compose.onNodeWithText("Send").assertIsNotEnabled()
            compose.onNode(hasSetTextAction()).performTextReplacement(announce)
            compose.onNodeWithText("Send").assertIsEnabled().performClick()
            for (guest in clients.drop(1)) guest.awaitRoster(id, "announcement") {
                it.hasText(creator, announce)
            }
            compose.runOnIdle { active = null }
            compose.waitForIdle()
            owner.awaitRoster(id, "acknowledged permissions") { it.awaiting.isEmpty() }
            // Stop the actual creator client. The reader must authenticate
            // this post directly, before the creator session is reopened.
            owner.close()
            delay(2_000L)
            assertTrue(writer.sendText(id, reply))
            val independent = reader.awaitRoster(id, "independent delivery while creator offline") {
                it.hasText(writer.account, reply)
            }
            // Keep the exact comparison from this post before closing the writer client.
            val replyKeyDigest = checkNotNull(independent.messages.single {
                it.sender == writerId && it.content.optString("body") == reply
            }.keyView).digest
            val comparison = reader.rosterKeyCheck(id, independent.revision)
            assertTrue("Three connected members should compare their current keys",comparison.available)
            assertFalse("Unexpected group key or role mismatch",comparison.different)
            assertEquals("Compare creator and writer independently",2,comparison.matching)
            owner = MatrixRepository(context, sessionNamespace = namespaces.first())
            clients[0] = owner
            assertTrue(owner.restore())
            withTimeout(60_000L) {
                owner.state.first { it.recovery == MessengerRecovery.Ready &&
                    it.connection == MessengerConnection.Synced && it.rooms.count { room -> room.id in contacts } == 2 }
            }
            owner.awaitRoster(id, "creator catches up") { it.hasText(writer.account, reply) }
            delay(10_500L)
            val revision = owner.privateGroups().single { it.id == id }.revision
            val file = MessengerMediaDraft(name, "text/plain", contents.encodeToByteArray())
            assertFalse(reader.postPrivateMedia(id, revision, file, caption, ChatExpiry.Hour.millis))
            assertTrue(owner.postPrivateMedia(id, revision, file, caption, ChatExpiry.Hour.millis))
            val receivedHashes = mutableSetOf<String>()
            for (guest in clients.drop(1)) {
                val group = guest.awaitRoster(id, "file") { it.hasText(creator, caption) }
                val attachment = group.messages.single { it.content.optString("filename") == name }
                assertArrayEquals(contents.encodeToByteArray(), guest.readPrivateMedia(id, attachment.id))
                // Export only the checksum of the ciphertext, never its decryption key.
                receivedHashes.add(attachment.content.getJSONObject("file").getJSONObject("hashes").getString("sha256"))
            }
            assertEquals(1, receivedHashes.size)
            // This fixture tests only delivery of the call invitation. The conference
            // suite separately exercises the authenticated ticket and media session.
            delay(10_500L)
            val audienceBefore = writer.privateGroups().single { it.id == id }
            val call = PrivateCallInvite.create(privateCallScope(id, creator, audienceBefore.members, revision), true)
            assertFalse(reader.postPrivateGroup(id, call.content(), call.expires, revision))
            assertTrue(writer.postPrivateGroup(id, call.content(), call.expires, revision))
            for (client in clients) client.awaitRoster(id, "confirmed call invitation") {
                call.fits(it, client.account)
            }
            delay(10_500L)
            assertTrue(owner.removePrivateMember(id, reader.account))
            for (client in listOf(owner, writer)) {
                val updated = client.awaitRoster(id, "revocation") { reader.account !in it.members }
                assertFalse(call.fits(updated, client.account))
            }
            withTimeout(60_000L) {
                while (reader.privateGroups().any { it.id == id }) delay(500L)
            }
            owner.awaitRoster(id, "acknowledged removal") { it.awaiting.isEmpty() && reader.account !in it.members }
            // Reopen the remaining recipient's account after sending. Do not open the
            // direct chat to recover an invitation or force a timeline read.
            writer.close()
            delay(10_500L)
            assertTrue(owner.sendText(id, afterRemoval))
            delay(3_000L)
            val restored = MatrixRepository(context, sessionNamespace = namespaces.last())
            clients[2] = restored
            assertTrue(restored.restore())
            withTimeout(60_000L) {
                restored.state.first { it.recovery == MessengerRecovery.Ready &&
                    it.connection == MessengerConnection.Synced && it.rooms.any { room -> room.id in contacts } }
            }
            assertEquals(writerId, restored.account)
            restored.awaitRoster(id, "new audience after restart") {
                it.hasText(creator, afterRemoval) && it.hasText(creator, announce) && reader.account !in it.members
            }
            assertFalse(reader.privateGroups().any { it.id == id && it.hasText(creator, afterRemoval) })
            assertFalse(reader.sendText(id, "Removed member $nonce"))
            assertEquals(roomsBefore, clients.map { it.state.value.rooms.map { room -> room.id }.toSet() })
            assertTrue(clients.none { client -> client.state.value.rooms.any { it.isGroup } })
            // Only synthetic data. Never export Matrix credentials, room keys, logs or message history.
            evidence.writeText(JSONObject().put("owner", creator).put("contacts", JSONObject(contacts))
                .put("peerRoom",peerRoom)
                .put("private", JSONArray(listOf(id, title, announce, reply, afterRemoval, name, caption,
                    contents, PRIVATE_ROSTER_FIELD, PRIVATE_CALL_FIELD, call.scope, call.slot, call.proofId,
                    "com.vellivex.member_keys.v1",replyKeyDigest)))
                .put("fixtureFile", contents)
                .put("ciphertextSha256", receivedHashes.single())
                .toString())
        } finally {
            clients.forEach { it.close() }
            for (namespace in namespaces) {
                MessengerSessionStore(context, namespace).clear()
                MessengerAlertPreferences(context, namespace).clearForSignOut()
            }
        }
    }
}
