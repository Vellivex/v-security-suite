// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerAutomaticGroupDeviceTest {
    private val owner = "@a:test"
    private val first = "@b:test"
    private val second = "@c:test"
    private val invited = "@invited:test"
    private val roomId = "!room:test"
    private val now = 1_800_000_001_000L
    private val id = "$" + "group"
    private fun room(vararg peers: String) = MessengerRoom(roomId, "Group", null, MessengerMembership.Joined,
        encrypted = true, peerVerified = true, isGroup = true, canReadHistory = true,
        members = (listOf(owner) + peers).map {
            MessengerGroupMember(it, MessengerMembership.Joined, true, "$" + "join-$it")
        })
    private fun body(text: String = "Private group caption") = JSONObject().put("msgtype", "m.text").put("body", text)
    private fun read(wire: JSONObject, room: MessengerRoom, recipient: String = first, data: ByteArray? = null) =
        AutomaticGroup.read(wire, room, recipient, owner, "test", data)
    private fun receive(group: AutomaticGroup, recipient: String, session: AutomaticConversation): JSONObject {
        val event = group.events(recipient, id, now, Long.MAX_VALUE).single()
        session.ingest(listOf(event), now)
        val key = requireNotNull(session.clear(event, now))
        return requireNotNull(group.open(event, key))
    }

    @Test fun oneEventProtectsMediaForEveryJoinedPeerIncludingOwnEchoButExcludesInvitees() {
        val base = room(first, second)
        val room = base.copy(members = base.members + MessengerGroupMember(invited, MessengerMembership.Invited, true))
        val pairs = listOf(first, second).associateWith { pairedAutomaticSessions(owner, it, room.id) }
        val sessions = pairs.mapValues { it.value.first }
        val bytes = "synthetic voice".encodeToByteArray()
        val media = MatrixMediaUpload.seal(bytes)
        val file = media.fileAt("mxc://test/private-audio")
        val meta = attachmentMetadata("private-audio", "audio/ogg", bytes.size.toLong(), true, 400L)
        val content = timedMediaContent(meta, "Private group caption", file, ChatExpiry.Hour, "test", forwarded = true)
        val expiry = now + ChatExpiry.Hour.millis
        val group = AutomaticGroup.seal(room, owner, sessions, content, now, expiry)
        val wire = requireNotNull(group.inlineContent())
        assertFalse(wire.contains(invited) || wire.contains("Private group caption") || wire.contains("private-audio"))
        assertFalse(wire.contains(file.getJSONObject("key").getString("k")))
        assertNull(automaticGroupReference(JSONObject(wire), "test"))
        assertEquals(setOf(first, second), group.packets.map { it.recipient }.toSet())
        assertNull(read(JSONObject(wire), room, invited))
        for ((peer, pair) in pairs) {
            val incoming = requireNotNull(read(JSONObject(wire), room.copy(members = room.members.reversed()), peer))
            assertFalse(incoming.historical)
            assertTrue(incoming.events(invited, id, now, expiry).isEmpty())
            val clear = receive(incoming, peer, pair.second)
            val opened = requireNotNull(parseProtectedMedia(clear, now, "test", now))
            assertTrue(opened.forwarded)
            assertEquals(expiry, opened.expiresAt)
            assertEquals(meta, opened.media.meta)
            assertArrayEquals(bytes, opened.media.file.decrypt(media.bytes))
            assertNull(pair.second.clear(incoming.events(peer, id, now, expiry).single(), expiry))
        }
        val ourCopy = requireNotNull(read(JSONObject(wire), room, owner))
        val events = ourCopy.events(owner, id, now, Long.MAX_VALUE)
        assertEquals(2, events.size)
        for (event in events) {
            val session = sessions.getValue(event.packet.recipient)
            session.ingest(listOf(event), now)
            assertFalse(session.pending)
            val clear = requireNotNull(ourCopy.open(event, requireNotNull(session.clear(event, now))))
            assertEquals("Private group caption", parseProtectedMedia(clear, now, "test", now)?.media?.caption)
        }
    }

    @Test fun rosterAndRoomChangesCannotSubstituteNewRecipientsOrAuthenticateReplacementContent() {
        val room = room(first, second)
        val (a, b) = pairedAutomaticSessions(owner, first, room.id)
        val (c, _) = pairedAutomaticSessions(owner, second, room.id)
        val sessions = mapOf(first to a, second to c)
        val sent = AutomaticGroup.seal(room, owner, sessions, body(), now, Long.MAX_VALUE)
        val wire = requireNotNull(sent.inlineContent())
        val original = requireNotNull(read(JSONObject(wire), room))
        val event = original.events(first, id, now, Long.MAX_VALUE).single()
        b.ingest(listOf(event), now)
        val clear = requireNotNull(b.clear(event, now))
        assertNotNull(original.open(event, clear))
        assertNull(AutomaticGroup.read(JSONObject(wire), room, first, second, "test"))
        assertNull(read(JSONObject(wire), room.copy(id = "!another:test")))
        assertNull(read(JSONObject(wire), room.copy(encrypted = false)))
        assertNull(read(JSONObject(wire), room.copy(peerVerified = false)))
        assertNull(read(JSONObject(wire), room(first, invited), invited))
        val rejoined = room.copy(members = room.members.map {
            if (it.userId == first) it.copy(membershipEvent = "$" + "rejoined") else it
        })
        assertNull(read(JSONObject(wire), rejoined))
        val ownChange = requireNotNull(AutomaticGroup.read(JSONObject(wire), rejoined, first, owner, "test",
            previousLabels = setOf("$" + "join-$first")))
        assertTrue(ownChange.historical)
        assertFalse(ownChange.onlySenderMembershipChanged)
        val departed = room.copy(members = room.members.filter { it.userId != owner })
        val cached = requireNotNull(read(JSONObject(wire), departed))
        assertTrue(cached.historical)
        assertNotNull(cached.open(event, clear))
        val editedProfile = room.copy(members = room.members.map {
            if (it.userId == owner) it.copy(membershipEvent = "$" + "changed-label") else it
        })
        assertTrue(requireNotNull(read(JSONObject(wire), editedProfile)).historical)
        assertTrue(requireNotNull(read(JSONObject(wire), editedProfile)).onlySenderMembershipChanged)
        assertFalse(cached.onlySenderMembershipChanged)
        val history = requireNotNull(read(JSONObject(wire), room(first)))
        assertTrue(history.historical)
        assertNotNull(history.open(event, clear))
        assertNull(read(JSONObject(wire).put("file", JSONObject()), room))
        val changed = JSONObject(wire)
        val body = changed.getJSONObject(AUTOMATIC_GROUP_FIELD).getJSONObject("bundle")
        val cipher = body.getString("ciphertext")
        body.put("ciphertext", (if (cipher.first() == 'A') "B" else "A") + cipher.drop(1))
        assertNull(requireNotNull(read(changed, room)).open(event, clear))
        body.put("ciphertext", cipher)
        body.getJSONArray("joined").getJSONArray(2).put(1, "$" + "new-join")
        assertNull(requireNotNull(read(changed, room)).open(event, clear))
        body.getJSONArray("packets").put(1, body.getJSONArray("packets").get(0))
        assertNull(read(changed, room))
    }

    @Test fun preflightAndDiscardLeaveNoPartialKeyPackets() {
        val group = room(first, second)
        val a = pairedAutomaticSessions(owner, first, group.id).first
        val c = pairedAutomaticSessions(owner, second, group.id).first
        val sessions = mapOf(first to a, second to c)
        val pending = c.seal(body("other"), now, Long.MAX_VALUE)
        fun refuse(room: MessengerRoom = group, peers: Map<String, AutomaticConversation> = sessions,
            content: JSONObject = body()) {
            assertThrows(IllegalArgumentException::class.java) {
                AutomaticGroup.seal(room, owner, peers, content, now, Long.MAX_VALUE)
            }
            assertFalse(a.pending)
        }
        refuse()
        c.abandon(pending)
        refuse(peers = mapOf(first to a))
        refuse(peers = mapOf(first to c, second to a))
        refuse(room = group.copy(canPost = false))
        refuse(room = group.copy(members = group.members +
            MessengerGroupMember(invited, MessengerMembership.Invited, false)))
        refuse(content = body("a".repeat(AUTOMATIC_MAX_CONTENT)))
        val sent = AutomaticGroup.seal(group, owner, sessions, body(), now, Long.MAX_VALUE)
        assertTrue(sessions.values.all { it.pending })
        sent.abandon(sessions)
        assertFalse(sessions.values.any { it.pending })
        for (event in sent.events(owner, id, now, Long.MAX_VALUE))
            assertNull(sessions.getValue(event.packet.recipient).clear(event, now))
    }

    @Test fun fullRoomUsesOneBoundedEncryptedUploadAndChecksBothIntegrityLayers() {
        val names = List(GROUP_MAX_MEMBERS - 1) { "@peer$it:test" }
        val room = room(*names.toTypedArray())
        val sessions = mutableMapOf<String, AutomaticConversation>()
        var recipient: AutomaticConversation? = null
        for (name in names) {
            val pair = pairedAutomaticSessions(owner, name, room.id)
            sessions[name] = pair.first
            if (name == names.last()) recipient = pair.second
        }
        val message = "private media caption".repeat(100)
        val group = AutomaticGroup.seal(room, owner, sessions, body(message), now, Long.MAX_VALUE)
        assertNull(group.inlineContent())
        assertEquals(99, group.packets.size)
        val upload = group.upload()
        val wire = JSONObject(group.referenceContent(upload.fileAt("mxc://test/bundle"), "test"))
        assertFalse(wire.toString().contains(message))
        assertNull(automaticGroupReference(wire, "foreign"))
        val ref = requireNotNull(automaticGroupReference(wire, "test"))
        assertTrue(ref.meta.size in 42_001L..1_048_576L)
        assertEquals(ref.meta.size, upload.bytes.size.toLong())
        assertThrows(IllegalStateException::class.java) { ref.file.decrypt(upload.bytes.copyOf(100)) }
        val data = ref.file.decrypt(upload.bytes)
        assertFalse(data.decodeToString().contains(message))
        val last = names.last()
        assertNull(read(wire, room, last))
        assertNull(read(wire, room, last, data.copyOf(data.size - 1)))
        assertNull(read(wire, room, last, data.clone().also { it[10] = it[10].inc() }))
        val incoming = requireNotNull(read(wire, room, last, data))
        assertEquals(message, receive(incoming, last, requireNotNull(recipient)).getString("body"))
        val reference = wire.getJSONObject(AUTOMATIC_GROUP_FIELD).getJSONObject("reference")
        for (size in listOf(0, -1, 42_000, 1_048_577, "42001", 42_001.5)) {
            reference.put("size", size)
            assertNull(automaticGroupReference(wire, "test"))
        }
    }
}
