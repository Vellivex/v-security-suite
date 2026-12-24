package com.vellivex.messenger

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.MediaSource

/** Three independent Matrix accounts and device stores on a fresh loopback-only Synapse. */
@RunWith(AndroidJUnit4::class)
class MessengerGroupSynapseTest {
    @get:org.junit.Rule val locationPermission: androidx.test.rule.GrantPermissionRule =
        androidx.test.rule.GrantPermissionRule.grant(android.Manifest.permission.ACCESS_COARSE_LOCATION)

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.TIRAMISU)
    fun threeMembersExchangeAttributedCiphertextAfterVerifyingTheirContacts() = runBlocking<Unit> {
        val fixture = localFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val run = UUID.randomUUID().toString().take(16)
        val namespaces = listOf("alice", "bob", "carol").map { "group-$run-$it" }
        check(!MessengerSessionStore(context, "default").exists()) { "Group fixture requires a fresh synthetic receiver" }
        val receiver = (context.applicationContext as MessengerApplication).repository
        val clients = listOf(MatrixRepository(context, namespaces.first()), receiver, MatrixRepository(context, namespaces.last()))
        val (alice, bob, carol) = clients

        try {
            for ((index, client) in clients.withIndex()) {
                fixture.signIn(client, "${namespaces[index]}@example.test")
                fixture.createRecoveryFor(client).fill('\u0000')
                client.await("recovery readiness") { it.recovery == MessengerRecovery.Ready }
            }
            val aliceBob = directRoom(alice, bob)
            val aliceCarol = directRoom(alice, carol)
            val bobCarol = directRoom(bob, carol)
            exerciseAccountPins(alice, carol, aliceCarol)
            assertFalse("Decline on a joined room must fail", alice.declineInvitation(aliceBob))
            assertTrue(alice.openRoom(aliceBob))
            assertTrue(bob.openRoom(aliceBob))
            for (client in listOf(alice, bob)) awaitAutomaticContact(client, aliceBob)
            val firstBytes = "Before comparing codes $run".encodeToByteArray()
            assertTrue(alice.sendAttachment(aliceBob, "sample.txt", "text/plain", firstBytes))
            val automatic = bob.await("automatically protected direct file") { state ->
                state.messages.any { it.attachment?.name == "sample.txt" && it.automaticProtected }
            }.messages.single { it.attachment?.name == "sample.txt" }
            assertArrayEquals(firstBytes, bob.readAttachment(aliceBob, automatic.id))
            assertFalse(alice.sendAttachment(aliceBob, "wrong-recipient.txt", "text/plain", firstBytes,
                expectedOwner = alice.userId, expectedPeer = carol.userId))
            assertFalse(alice.checkCallPeer(aliceBob, carol.userId))
            verifyPair(alice, bob, aliceBob)
            checkDirectChatActivity(alice, bob, aliceBob)
            assertTrue(alice.checkCallPeer(aliceBob, bob.userId))
            val (callEventId, callSecret) = checkDirectCallInvitation(alice, bob, aliceBob)
            val binary = ByteArray(2203) { index -> (index * 71).toByte() }
            val caption = "Synthetic attachment $run"
            assertTrue("Verified direct file did not send", alice.sendAttachment(aliceBob, "report.txt", "text/plain", binary, caption = caption))
            val file = bob.await("verified file") { state ->
                state.messages.any { it.attachment?.name == "report.txt" && it.text == caption }
            }.messages.single { it.text == caption }
            assertTrue(file.automaticProtected)
            assertEquals(MessengerAttachmentKind.File, file.attachment?.kind)
            assertArrayEquals(binary, bob.readAttachment(aliceBob, file.id))
            assertNull("Wrong room could fetch media", bob.readAttachment(aliceCarol, file.id))
            val directSample = "Synthetic direct message $run"
            assertTrue("Verified direct conversation stopped sending", alice.sendMessage(directSample))
            val direct = bob.await("verified direct message") { it.messages.any { item -> item.text == directSample } }
            assertEquals(alice.userId, direct.messages.single { it.text == directSample }.sender)
            val invitees = listOf(bob.userId, carol.userId)
            val groupName = "Test group $run"
            assertNull("Creator cannot include the same account twice", alice.createGroup(groupName, listOf(bob.userId, bob.userId)))
            alice.await("pinned contact before optional comparison") { state ->
                state.rooms.any { it.id == aliceCarol && it.firstContact && !it.contactKeyChanged }
            }
            verifyPair(alice, carol, aliceCarol)
            // Private list fan-out takes place only over established direct rooms.
            alice.await("completed comparison before returning to inbox") {
                it.verification?.stage == MessengerVerificationStage.Done && it.verification.userId == carol.userId &&
                    it.connection == MessengerConnection.Synced && !it.busy
            }
            alice.cancelVerification()
            assertNull(alice.state.value.verification)
            alice.closeRoom()
            val beforeCopies = alice.state.value.rooms.map { it.id }.toSet()
            val list = listOf(aliceBob, aliceCarol).map { target -> alice.state.value.rooms.single { it.id == target } }
            assertTrue(alice.state.value.privateListReady(alice.userId, list))
            val copyBody = "Only private copies $run"
            assertFalse(alice.sendPrivateCopy(alice.userId,
                list.first().copy(contactKeyRevision = ContactKeyRevision("stale")), copyBody, ChatExpiry.Day) { true })
            assertFalse(alice.sendPrivateCopy(alice.userId, list.first(), copyBody, ChatExpiry.Day) { false })
            for ((index, client) in listOf(bob, carol).withIndex()) {
                val contact = list[index]
                assertTrue(client.openRoom(contact.id))
                assertTrue(alice.sendPrivateCopy(alice.userId, contact, copyBody, ChatExpiry.Day) { true })
                val received = client.await("private timed copy") { current ->
                    current.messages.any { it.text == copyBody && it.expiresAt != null }
                }.messages.single { it.text == copyBody }
                assertEquals(alice.userId, received.sender)
                assertTrue(requireNotNull(received.expiresAt) <= received.timestampMillis + ChatExpiry.Day.millis)
            }
            assertEquals(beforeCopies, alice.state.value.rooms.map { it.id }.toSet())
            assertTrue(alice.openRoom(aliceCarol))
            val choices = groupInviteContacts(alice.state.value).filter { it.id in invitees }
            assertEquals(invitees.toSet(), choices.map { it.id }.toSet())
            val stale = choices.map { if (it.id == bob.userId) it.copy(revision = ContactKeyRevision("obsolete")) else it }
            assertNull("Queued invitation followed a different key", alice.createReviewedGroup(groupName, stale))
            val group = checkNotNull(alice.createReviewedGroup(groupName, choices)) { "Group creation failed" }

            for (member in listOf(bob, carol)) {
                member.await("group invitation") { state ->
                    state.rooms.any { it.id == group && it.isGroup && it.encrypted &&
                        it.membership == MessengerMembership.Invited && it.title == PRIVATE_GROUP_NAME }
                }
                assertTrue("Could not preview group invitation", member.openRoom(group))
                assertFalse("Invite preview enables sending", member.state.value.canSend)
                assertFalse("A pending invite could send", member.sendMessage("pending $run"))
                assertTrue("Could not accept the group invitation", member.joinRoom(group))
            }
            assertTrue(bob.openRoom(group))
            bob.await("joined group roster") { state ->
                state.selectedRoom?.let { room ->
                    room.id == group && room.members.any { it.userId == carol.userId && it.membership == MessengerMembership.Joined }
                } == true
            }
            for (client in clients) {
                assertTrue(client.openRoom(group))
                client.await("joined room ready for automatic group setup") {
                    it.selectedRoomId == group && it.canSend &&
                        it.selectedRoom?.members?.count { member -> member.membership == MessengerMembership.Joined } == 3
                }
            }
            // Invitations showed only the generic name. A joined phone can now decrypt
            // the profile before Bob and Carol optionally compare their contact codes.
            bob.await("encrypted group name before optional comparison") { state ->
                state.selectedRoom?.let { it.id == group && it.title == groupName && it.firstContact } == true
            }
            val beforeComparison = "Group attachment before optional identity comparison $run"
            assertTrue(bob.sendAttachment(group, "private.mp4", "video/mp4", binary, caption = beforeComparison))
            val ids = clients.map { client ->
                val message = client.await("one protected group attachment") { state ->
                    state.messages.any { it.text == beforeComparison && it.automaticProtected }
                }.messages.single { it.text == beforeComparison }
                assertArrayEquals(binary, client.readAttachment(group, message.id))
                message.id
            }
            assertEquals(1, ids.distinct().size)
            val staleGroup = checkNotNull(bob.state.value.selectedRoom).let { it.copy(members = it.members.dropLast(1)) }
            assertFalse(bob.sendAttachment(group, "stale.mp4", "video/mp4", binary,
                expectedOwner = bob.userId, expectedAudience = staleGroup))
            val fictionalFix = checkNotNull(locationFix(12.34567, -23.45678, 10f, false, android.os.SystemClock.elapsedRealtime()))
            assertNull(bob.sendLocation(bob.userId, staleGroup, fictionalFix))
            verifyPair(bob, carol, bobCarol)
            checkPrivateReplies(context, namespaces.first(), fixture, clients, aliceBob, aliceCarol, bobCarol, run)
            for (member in clients) {
                assertTrue("Could not open joined group", member.openRoom(group))
                member.await("verified encrypted group") {
                    it.selectedRoom?.let { room ->
                        room.id == group && room.isGroup && room.peerId == null && room.encrypted &&
                            room.title == groupName && room.peerVerified
                    } == true && it.canSend
                }
            }

            val tokenRecord = checkNotNull(MessengerSessionStore(context, namespaces.first()).read())
            val auditToken = tokenRecord.session.accessToken
            tokenRecord.storeKey.fill(0)
            checkEncryptedGroupProfile(fixture, clients, group, auditToken, run)
            exerciseEncryptedLocation(fixture, alice, bob, group, auditToken, fictionalFix)
            exerciseEncryptedGroupPolls(fixture, clients, group, aliceBob, run, auditToken)
            val callEvent = fixture.readEvent(auditToken, aliceBob, callEventId)
            assertEquals("m.room.encrypted", callEvent.getString("type"))
            assertFalse("The room exposed the call secret", callEvent.toString().contains(callSecret))
            assertFalse(alice.checkCallPeer(group, bob.userId))
            assertFalse(alice.sendCallInvite(group, newMessengerCallInvite(group, alice.userId, bob.userId, false)))
            assertNull("A direct room was treated as a group call", alice.checkedGroupCallRoom(aliceBob))
            exerciseGroupCallAdmission(context, carol, namespaces.last(), group, aliceBob)
            val originalBinding = exerciseGroupCall(context, fixture, clients, listOf(namespaces.first(), "default", namespaces.last()), group, auditToken)
            delay(5_200)
            exerciseVerifiedGroupVoiceMedia(context, clients, listOf(namespaces.first(), "default", namespaces.last()), group)
            val roomFileEvent = fixture.readEvent(auditToken, aliceBob, file.id)
            assertEquals("m.room.encrypted", roomFileEvent.getString("type"))
            assertFalse(roomFileEvent.toString().contains("report.txt"))
            assertFalse(roomFileEvent.toString().contains(caption))
            exerciseMediaInterop(context, fixture, run)
            val media = listOf(
                "image/png" to MessengerAttachmentKind.Image, "image/gif" to MessengerAttachmentKind.Gif,
                "video/mp4" to MessengerAttachmentKind.Video, "audio/ogg" to MessengerAttachmentKind.Audio,
                "audio/mp4" to MessengerAttachmentKind.Voice,
            )
            for ((mime, kind) in media) {
                if (kind == MessengerAttachmentKind.File) {
                    val joined = requireNotNull(carol.state.value.selectedRoom?.groupDeliveryAudience(carol.userId))
                    assertTrue(carol.setChatSharing(carol.userId, group, ChatSharing(groupAttachmentDelivery = true), joined))
                }
                // Keep synthetic sends within Synapse's default 0.2 messages/second token refill.
                // The same account also sends invitations, controls and a group alert in this test.
                delay(5_200)
                val name = "fixture-${kind.name}"
                assertTrue("Group attachment send failed", alice.sendAttachment(group, name, mime, binary,
                    voiceNote = kind == MessengerAttachmentKind.Voice, durationMillis = 320))
                val item = carol.await("group attachment") { state -> state.messages.any { it.attachment?.name == name } }
                    .messages.single { it.attachment?.name == name }
                assertEquals(kind, item.attachment?.kind)
                if (kind == MessengerAttachmentKind.File) {
                    // The device has only received the message. No file fetch has been requested.
                    alice.await("group attachment arrival before opening") { state ->
                        state.messages.any { it.id == item.id && it.groupDeliveredTo == setOf(carol.userId) }
                    }
                    assertTrue(carol.setChatSharing(carol.userId, group, ChatSharing()))
                }
                assertArrayEquals(binary, carol.readAttachment(group, item.id))
                assertEquals("m.room.encrypted", fixture.readEvent(auditToken, group, item.id).getString("type"))
            }
            assertFalse(alice.sendAttachment(group, "empty", "application/octet-stream", byteArrayOf()))
            assertFalse(alice.sendAttachment(group, "oversize", "audio/ogg", ByteArray(MAX_ATTACHMENT_BYTES + 1)))
            checkGroupReplyForwardAndExpiry(clients, group, aliceBob, run)
            // One member opts in to arrival only. The other will separately share a read position.
            val deliveryRoster = requireNotNull(carol.state.value.selectedRoom?.groupDeliveryAudience(carol.userId))
            assertEquals(ChatSharing(), carol.chatSharing(carol.userId, group))
            assertFalse(carol.setChatSharing(carol.userId, group, ChatSharing(groupDelivery = true)))
            assertTrue(carol.setChatSharing(carol.userId, group, ChatSharing(groupDelivery = true), deliveryRoster))
            delay(5_200)
            for ((index, sender) in clients.withIndex()) {
                val sample = "Synthetic group message $run $index"
                if (sender === alice) {
                    // A notification for the group must not reveal its name or switch Bob out of his DM.
                    assertTrue(bob.openRoom(aliceBob))
                    startBackgroundAlerts(context)
                }
                val accepted = sender.sendMessage(sample)
                assertTrue("Group send failed (${sender.state.value.connection}): ${sender.state.value.error}", accepted)
                if (sender === alice) {
                    checkPrivateGroupAlert(context)
                    assertEquals(aliceBob, bob.state.value.selectedRoomId)
                    assertTrue(bob.openRoom(group))
                }
                val sent = sender.await("server-acknowledged group send") { state ->
                    state.messages.any { it.text == sample && it.delivery == MessengerDelivery.Sent }
                }.messages.single { it.text == sample }
                assertEquals(sender.userId, sent.sender)
                for (recipient in clients.filter { it !== sender }) {
                    val visible = recipient.await("decrypted group message") { state ->
                        state.messages.any { it.id == sent.id && it.delivery == MessengerDelivery.Received }
                    }
                    val received = visible.messages.single { it.id == sent.id }
                    assertEquals(sample, received.text)
                    assertEquals(sender.userId, received.sender)
                    assertFalse(received.own)
                    assertTrue(received.automaticProtected && sent.automaticProtected)
                    assertFalse("Rejected text appeared in the group", visible.messages.any {
                        it.text == "pending $run" || it.attachment?.name == "stale.mp4" || it.text == directSample
                    })
                }
                val raw = fixture.readEvent(auditToken, group, sent.id)
                assertEquals("m.room.encrypted", raw.getString("type"))
                assertEquals(sender.userId, raw.getString("sender"))
                assertTrue(raw.getJSONObject("content").getString("ciphertext").isNotBlank())
                assertFalse("Plaintext appeared in the server event", raw.toString().contains(sample))
                if (sender === alice) {
                    val report = alice.await("encrypted group arrival from one opted-in member") { state ->
                        state.messages.any { it.id == sent.id && it.groupDeliveredTo == setOf(carol.userId) }
                    }
                    assertFalse(report.messages.single { it.id == sent.id }.deviceDelivered)
                    assertFalse(report.messages.any { it.text == "Device delivery confirmation" })
                    assertFalse(report.messages.any { it.id != sent.id && it.attachment?.name != "fixture-File" &&
                        it.groupDeliveredTo.isNotEmpty() })
                    assertTrue(carol.setChatSharing(carol.userId, group, ChatSharing()))
                    checkNamedGroupRead(alice, bob, group, sent.id)
                }
            }

            checkGroupLeaveAndRejoin(clients, group, run, originalBinding, fixture, auditToken)
            // Reopen the two verified, non-default SDK stores for a real Olm conference-key exchange.
            alice.close()
            carol.close()
            exerciseNativeConferenceProof(context, fixture.matrix, aliceCarol, namespaces.first(), namespaces.last())
        } finally {
            MessengerBackgroundSyncService.stop(context)
            receiver.signOut()
            for ((index, client) in clients.withIndex()) {
                if (client === receiver) continue
                client.close()
                MessengerSessionStore(context, namespaces[index]).clear()
            }
        }
    }

    private suspend fun checkPrivateReplies(context: Context, namespace: String, fixture: LocalSynapseFixture,
        clients: List<MatrixRepository>, ab: String, ac: String, bc: String, run: String) {
        val (alice, bob, carol) = clients
        for (member in clients) {
            if (member.state.value.verification != null)
                member.await("completed comparisons") { it.verification?.stage == MessengerVerificationStage.Done || it.verification == null }
            member.cancelVerification()
            member.closeRoom()
            member.refreshRooms()
            member.await("ready for private replies") { s -> s.canReviewContacts(member.userId) &&
                s.contactChecks(member.userId).count { s.matchesPrivateCopy(member.userId, it) &&
                    !it.sharedTimerUnavailable && !member.timerRefreshPending(it.id) } == 2 }
        }
        val initialRooms = clients.map { c -> c.state.value.rooms.map { it.id }.toSet() }
        val audience = listOf(ab, ac).map { room -> alice.state.value.rooms.single { it.id == room } }
        val thread = requireNotNull(PrivateThread.create(alice.userId, "Trip", audience))
        val original = PrivateThreadPost(thread)
        val copy = "Encrypted group $run"
        assertFalse(alice.sendThreadCopy(alice.userId, audience.take(1), audience.first(), original, copy,
            ChatExpiry.Hour, null) { true })
        assertFalse(alice.sendThreadCopy(alice.userId, audience, audience.first(), original, copy,
            ChatExpiry.Hour, null) { false })
        suspend fun read(client: MatrixRepository, room: String, expected: PrivateThreadPost): PrivateThreadRow {
            var row: PrivateThreadRow? = null
            withTimeoutOrNull(45_000L) {
                while (row == null) {
                    val reviewed = client.state.value.rooms.single { it.id == room }
                    row = client.localThreadRows(client.userId, reviewed)?.singleOrNull { it.info == expected }
                    if (row == null) delay(400L)
                }
            }
            return requireNotNull(row) { "Private reply missing from verified local timeline" }
        }
        // The creator just sent a file, a call event, a list and a group profile
        // through this account. Keep the fixture within the normal Synapse limit.
        paceSynapseWrites(SystemClock.elapsedRealtime(), 2)
        val start = SystemClock.elapsedRealtime()
        for ((index, target) in audience.withIndex()) {
            val submitted = alice.sendThreadCopy(alice.userId, audience, target,
                original, copy, ChatExpiry.Hour, null) { true }
            val live = alice.state.value
            assertTrue("Private group copy $index failed (ready=" + live.privateListReady(alice.userId, audience) +
                ", timers=" + audience.any { alice.timerRefreshPending(it.id) } + ", error=" +
                (live.error != null) + ")", submitted)
        }
        val anchor = read(bob, ab, original)
        assertEquals(copy, anchor.text)
        val other = read(carol, ac, original)
        assertEquals(copy, other.text)
        val record = checkNotNull(MessengerSessionStore(context, namespace).read())
        val token = record.session.accessToken
        record.storeKey.fill(0)
        val event = fixture.readEvent(token, ab, anchor.message.id)
        assertEquals("m.room.encrypted", event.getString("type"))
        for (privateValue in listOf(thread.id, original.post, PRIVATE_THREAD_FIELD, copy, carol.userId))
            assertFalse("Private thread details leaked into the room event", event.toString().contains(privateValue))
        val reply = PrivateThreadPost(thread)
        val targets = requireNotNull(bob.state.value.threadRecipients(bob.userId, thread))
        assertEquals(setOf(ab, bc), targets.map { it.id }.toSet())
        assertFalse(bob.sendThreadCopy(bob.userId, targets, targets.first(), reply, "Reply", ChatExpiry.Hour, null) { true })
        for (target in targets) assertTrue("Reply to all failed",
            bob.sendThreadCopy(bob.userId, targets, target, reply, "Reply", ChatExpiry.Hour, anchor) { true })
        val response = read(carol, bc, reply)
        assertEquals(bob.userId, response.message.sender)
        assertEquals("Reply", read(alice, ab, reply).text)
        assertEquals(2, privateThreads(listOf(other, response)).getValue(thread).size)
        assertEquals(initialRooms, clients.map { c -> c.state.value.rooms.map { it.id }.toSet() })
        paceSynapseWrites(start, 2)
        checkEarlierHistory(context, namespace, alice, bob, ab, fixture, token, run)
    }

    // Build one genuine Alpha 45 record via a test-only client. Its read-only viewer must
    // still open it while every attempt to pair, retry or send through the old route fails.
    private suspend fun checkEarlierHistory(context: Context, namespace: String, alice: MatrixRepository,
        bob: MatrixRepository, id: String, fixture: LocalSynapseFixture, token: String, run: String) {
        assertTrue(alice.openRoom(id))
        assertTrue(bob.openRoom(id))
        val code = requireNotNull(alice.contactCode(alice.userId, id, bob.userId))
        val store = MessengerSessionStore(context, namespace)
        val record = requireNotNull(store.read())
        record.storeKey.fill(0)
        val pair = kotlinx.coroutines.withContext(Dispatchers.IO) {
            MessengerSafetyHttp(MessengerEmailAuth(context), record.session).protectedPair(bob.userId, id, code)
        }
        val saved = store.protectedStore(record.storeId, id)
        assertNull(saved.read(pair))
        val ours = ProtectedConversation.start(pair)
        val theirs = ProtectedConversation.start(ProtectedPair(pair.peer, pair.owner, id, pair.other, pair.mine, pair.tag))
        val now = System.currentTimeMillis()
        fun relay(from: ProtectedConversation, to: ProtectedConversation, packet: ProtectedPacket) {
            from.delivered(packet)
            to.ingest(listOf(ProtectedEvent(packet, "$" + packet.kind, now, now + ChatExpiry.Hour.millis, false)), now)
        }
        relay(ours, theirs, ours.offer())
        relay(theirs, ours, theirs.offer())
        val (initiator, responder) = if (pair.initiator) ours to theirs else theirs to ours
        val first = initiator.view(emptyList(), now)
        val second = responder.view(emptyList(), now)
        val codeMatch = requireNotNull(first.pin)
        assertTrue(codeMatch == second.pin && codeMatch.length == 60)
        assertNull(responder.confirm(ProtectedAction.Approve(second.identity, codeMatch)))
        relay(initiator, responder, requireNotNull(initiator.confirm(ProtectedAction.Approve(first.identity, codeMatch))))
        relay(responder, initiator, responder.acknowledge())
        val text = "Synthetic earlier history $run"
        val who = theirs.view(emptyList(), now)
        val earlier = theirs.write(ProtectedAction.Write(who.identity, text), ChatExpiry.Hour, now)
        saved.save(ours)
        val event = bob.seedLegacyEvent(id, JSONObject(earlier.content(ChatExpiry.Hour)))
        val encrypted = fixture.readEvent(token, id, event)
        assertEquals("m.room.encrypted", encrypted.getString("type"))
        assertFalse(encrypted.toString().contains(text) || encrypted.toString().contains(PROTECTED_FIELD))
        alice.closeRoom()
        bob.closeRoom()
        alice.await("read-only legacy access") { state -> state.canReviewContacts(alice.userId) && !state.busy }
        suspend fun check(action: ProtectedAction): ProtectedView? {
            val room = alice.state.value.rooms.single { it.id == id }
            return alice.protectedExchange(alice.userId, room, action) { true }
        }
        val opened = requireNotNull(withTimeoutOrNull(45_000L) {
            while (isActive) {
                val result = check(ProtectedAction.Refresh)
                if (result?.lines?.singleOrNull { it.event.id == event }?.text == text) return@withTimeoutOrNull result
                delay(900L)
            }
            null
        })
        assertNull(check(ProtectedAction.Start))
        assertNull(check(ProtectedAction.Finish))
        assertNull(check(ProtectedAction.Approve(opened.identity, codeMatch)))
        assertNull(check(ProtectedAction.Resend(earlier.reference)))
        assertNull(check(ProtectedAction.Write(opened.identity, text)))
    }

    private suspend fun checkEncryptedGroupProfile(
        fixture: LocalSynapseFixture, clients: List<MatrixRepository>, group: String, token: String, run: String,
    ) {
        val (owner, member) = clients
        val next = "Picnic $run"
        val description = "Bring sandwiches $run"
        fun checkState(): String {
            val name = fixture.groupMetadata(token, group, "m.room.name")
            val topic = fixture.groupMetadata(token, group, "m.room.topic")
            assertEquals(PRIVATE_GROUP_NAME, name.getString("name"))
            val id = checkNotNull(groupProfileReference(topic.getString("topic")))
            val event = fixture.readEvent(token, group, id)
            assertEquals("m.room.encrypted", event.getString("type"))
            assertEquals(owner.userId, event.getString("sender"))
            for (raw in listOf(name, topic, event)) {
                assertFalse(raw.toString().contains("Test group $run"))
                assertFalse(raw.toString().contains(next))
                assertFalse(raw.toString().contains(description))
            }
            return id
        }
        val initial = checkState()
        val createdAt = SystemClock.elapsedRealtime()
        val rename = GroupChange(GroupEdit.Title, text = next)
        assertFalse(member.editGroup(checkNotNull(member.groupDetails(group)), rename))
        paceSynapseWrites(createdAt, writes = 2)
        val before = checkNotNull(owner.groupDetails(group))
        assertTrue("Encrypted rename failed", owner.editGroup(before, rename))
        val renamedAt = SystemClock.elapsedRealtime()
        for (client in clients) client.await("renamed encrypted group") { it.selectedRoom?.title == next }
        val changed = checkState()
        assertNotEquals(initial, changed)
        val describe = GroupChange(GroupEdit.Description, text = description)
        assertFalse("Stale profile edits must fail", owner.editGroup(before, describe))
        paceSynapseWrites(renamedAt, writes = 2)
        assertTrue("Encrypted description failed", owner.editGroup(checkNotNull(owner.groupDetails(group)), describe))
        val describedAt = SystemClock.elapsedRealtime()
        for (client in clients) {
            checkNotNull(withTimeoutOrNull(60_000) {
                while (client.groupDetails(group)?.description != description) delay(500)
                true
            })
            assertFalse(client.state.value.messages.any { it.text == description || it.text == "Group details updated" })
        }
        assertNotEquals(changed, checkState())
        paceSynapseWrites(describedAt, writes = 2)
    }

    private suspend fun checkGroupReplyForwardAndExpiry(
        clients: List<MatrixRepository>, group: String, aliceBob: String, run: String,
    ) {
        val (alice, bob, carol) = clients
        val replyTarget = carol.state.value.messages.last { it.attachment != null }.id
        bob.await("reply target") { state -> state.messages.any { it.id == replyTarget } }
        assertTrue(bob.sendReply(group, replyTarget, "Reply $run"))
        val reply = alice.await("group reply") { state -> state.messages.any { it.text == "Reply $run" && it.replyToId != null } }
            .messages.single { it.text == "Reply $run" }
        carol.await("reaction target") { state -> state.messages.any { it.id == reply.id } }
        assertEquals(replyTarget, reply.replyToId)
        assertTrue(alice.setReaction(group, reply.id, "👍", true))
        assertTrue(carol.setReaction(group, reply.id, "👍", true))
        bob.await("two private reactions") { state -> state.messages.find { it.id == reply.id }?.reactions?.singleOrNull()?.count == 2 }
        assertTrue(alice.setReaction(group, reply.id, "👍", false))
        bob.await("reaction removal") { state -> state.messages.find { it.id == reply.id }?.reactions?.singleOrNull()?.count == 1 }
        assertFalse(bob.setReaction(group, reply.id, "not an emoji", true))
        val revised = "Revised reply $run"
        assertFalse("Editing another person's message", alice.editText(group, reply.id, revised))
        assertTrue("Original sender can edit a delivered text", bob.editText(group, reply.id, revised))
        alice.await("authenticated replacement") { it.messages.any { item -> item.id == reply.id && item.text == revised && item.edited } }
        assertEquals(reply.id, searchChatMessages(alice.state.value.messages, "Revised reply $run").single().id)
        assertTrue(alice.forwardMessage(group, reply.id, aliceBob))
        assertTrue("Open receiving DM", bob.openRoom(aliceBob))
        bob.await("independently encrypted forward") { it.messages.any { item -> item.forwarded && item.text == revised } }
        assertTrue(bob.openRoom(group))
        val large = ByteArray(5 * 1024 * 1024 + 137) { (it % 251).toByte() }
        assertTrue(alice.sendAttachment(group, "larger.bin", "application/octet-stream", large))
        val shared = alice.await("larger than previous attachment maximum") { state ->
            state.messages.any { it.attachment?.name == "larger.bin" && it.id.startsWith('$') }
        }.messages.single { it.attachment?.name == "larger.bin" }
        assertTrue(alice.forwardMessage(group, shared.id, aliceBob))
        assertTrue(bob.openRoom(aliceBob))
        val forwardedFile = bob.await("re-encrypted forwarded attachment") { state ->
            state.messages.any { it.forwarded && it.attachment?.name == "larger.bin" }
        }.messages.single { it.forwarded && it.attachment?.name == "larger.bin" }
        assertArrayEquals(large, bob.readAttachment(aliceBob, forwardedFile.id))
        large.fill(0)
        assertTrue(bob.openRoom(group))
        // Only Carol opts in. Reuse Bob's next two sends to exercise sender/local precedence
        // without changing the other members' settings or generating additional group events.
        carol.cancelVerification()
        val cap = requireNotNull(ChatExpiry.fromMillis(600_000L))
        val shorter = requireNotNull(ChatExpiry.fromMillis(300_000L))
        // Both controls share the text policy history. Its last start can be one
        // millisecond past the newest visible server event, ahead of this emulator.
        // Wait for a distinct timestamp. Never retry a rejected group update.
        suspend fun nextTextChange(label: String, save: suspend () -> Boolean) {
            val rules = checkNotNull(carol.safetyPolicy(carol.userId)).incomingTimers.encode().getJSONArray(group)
            val lastStart = rules.getJSONArray(rules.length() - 1).getLong(0)
            checkNotNull(withTimeoutOrNull(31_000L) {
                while (System.currentTimeMillis() <= lastStart) delay(10L)
            }) { "Phone clock did not pass the prior text timer boundary" }
            val saved = save()
            assertTrue("$label failed (operation error present = ${carol.state.value.error != null})", saved)
        }
        assertTrue(carol.setIncomingTimer(carol.userId, group, ChatTimerChoice(cap)))
        assertFalse(carol.setOpeningTimer(carol.userId, group, cap, ChatTimerChoice(shorter)))
        nextTextChange("Enable read countdown") { carol.setReadingTimer(carol.userId, group, cap, ChatTimerChoice(shorter)) }
        assertTrue(carol.setIncomingMediaTimer(carol.userId, group, ChatTimerChoice(shorter)))
        delay(2_000)
        val ephemeral = "Expiring $run"
        assertTrue(bob.sendTimedText(group, ephemeral, ChatExpiry.Hour))
        val timed = alice.await("timed group text") { it.messages.any { item -> item.text == ephemeral && item.expiresAt != null } }
            .messages.single { it.text == ephemeral }
        assertEquals(timed.timestampMillis + ChatExpiry.Hour.millis, timed.expiresAt)
        assertFalse("Do not duplicate timed content into another chat", alice.forwardMessage(group, timed.id, aliceBob))
        // Reuse the existing group and document. Keep individual incoming
        // rules separate from the sender's enforced cross-device limit.
        val sharedLimit = requireNotNull(ChatExpiry.fromMillis(900_000L))
        delay(10_500L) // Allow the creator's notice and room-state write.
        assertTrue(alice.setSharedTimer(alice.userId, group, ChatTimerChoice(sharedLimit)))
        bob.awaitSharedDuration(group, sharedLimit)
        val temporary = "private,group\nsample,1\n".encodeToByteArray()
        assertTrue(bob.sendAttachment(group, "sample.csv", "text/csv", temporary, caption = ephemeral + " file",
            mediaExpiry = ChatExpiry.Hour))
        val file = alice.await("timed group document") { it.messages.any { m -> m.text == ephemeral + " file" } }
            .messages.single { it.text == ephemeral + " file" }
        assertEquals(file.timestampMillis + sharedLimit.millis, file.expiresAt)
        val ownCopy = bob.await("sender copy of timed group document") { state ->
            state.messages.any { it.id == file.id && it.own }
        }.messages.single { it.id == file.id }
        assertEquals(file.expiresAt, ownCopy.expiresAt)
        assertFalse(ownCopy.canExportAttachment() || ownCopy.eligibleForHistory())
        assertFalse(file.canExportAttachment() || file.eligibleForHistory())
        assertFalse(alice.forwardMessage(group, file.id, aliceBob))
        val opened = requireNotNull(alice.readAttachment(group, file.id))
        try { assertArrayEquals(temporary, opened) } finally { opened.fill(0) }
        val privateRows = carol.await("independent group timers") { state ->
            state.messages.any { it.id == timed.id && it.waitingForRead } && state.messages.any { it.id == file.id }
        }.messages
        val marker = privateRows.single { it.id == timed.id }
        assertEquals("", marker.text)
        assertEquals(timed.timestampMillis + cap.millis, marker.expiresAt)
        val limited = privateRows.single { it.id == file.id }
        assertEquals(file.timestampMillis + shorter.millis, limited.expiresAt)
        assertFalse(limited.canExportAttachment() || limited.eligibleForHistory())
        carol.startVisibleTextTimers(ChatVisit(carol.userId, group).apply { visible = false }, listOf(marker))
        assertTrue(carol.state.value.messages.single { it.id == timed.id }.waitingForRead)
        val first = System.currentTimeMillis()
        carol.startVisibleTextTimers(ChatVisit(carol.userId, group), listOf(marker))
        val read = carol.state.value.messages.single { it.id == timed.id }
        assertEquals(ephemeral, read.text)
        assertTrue(requireNotNull(read.expiresAt) in (first + shorter.millis)..(System.currentTimeMillis() + shorter.millis))
        assertFalse(read.eligibleForHistory() || read.canForward())
        nextTextChange("Disable read countdown") { carol.setReadingTimer(carol.userId, group, cap, ChatTimerChoice(null)) }
        nextTextChange("Disable fixed timer") { carol.setIncomingTimer(carol.userId, group, ChatTimerChoice(null)) }
        assertTrue(carol.setIncomingMediaTimer(carol.userId, group, ChatTimerChoice(null)))
        assertEquals(read.expiresAt, carol.state.value.messages.single { it.id == timed.id }.expiresAt)
        assertEquals(limited.expiresAt, carol.state.value.messages.single { it.id == file.id }.expiresAt)
        delay(10_500L)
        assertTrue(alice.setSharedTimer(alice.userId, group, ChatTimerChoice(null)))
        bob.awaitSharedDuration(group, null)
        for (participant in listOf(alice, bob)) {
            val after = checkNotNull(participant.safetyPolicy(participant.userId))
            assertNull(after.sharedDeadline(group, timed.timestampMillis))
            assertEquals(file.expiresAt, after.sharedDeadline(group, file.timestampMillis))
        }
        assertEquals(file.expiresAt, bob.state.value.messages.single { it.id == file.id }.expiresAt)
    }

    private suspend fun MatrixRepository.awaitSharedDuration(group: String, duration: ChatExpiry?) {
        val synced = withTimeoutOrNull(40_000L) {
            while (true) {
                refreshSharedTimer(userId, group)
                val room = state.value.selectedRoom
                if (room?.id == group && !room.sharedTimerUnavailable &&
                    room.sharedTextMillis == (duration?.millis ?: 0L)) break
                delay(500L)
            }
            true
        }
        assertTrue("Group timer did not sync", synced == true)
    }

    private suspend fun checkGroupLeaveAndRejoin(
        clients: List<MatrixRepository>, group: String, run: String, originalBinding: MessengerGroupCallBinding,
        fixture: LocalSynapseFixture, auditToken: String,
    ) {
        val (alice, bob, carol) = clients
        val carolHistory = alice.state.value.messages.single { it.sender == carol.userId && it.text == "Synthetic group message $run 2" }
        // A trusted member can also be blocked. A complete roster must not override the local pause.
        val activity = ChatVisit(alice.userId, group)
        val sharing = ChatSharing(read = true, typing = true)
        assertTrue(alice.setChatSharing(alice.userId, group, sharing))
        alice.updateChatActivity(activity, null, true, sharing)
        assertTrue(alice.changeBlock(alice.userId, carol.userId, group = false, block = true))
        assertEquals("Keep the paused group selected without a timeline", group, alice.state.value.selectedRoomId)
        assertFalse(alice.state.value.canSend)
        assertTrue(alice.state.value.messages.isEmpty())
        assertTrue(alice.openRoom(group))
        assertFalse(alice.state.value.canSend)
        assertTrue(alice.state.value.messages.isEmpty())
        assertEquals(ChatActivityStatus(), alice.updateChatActivity(activity, carolHistory.id, true, sharing))
        assertNull(activity.lastRead)
        activity.visible = false
        alice.endChatVisit(activity)
        assertTrue(alice.setChatSharing(alice.userId, group, ChatSharing()))
        val paused = checkNotNull(alice.groupDetails(group))
        assertTrue(paused.members.all { it.label == null })
        assertTrue(visibleInboxRooms(alice.state.value.rooms, InboxView.Groups, emptySet(), "Picnic $run").isEmpty())
        assertNull(alice.checkedGroupCallRoom(group))
        assertFalse(alice.editGroup(paused, GroupChange(GroupEdit.Label, alice.userId, "Private")))
        assertFalse(alice.editGroup(paused, GroupChange(GroupEdit.Promote, carol.userId)))
        assertEquals(PRIVATE_GROUP_NAME, alice.state.value.selectedRoom?.title)
        assertEquals("", paused.description)
        assertFalse(alice.editGroup(paused, GroupChange(GroupEdit.Title, text = "Private")))
        assertFalse(alice.editGroup(paused, GroupChange(GroupEdit.Description, text = "Private")))
        assertFalse(alice.editGroup(paused, GroupChange(GroupEdit.AdminPosting)))
        assertNull(alice.manageGroupLink(group, GroupLinkAction.Create))
        assertTrue(alice.changeBlock(alice.userId, carol.userId, group = false, block = false))
        assertEquals("Unblocking lost the selected encrypted group", group, alice.state.value.selectedRoomId)
        alice.await("group active after unblocking") { state ->
            state.selectedRoomId == group && state.canSend &&
                state.messages.any { it.id == carolHistory.id && it.sender == carol.userId && it.text == carolHistory.text }
        }
        val old = checkNotNull(carol.oldGroupEnrollments(carol.userId))
        assertFalse(old.any { it.room in carol.state.value.rooms.filterNot { room -> room.isGroup }.map { room -> room.id } })
        val enrollment = old.single { it.room == group }
        assertFalse(carol.leaveOldGroup(enrollment.copy(account = bob.userId)))
        assertFalse(carol.leaveOldGroup(enrollment.copy(membership = "obsolete")))
        assertTrue("Could not leave the group", carol.leaveOldGroup(enrollment))
        carol.await("group removed after leaving") { it.rooms.none { room -> room.id == group } }
        assertFalse(carol.leaveOldGroup(enrollment))
        assertFalse("Could reopen a group after leaving", carol.openRoom(group))
        assertFalse("Could send to the group after leaving", carol.sendMessage("left $run"))
        for (remaining in listOf(alice, bob)) {
            remaining.await("remaining members after leave") { state ->
                state.rooms.any { it.id == group && it.members.map { member -> member.userId }.toSet() == setOf(alice.userId, bob.userId) }
            }
            assertNull("Two joined members remained eligible", remaining.checkedGroupCallRoom(group))
            remaining.closeRoom()
            assertTrue(remaining.openRoom(group))
            val history = remaining.await("history of a departed verified sender") { state ->
                state.messages.any { it.id == carolHistory.id && it.sender == carol.userId && it.text == carolHistory.text }
            }
            assertEquals(MessengerDelivery.Received, history.messages.single { it.id == carolHistory.id }.delivery)
        }
        // A former member does not pause this chat. Their messages must vanish without another sync.
        assertTrue(alice.changeBlock(alice.userId, carol.userId, group = false, block = true))
        assertTrue(alice.state.value.canSend)
        assertTrue(alice.state.value.messages.none { it.sender == carol.userId })
        assertFalse(alice.inviteGroupMember(group, carol.userId))
        assertTrue(alice.changeBlock(alice.userId, carol.userId, group = false, block = false))
        assertTrue(alice.state.value.messages.any { it.id == carolHistory.id })
        assertFalse("An ordinary member could invite contacts", bob.inviteGroupMember(group, carol.userId))
        val oldReference = checkNotNull(alice.groupDetails(group)?.profile?.reference)
        val choice = groupInviteContacts(alice.state.value).single { it.id == carol.userId }
        assertFalse(alice.inviteReviewedMember(group, choice.copy(revision = ContactKeyRevision("obsolete"))))
        assertTrue("The creator could not reinvite a verified contact", alice.inviteReviewedMember(group, choice))
        carol.await("new group invitation") { it.rooms.any { room ->
            room.id == group && room.isGroup && room.membership == MessengerMembership.Invited &&
                room.title == PRIVATE_GROUP_NAME
        } }
        assertTrue(carol.joinRoom(group))
        carol.await("rejoined group") { it.selectedRoomId == group && it.canSend && it.selectedRoom?.title == "Picnic $run" }
        val reissuedAt = SystemClock.elapsedRealtime()
        val reissued = checkNotNull(carol.groupDetails(group))
        assertEquals("Bring sandwiches $run", reissued.description)
        assertNotEquals(oldReference, checkNotNull(reissued.profile?.reference))
        alice.await("a new three-member revision") { state -> state.rooms.any { room ->
            room.id == group && room.members.size == 3 && room.members.all { it.membershipEvent != null } &&
                room.members.single { it.userId == carol.userId }.membershipEvent !=
                originalBinding.members.single { it.userId == carol.userId }.membershipEvent
        } }
        val fresh = checkNotNull(alice.checkedGroupCallRoom(group))
        assertFalse("Rejoining resurrected a previous room binding", originalBinding.matches(fresh))
        val staleCall = MessengerGroupCall.new(MessengerGroupCall.newId(), originalBinding, alice.userId, false)
        assertFalse("A new invitation accepted a stale roster", alice.sendGroupCallEvent(MessengerGroupCallEvent(staleCall, alice.userId)))

        // A profile label change also creates a new membership event. Never automatically
        // reuse the creator's old private details after that revision.
        paceSynapseWrites(reissuedAt, writes = 2)
        val link = checkNotNull(alice.groupLinkStatus(group, GroupLinkAction.CreateOnce, GroupLinkDuration.Hour))
        assertEquals(alice.userId, parseGroupLink(link.url)?.owner)
        assertTrue(link.once)
        assertEquals(link, alice.groupLinkStatus(group, GroupLinkAction.Read))
        val original = checkNotNull(alice.groupDetails(group))
        assertTrue(alice.editGroup(original, GroupChange(GroupEdit.Label, alice.userId, "Host")))
        val labelAt = SystemClock.elapsedRealtime()
        alice.await("new creator membership revision") { state ->
            state.selectedRoom?.let { room ->
                room.title == PRIVATE_GROUP_NAME && room.members.any { it.userId == alice.userId && it.label == "Host" }
            } == true
        }
        val unavailable = checkNotNull(alice.groupDetails(group))
        assertTrue(unavailable.unavailable)
        assertEquals(GroupLinkStatus(), alice.groupLinkStatus(group, GroupLinkAction.Read))
        assertEquals(GroupLinkStatus(), alice.groupLinkStatus(group, GroupLinkAction.Revoke))
        assertEquals(original.profile?.reference, unavailable.profile?.reference)
        val memberEvent = fixture.readEvent(auditToken, group, checkNotNull(unavailable.ownMembership))
        assertEquals("m.room.member", memberEvent.getString("type"))
        val display = memberEvent.getJSONObject("content").getString("displayname")
        val labelRef = checkNotNull(groupLabelReference(display))
        assertEquals(unavailable.ownLabelReference, labelRef)
        assertFalse(display.contains("Host"))
        val labelEvent = fixture.readEvent(auditToken, group, labelRef)
        assertEquals("m.room.encrypted", labelEvent.getString("type"))
        assertEquals(alice.userId, labelEvent.getString("sender"))
        assertFalse(labelEvent.toString().contains(GROUP_LABEL_FIELD))
        bob.await("another member decrypts the label") { state ->
            state.selectedRoom?.members?.any { it.userId == alice.userId && it.label == "Host" } == true
        }
        assertFalse(bob.state.value.messages.any { it.text == "Group label updated" || it.id == labelRef })
        assertFalse(alice.editGroup(original, GroupChange(GroupEdit.Label, alice.userId, "Stale")))
        val rename = GroupChange(GroupEdit.Title, text = "New group $run")
        assertFalse(alice.editGroup(unavailable, rename))
        paceSynapseWrites(labelAt, writes = 2)
        assertTrue(alice.editGroup(unavailable, rename.copy(replaceUnavailable = true)))
        for (client in clients) {
            client.await("explicit replacement") { it.rooms.any { room -> room.id == group && room.title == rename.text } }
            assertEquals("", client.groupDetails(group)?.description)
        }

        assertTrue(bob.leaveGroup(group))
        assertTrue(carol.leaveGroup(group))
        alice.await("one member remains") { state ->
            state.rooms.any { it.id == group && it.members.singleOrNull()?.userId == alice.userId }
        }
        alice.closeRoom()
        assertTrue(alice.openRoom(group))
        alice.await("remaining member can read history") { state ->
            state.messages.any { it.id == carolHistory.id && it.text == carolHistory.text }
        }
        assertFalse("A sole remaining member can still send", alice.state.value.canSend)
        assertFalse(alice.sendMessage("alone $run"))
    }

    private suspend fun checkDirectCallInvitation(alice: MatrixRepository, bob: MatrixRepository, aliceBob: String): Pair<String, String> {
        val invite = newMessengerCallInvite(aliceBob, alice.userId, bob.userId, video = true)
        assertFalse(alice.sendCallInvite(aliceBob, invite.copy(expiresAt = 1L)))
        assertTrue(alice.sendCallInvite(aliceBob, invite))
        val incomingCall = bob.await("verified direct call invitation") { state ->
            state.messages.any { it.callInvite?.callId == invite.callId }
        }.messages.single { it.callInvite?.callId == invite.callId }
        assertEquals(alice.userId, incomingCall.sender)
        assertEquals("Incoming video call", incomingCall.text)
        alice.await("outgoing video call in conversation history") { state ->
            state.messages.any { it.own && it.id == incomingCall.id && it.text == "Outgoing video call" && it.callInvite == null }
        }
        assertTrue(alice.sendMessage("Video call invitation"))
        bob.await("ordinary message using the call fallback stays ordinary") { state ->
            state.messages.any { !it.own && it.text == "Video call invitation" && it.callInvite == null }
        }
        assertTrue(bob.checkCallPeer(aliceBob, alice.userId))
        return incomingCall.id to invite.secret
    }

    private suspend fun exerciseGroupCall(
        context: Context, fixture: LocalSynapseFixture, clients: List<MatrixRepository>,
        namespaces: List<String>, roomId: String, auditToken: String,
    ): MessengerGroupCallBinding {
        val users = clients.map { it.userId }
        val transports = clients.zip(namespaces).map { (client, namespace) ->
            MessengerGroupCallTransport(context, client.userId, namespace)
        }
        val alice = clients.first()
        val id = MessengerGroupCall.newId()
        val authority = transports.first()
        val fallback = "Group call accepted"
        assertTrue(clients.last().sendMessage(fallback))
        val ordinary = alice.await("ordinary message with group call fallback text") {
            it.messages.any { msg -> msg.sender == users.last() && msg.text == fallback }
        }.messages.first { it.sender == users.last() && it.text == fallback }
        assertNull("Display text was promoted into a call control", ordinary.groupCallEvent)
        assertTrue("The synthetic group relay is unavailable", authority.available())
        val binding = authority.create(roomId, users, id)
        try {
            for (client in clients) {
                val room = checkNotNull(client.checkedGroupCallRoom(roomId))
                assertTrue("The SDK roster does not match Synapse membership revisions", binding.matches(room))
            }
            val call = MessengerGroupCall.new(id, binding, alice.userId, video = true)
            val invitation = MessengerGroupCallEvent(call, alice.userId)
            assertFalse("Another account could impersonate the caller", clients.last().sendGroupCallEvent(invitation))
            assertTrue("Verified group invitation failed", alice.sendGroupCallEvent(invitation))
            for (client in clients) {
                val message = client.await("authenticated group invitation") { state ->
                    state.messages.any { it.groupCallEvent == invitation }
                }.messages.single { it.groupCallEvent == invitation }
                assertEquals("m.room.encrypted", fixture.readEvent(auditToken, roomId, message.id).getString("type"))
            }
            val accepts = transports.zip(clients).map { (transport, member) ->
                val accept = MessengerGroupCallEvent(call, member.userId, transport.deviceId(), publicCallKey())
                assertFalse("A different device ID was accepted", member.sendGroupCallEvent(accept.copy(deviceId = "foreign-device")))
                transport.accept(accept)
                accept
            }
            coroutineScope {
                val renewals = launch(Dispatchers.IO) {
                    while (isActive) {
                        transports.forEach { it.lease(call) }
                        delay(1_500)
                    }
                }
                try {
                    for ((member, accept) in clients.zip(accepts)) {
                        assertTrue("A confirmed device acceptance failed", member.sendGroupCallEvent(accept))
                    }
                    for ((client, transport) in clients.zip(transports)) {
                        val messages = client.await("three verified remote device echoes, including our own") { state ->
                            state.messages.mapNotNull { it.groupCallEvent }.containsAll(accepts)
                        }.messages
                        val lease = transport.lease(call)
                        assertEquals(binding, lease.binding)
                        for (accept in accepts) {
                            val echoed = messages.single { it.groupCallEvent == accept }
                            val seat = checkNotNull(lease.devices[echoed.sender])
                            assertEquals(accept.deviceId, seat.device)
                            assertEquals(accept.publicKey, seat.publicKey)
                            val raw = fixture.readEvent(auditToken, roomId, echoed.id)
                            assertEquals("m.room.encrypted", raw.getString("type"))
                            assertFalse(raw.toString().contains(checkNotNull(accept.publicKey)))
                        }
                    }
                } finally {
                    renewals.cancel()
                }
            }
            return binding
        } finally {
            authority.end(id)
        }
    }

    private fun publicCallKey(): String {
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val point = (pair.public as ECPublicKey).w
        fun coordinate(value: BigInteger): ByteArray {
            val unsigned = value.toByteArray().let { if (it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
            return ByteArray(32 - unsigned.size) + unsigned
        }
        return groupBase64.encodeToString(byteArrayOf(4) + coordinate(point.affineX) + coordinate(point.affineY))
    }

    /** The unmodified SDK decrypts the wire envelope independently; this client never starts sync. */
    private suspend fun exerciseMediaInterop(context: Context, fixture: LocalSynapseFixture, run: String) {
        val auth = MessengerEmailAuth(context)
        val previous = fixture.challengeIds()
        val email = "media-interop-$run@example.test"
        val challenge = auth.requestCode(fixture.matrix, email)
        val session = auth.verifyCode(fixture.matrix, challenge, fixture.nextCode(previous))
        try {
            ClientBuilder().use { root ->
                root.homeserverUrl(fixture.matrix).use { builder ->
                    builder.inMemoryStore().use { memory ->
                        memory.disableWellKnownLookup(true).use { configured ->
                            configured.build().use { client ->
                                client.restoreSession(session)
                                val plain = "independent synthetic media".encodeToByteArray()
                                val sealed = MatrixMediaUpload.seal(plain)
                                val mxc = client.uploadMedia("application/octet-stream", sealed.bytes, null)
                                val envelope = sealed.fileAt(mxc)
                                val descriptor = checkNotNull(MatrixMediaFile.parse(envelope, client.userIdServerName()))
                                val id = mxc.substringAfterLast('/')
                                val url = java.net.URL("${fixture.matrix}/_matrix/client/v1/media/download/${android.net.Uri.encode(descriptor.server)}/$id")
                                val http = url.openConnection() as java.net.HttpURLConnection
                                try {
                                    http.instanceFollowRedirects = false
                                    http.setRequestProperty("Authorization", "Bearer ${session.accessToken}")
                                    assertEquals(200, http.responseCode)
                                    val raw = http.inputStream.use { it.readBytes() }
                                    assertArrayEquals(sealed.bytes, raw)
                                    assertFalse("Server stored the plaintext", raw.contentEquals(plain))
                                    raw[0] = (raw[0].toInt() xor 1).toByte()
                                    assertTrue("Corrupt ciphertext decrypted", runCatching { descriptor.decrypt(raw) }.isFailure)
                                } finally {
                                    http.disconnect()
                                }
                                MediaSource.fromJson(JSONObject().put("file", envelope).toString()).use { encrypted ->
                                    assertArrayEquals(plain, client.getMediaContent(encrypted))
                                }
                                assertNull(MatrixMediaFile.parse(envelope, "unrelated.example.test"))
                            }
                        }
                    }
                }
            }
        } finally {
            fixture.revokeDevice(session.accessToken)
        }
    }

    private suspend fun startBackgroundAlerts(context: Context) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { assertTrue(MessengerBackgroundSyncService.start(it)) }
            checkNotNull(withTimeoutOrNull(15_000) { MessengerBackgroundSyncService.running.first { it } })
        }
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        assertTrue(manager.activeNotifications.none {
            it.notification.channelId == MessengerBackgroundSyncService.INCOMING_MESSAGES_CHANNEL
        })
    }

    private suspend fun checkPrivateGroupAlert(context: Context) {
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val posted = checkNotNull(withTimeoutOrNull(30_000) {
            var result: Notification? = null
            while (result == null) {
                result = manager.activeNotifications.firstOrNull {
                    it.notification.channelId == MessengerBackgroundSyncService.INCOMING_MESSAGES_CHANNEL
                }?.notification
                if (result == null) delay(100)
            }
            result
        }) { "Missing notification for a verified group message" }
        assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
        val locked = checkNotNull(posted.publicVersion)
        assertEquals(Notification.VISIBILITY_PUBLIC, locked.visibility)
        for (alert in listOf(posted, locked)) {
            assertEquals("New Vellivex message", alert.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertEquals("Open Vellivex to view it.", alert.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertFalse(alert.extras.containsKey(Notification.EXTRA_MESSAGES))
        }
    }
}

private suspend fun exerciseAccountPins(alice: MatrixRepository, carol: MatrixRepository, aliceCarol: String) {
    assertTrue(alice.setConversationPinned(aliceCarol, true))
    alice.await("pinned conversation first") { it.rooms.firstOrNull()?.let { r -> r.id == aliceCarol && r.pinned } == true }
    carol.refreshRooms()
    assertFalse("A pin was shared with the other account", carol.state.value.rooms.any { it.pinned })
    assertTrue(alice.setConversationPinned(aliceCarol, false))
    alice.await("unpin") { it.rooms.none { r -> r.pinned } }
}

// Keep the loopback server's normal 0.2/s per-account limit. A private group update
// writes both an encrypted notice and a topic pointer. Count time already spent waiting
// for echoes and wire checks. Never retry a rejected operation against a later roster.
private suspend fun paceSynapseWrites(since: Long, writes: Int = 1) {
    val remaining = since + writes * 5_200L - SystemClock.elapsedRealtime()
    if (remaining > 0) delay(remaining)
}

private suspend fun exerciseEncryptedLocation(
    fixture: LocalSynapseFixture, alice: MatrixRepository, bob: MatrixRepository,
    group: String, auditToken: String, fictionalFix: MessengerLocationFix,
) {
    val audience = checkNotNull(alice.state.value.selectedRoom)
    val freshFix = fictionalFix.copy(elapsedMillis = android.os.SystemClock.elapsedRealtime())
    assertNull(alice.sendLocation(alice.userId, audience, freshFix.copy(elapsedMillis = 0)))
    assertNull(alice.sendLocation(alice.userId, audience.copy(members = emptyList()), freshFix))
    val sentLocation = checkNotNull(alice.sendLocation(alice.userId, audience, freshFix))
    val sentAt = SystemClock.elapsedRealtime()
    bob.await("synthetic shared location") { it.messages.any { msg -> msg.id == sentLocation && msg.location == freshFix.point } }
    val locationWire = fixture.readEvent(auditToken, group, sentLocation)
    assertEquals("m.room.encrypted", locationWire.getString("type"))
    assertFalse(locationWire.toString().contains(freshFix.point.geoUri))
    paceSynapseWrites(sentAt)
}

private suspend fun exerciseEncryptedGroupPolls(fixture: LocalSynapseFixture, clients: List<MatrixRepository>,
    group: String, aliceBob: String, run: String, auditToken: String) {
    val (alice, bob, carol) = clients
    val poll = checkNotNull(newMessengerPoll("Choose a day $run", listOf("Monday", "Friday"), false))
    assertNull("Poll accepted a direct conversation", alice.createPoll(aliceBob, poll))
    val beforePoll = alice.state.value
    assertEquals("Rejected direct poll changed the selected room", group, beforePoll.selectedRoomId)
    assertTrue("Group is no longer sendable (${beforePoll.connection})", beforePoll.canSend)
    assertTrue("Poll creator left the verified roster", alice.userId in eligiblePollVoters(checkNotNull(beforePoll.selectedRoom)))
    val pollId = checkNotNull(alice.createPoll(group, poll)) {
        val after = alice.state.value
        "Poll creation failed (sync=${after.connection}, canSend=${after.canSend}): ${after.error}"
    }
    for (client in clients) client.await("group poll creation") { state ->
        state.messages.any { it.id == pollId && it.poll == poll }
    }
    assertNull(bob.voteInPoll(group, pollId, listOf(0, 1)))
    assertNull(bob.voteInPoll(group, pollId, listOf(2)))
    assertNull(bob.voteInPoll(aliceBob, pollId, listOf(1)))
    val ballotId = checkNotNull(bob.voteInPoll(group, pollId, listOf(1)))
    for (client in clients) {
        val result = client.await("group poll result") { state -> state.messages.any {
            it.id == pollId && it.poll?.totals == listOf(0, 1)
        } }.messages.single { it.id == pollId }.poll!!
        assertEquals(if (client === bob) setOf(1) else emptySet<Int>(), result.mine)
    }
    for (id in listOf(pollId, ballotId)) {
        val event = fixture.readEvent(auditToken, group, id)
        assertEquals("m.room.encrypted", event.getString("type"))
        val content = event.getJSONObject("content")
        assertFalse(content.has("m.relates_to"))
        assertFalse(content.toString().contains(poll.question))
        assertFalse(content.toString().contains(pollId))
    }
    delay(5_200)
    checkNotNull(bob.voteInPoll(group, pollId, listOf(0)))
    carol.await("group re-vote") { state -> state.messages.any { it.id == pollId && it.poll?.totals == listOf(1, 0) } }
    delay(5_200)
    checkNotNull(bob.voteInPoll(group, pollId, emptyList()))
    carol.await("group vote withdrawal") { state -> state.messages.any { it.id == pollId && it.poll?.voterCount == 0 } }
    delay(5_200)
    assertFalse("A voter cannot end another person's poll", bob.endPoll(group, pollId))
    assertTrue(alice.endPoll(group, pollId))
    for (client in clients) client.await("poll creator ended voting") { state ->
        state.messages.any { it.id == pollId && it.poll?.closed == true && it.poll.voterCount == 0 }
    }
    assertNull(bob.voteInPoll(group, pollId, listOf(0)))
    delay(5_200)
    assertTrue(alice.pinMessage(group, pollId, true, ChatExpiry.Day.millis))
    for (client in clients) client.await("encrypted pin") { state ->
        state.messages.any { it.id == pollId && it.messagePinned }
    }
    assertTrue(bob.setReaction(group, pollId, "🧑🏽‍🚀", true))
    carol.await("keyboard emoji reaction") { state ->
        state.messages.any { it.id == pollId && it.reactions.any { reaction -> reaction.emoji == "🧑🏽‍🚀" } }
    }
    delay(5_200)
    assertTrue(alice.pinMessage(group, pollId, false))
    for (client in clients) client.await("encrypted unpin") { state ->
        state.messages.any { it.id == pollId && !it.messagePinned && it.poll?.closed == true }
    }
    delay(5_200)
}

private val MatrixRepository.userId: String get() = checkNotNull(state.value.userId)

internal suspend fun directRoom(sender: MatrixRepository, recipient: MatrixRepository): String {
    val room = checkNotNull(sender.createDirectMessage(recipient.userId))
    recipient.await("one-to-one invitation") { state ->
        state.rooms.any { it.id == room && it.encrypted && !it.isGroup && it.membership == MessengerMembership.Invited }
    }
    assertTrue(recipient.joinRoom(room))
    for ((client, peer) in listOf(sender to recipient, recipient to sender)) {
        client.await("joined encrypted conversation with the expected participant") { state ->
            state.rooms.any {
                it.id == room && it.peerId == peer.userId && it.encrypted && !it.isGroup &&
                    it.membership == MessengerMembership.Joined
            }
        }
    }
    return room
}

internal suspend fun verifyPair(first: MatrixRepository, second: MatrixRepository, room: String) {
    assertTrue(first.openRoom(room))
    assertTrue(second.openRoom(room))
    first.beginVerification()
    val started = first.state.value
    assertTrue("Could not start peer verification: ${started.error}",
        started.verification?.stage == MessengerVerificationStage.Waiting &&
            started.verification.userId == second.userId)
    second.await("verification request from the selected peer") {
        it.verification?.let { request ->
            request.stage == MessengerVerificationStage.Incoming && request.userId == first.userId
        } == true
    }
    second.acceptVerification()
    val firstSas = checkNotNull(first.await("first comparison") {
        it.verification?.stage == MessengerVerificationStage.Compare
    }.verification)
    val secondSas = checkNotNull(second.await("second comparison") {
        it.verification?.stage == MessengerVerificationStage.Compare
    }.verification)
    assertEquals(second.userId, firstSas.userId)
    assertEquals(first.userId, secondSas.userId)
    assertTrue(firstSas.symbols.isNotEmpty() || firstSas.numbers.isNotEmpty())
    assertTrue("Verification symbols differ", firstSas.symbols == secondSas.symbols)
    assertTrue("Verification numbers differ", firstSas.numbers == secondSas.numbers)
    coroutineScope {
        val confirmation = async { first.confirmVerification() }
        second.confirmVerification()
        confirmation.await()
    }
    for (member in listOf(first, second)) {
        member.await("verified direct contact") {
            it.selectedRoom?.id == room && it.canSend && it.selectedRoom?.firstContact == false &&
                it.verification?.stage == MessengerVerificationStage.Done
        }
    }
}

private suspend fun MatrixRepository.await(label: String, matches: (MessengerState) -> Boolean): MessengerState =
    checkNotNull(withTimeoutOrNull(60_000) { state.first(matches) }) { "Timed out waiting for $label" }
