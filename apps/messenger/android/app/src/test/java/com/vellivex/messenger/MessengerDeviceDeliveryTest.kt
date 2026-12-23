package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerDeviceDeliveryTest {
    private val own = "@alice:example.test"
    private val peer = "@bob:example.test"
    private val id = "\$delivery-event"
    private val room = MessengerRoom("!direct:test", "Test", peer, MessengerMembership.Joined, true, true)
    private val text = JSONObject().put("body", "hello").put("msgtype", "m.text")

    private fun group(count: Int = 3) = room.copy(id = "!group:test", peerId = null, isGroup = true,
        canReadHistory = true, members = List(count) { index ->
            val user = when (index) { 0 -> own; 1 -> peer; else -> "@member$index:example.test" }
            MessengerGroupMember(user, MessengerMembership.Joined, true, "\$join$index")
        })

    @Test fun groupDeliveryRequiresEveryVerifiedJoinedMemberAndTheOriginalMembershipRevision() {
        assertFalse(ChatSharing().sharesGroupDelivery)
        assertFalse(ChatSharing(true, true, delivery = true, attachmentDelivery = true).sharesGroupDelivery)
        assertFalse(ChatSharing(groupDelivery = true).groupAttachmentDelivery)
        assertFalse(ChatSharing(groupAttachmentDelivery = true).groupDelivery)
        assertNotNull(group(GROUP_DELIVERY_LIMIT).groupDeliveryAudience(own))
        assertTrue(GROUP_DELIVERY_BATCH_MS >= 5_000)
        val original = group()
        val audience = requireNotNull(original.groupDeliveryAudience(own))
        val candidate = DeliveryCandidate(original.id, peer, id, 2_000, group = audience)
        assertTrue(candidate.eligible(original, own))
        assertTrue(candidate.eligible(original.copy(members = original.members.reversed()), own))
        assertFalse(candidate.copy(peer = own).eligible(original, own))
        assertFalse(candidate.copy(peer = "@stranger:example.test").eligible(original, own))
        assertFalse(candidate.copy(group = null).eligible(original, own))
        assertFalse(candidate.eligible(original.copy(canPost = false), own))
        assertFalse(candidate.eligible(original.copy(id = "!other:test"), own))
        assertFalse(candidate.eligible(group(2), own))
        val last = original.members.last()
        fun changed(member: MessengerGroupMember) = original.copy(members = original.members.dropLast(1) + member)
        assertFalse(candidate.eligible(changed(last.copy(membershipEvent = "\$rejoined")), own))
        for (invalid in listOf(room, group(1), group(GROUP_DELIVERY_LIMIT + 1),
            original.copy(encrypted = false), original.copy(membership = MessengerMembership.Invited),
            original.copy(peerVerified = false), original.copy(canReadHistory = false),
            original.copy(selfNotes = true), original.copy(contactKeyChanged = true),
            changed(last.copy(verified = false)), changed(last.copy(membershipEvent = null)),
            changed(last.copy(membershipEvent = "\$join1")), changed(last.copy(membershipEvent = "local")),
            changed(last.copy(userId = peer)), changed(last.copy(userId = "@x:other.test")),
            changed(last.copy(membership = MessengerMembership.Invited)))) {
            assertNull(invalid.groupDeliveryAudience(own))
            assertFalse(candidate.eligible(invalid, own))
        }
        assertNull(original.groupDeliveryAudience("@other:example.test"))
    }

    @Test fun hundredMemberDeliveryIsCompactBoundedAndScopedToTheExactRoster() {
        val full = group(100)
        val audience = requireNotNull(full.groupDeliveryAudience(own))
        val queue = DeviceDeliveryQueue(groupQueue = true)
        val delays = mutableSetOf<Long>()
        full.members.forEachIndexed { index, member ->
            delays.add(audience.batchDelay(member.userId))
            if (member.userId != own) queue.offer(DeliveryCandidate(full.id, member.userId,
                "\$event$index", 2_000L, group = audience))
        }
        assertEquals(100, delays.size)
        assertTrue(delays.all { it in 5_000L..17_000L })
        val batches = generateSequence { queue.next().ifEmpty { null } }.toList()
        assertEquals(7, batches.size)
        assertEquals(99, batches.flatten().map { it.event }.toSet().size)
        val reversed = full.copy(members = full.members.reversed()).groupDeliveryAudience(peer)
        val other = full.copy(members = full.members.dropLast(1) + full.members.last().copy(membershipEvent = "\$new"))
        for (batch in batches) {
            val ids = batch.map { it.event }
            val notice = encryptedDeliveryContent(ids, audience)
            assertTrue(notice.toString().length < 600)
            assertFalse(notice.toString().contains(peer))
            assertEquals(ids.toSet(), deliveryTargets(notice, reversed))
            assertNull(deliveryTargets(notice, other.groupDeliveryAudience(own)))
            assertNull(deliveryTargets(notice, group(10).groupDeliveryAudience(own)))
        }
        assertNull(group(101).groupDeliveryAudience(own))
    }

    @Test fun groupNoticesAreHiddenControlsBoundToTheSameRosterWithoutNamesOrReadMarkers() {
        val original = group()
        val audience = requireNotNull(original.groupDeliveryAudience(own))
        val first = encryptedDeliveryContent(listOf(id), audience)
        assertFalse(first.toString().contains(peer))
        assertFalse(first.toString().contains("m.read"))
        assertFalse(first.toString().contains(original.id))
        assertFalse(isOrdinaryDeliveryText(first))
        assertNull(deliveryTargets(first))
        assertNull(deliveryTargets(encryptedDeliveryContent(listOf(id)), audience))
        assertEquals(setOf(id), deliveryTargets(first, original.groupDeliveryAudience(peer)))
        val after = group(2).groupDeliveryAudience(own)
        assertNull(deliveryTargets(first, after))
        val replacement = original.copy(members = original.members.map {
            if (it.userId == peer) it.copy(membershipEvent = "\$new") else it
        })
        assertNull(deliveryTargets(first, replacement.groupDeliveryAudience(own)))
        assertNull(deliveryTargets(first.put("m.relates_to", JSONObject()), audience))
        val queue = DeviceDeliveryQueue()
        val pending = DeliveryCandidate(original.id, peer, id, 1_000, group = audience)
        assertTrue(queue.offer(pending))
        assertFalse(queue.offer(pending.copy(event = "\$second", group = after)))
        assertEquals(listOf(pending), queue.next())
        assertEquals(after, queue.next().single().group)
        assertTrue(queue.next().isEmpty())
    }

    @Test fun delayedLiveEventsCannotCrossAnOptInBoundaryEvenWhenTheServerClockLeads() {
        val audience = requireNotNull(group().groupDeliveryAudience(own))
        for (roster in listOf(null, audience)) for (file in listOf(false, true)) {
            val old = DeliveryCandidate(roster?.room ?: room.id, peer, id, 12_500L, attachment = file, group = roster)
            assertTrue(old.current(12_000L, 12_000L))
            val since = prospectiveDeliveryStart(12_000L, old.at)
            assertEquals(12_501L, since)
            assertFalse(old.current(since, 12_000L))
            assertFalse(old.current(since, 12_800L))
            assertFalse(old.copy(at = since).current(since, 12_000L))
            assertTrue(old.copy(at = since).current(since, since))
        }
        assertEquals(12_000L, prospectiveDeliveryStart(12_000L, 11_000L))
        assertEquals(12_001L, prospectiveDeliveryStart(12_000L, 12_000L))
        assertEquals(42_001L, prospectiveDeliveryStart(12_000L, 42_000L))
        for (invalid in listOf(-1L, 42_001L, Long.MAX_VALUE))
            assertThrows(IllegalArgumentException::class.java) { prospectiveDeliveryStart(12_000L, invalid) }
        assertThrows(IllegalArgumentException::class.java) { prospectiveDeliveryStart(0L, 0L) }
    }

    @Test fun sharingIsIndependentAndOffByDefault() {
        assertFalse(ChatSharing().delivery)
        assertFalse(ChatSharing(read = true, typing = true).delivery)
        val delivery = ChatSharing(delivery = true)
        assertFalse(delivery.read)
        assertFalse(delivery.typing)
        val candidate = DeliveryCandidate(room.id, peer, id, 4_000)
        assertFalse(candidate.current(0, 4_100))
        assertFalse(candidate.current(4_001, 4_100))
        assertTrue(candidate.current(3_999, 4_100))
        assertFalse(candidate.current(3_999, 605_000))
        assertFalse(candidate.copy(at = 250_000).current(1, 4_100))
    }

    @Test fun onlyJoinedEncryptedVerifiedDirectContacts() {
        assertTrue(verifiedDeliveryPeer(room, own, peer))
        assertFalse(verifiedDeliveryPeer(room, own, own))
        assertFalse(verifiedDeliveryPeer(room, own, "@unknown:example.test"))
        assertFalse(verifiedDeliveryPeer(room.copy(isGroup = true), own, peer))
        assertFalse(verifiedDeliveryPeer(room.copy(peerId = null), own, peer))
        assertFalse(verifiedDeliveryPeer(room.copy(encrypted = false), own, peer))
        assertFalse(verifiedDeliveryPeer(room.copy(peerVerified = false), own, peer))
        assertFalse(verifiedDeliveryPeer(room.copy(contactKeyChanged = true), own, peer))
        assertFalse(verifiedDeliveryPeer(room.copy(selfNotes = true), own, peer))
        assertFalse(verifiedDeliveryPeer(room.copy(membership = MessengerMembership.Invited), own, peer))
    }

    @Test fun excludesTemporaryMessagesCallsEditsMediaAndFutureControlFields() {
        assertTrue(isOrdinaryDeliveryText(text))
        for (field in listOf("com.vellivex.view_once", "com.vellivex.timed_text", "com.vellivex.forwarded",
            "com.vellivex.call", "com.vellivex.group_call", "com.vellivex.group_request.v1", "com.vellivex.reaction",
            "m.new_content", "m.relates_to", DEVICE_DELIVERY_FIELD, "arbitrary.extra")) {
            assertFalse(field, isOrdinaryDeliveryText(JSONObject(text.toString()).put(field, true)))
        }
        assertFalse(isOrdinaryDeliveryText(JSONObject().put("msgtype", "m.file").put("body", "file")))
        assertFalse(isOrdinaryDeliveryText(JSONObject().put("msgtype", "m.text").put("body", "")))
    }

    @Test fun noReadMarkersBodyTextOrFeedbackLoops() {
        val packet = encryptedDeliveryContent(listOf(id))
        assertEquals("m.notice", packet.getString("msgtype"))
        assertFalse(isOrdinaryDeliveryText(packet))
        assertFalse(packet.toString().contains("hello"))
        assertFalse(packet.toString().contains(peer))
        assertFalse(packet.toString().contains("m.read"))
        assertFalse(packet.toString().contains("m.relates_to"))
        assertEquals(setOf(id), deliveryTargets(packet))
        assertNull(deliveryTargets(packet.put("m.new_content", JSONObject())))
        assertNull(deliveryTargets(encryptedDeliveryContent(listOf(id)).put("msgtype", "m.text")))
        assertNull(deliveryTargets(encryptedDeliveryContent(listOf(id)).put(DEVICE_DELIVERY_FIELD, JSONArray(listOf(id,id)))))
        assertNull(deliveryTargets(encryptedDeliveryContent(listOf(id)).put(DEVICE_DELIVERY_FIELD, JSONArray(listOf("txn")))))
        assertTrue(runCatching { encryptedDeliveryContent(List(17) { "\$event$it" }) }.isFailure)
    }

    @Test fun batchesAreBoundedDeduplicatedAndNeverMixRoomsOrSenders() {
        val pending = DeviceDeliveryQueue()
        val first = DeliveryCandidate(room.id, peer, id, 2_000)
        assertTrue(pending.offer(first))
        assertFalse(pending.offer(first))
        assertFalse(pending.offer(first.copy(room = "!other:test", event = "\$other")))
        assertFalse(pending.offer(first.copy(peer = "@other:test", event = "\$different")))
        repeat(80) { pending.offer(first.copy(event = "\$sent$it")) }
        val batches = generateSequence { pending.next().ifEmpty { null } }.toList()
        assertTrue(batches.all { it.size <= 16 && it.map { entry -> entry.room to entry.peer }.toSet().size == 1 })
        assertEquals(64, batches.flatten().map { it.event }.toSet().size)
        assertTrue(pending.offer(first.copy(event = "\$new")))
    }

    @Test fun deliveryIsSpecificToAnOwnServerEventAndNeverCreatesReadStatus() {
        val message = MessengerMessage(id, own, "Hello", 900, true, MessengerDelivery.Sent)
        assertTrue(message.canShowDeviceDelivery())
        assertFalse(message.copy(own = false).canShowDeviceDelivery())
        assertFalse(message.copy(delivery = MessengerDelivery.Queued).canShowDeviceDelivery())
        assertFalse(message.copy(expiresAt = 12_000).canShowDeviceDelivery())
        assertFalse(message.copy(callRecord = true).canShowDeviceDelivery())
        assertFalse(message.copy(replyToId = "\$another").canShowDeviceDelivery())
        val confirmed = message.copy(deviceDelivered = true)
        assertEquals(MessengerDelivery.Sent, confirmed.delivery)
        assertTrue(readCounts(listOf(confirmed), emptyList()).isEmpty())
        assertNull(visibleReadTarget(listOf(confirmed), setOf(confirmed.id)))
    }

    @Test fun mediaConsentIsIndependentAndOnlyOrdinaryLocalEncryptedEnvelopesQualify() {
        assertFalse(ChatSharing(delivery = true, read = true, typing = true).attachmentDelivery)
        assertFalse(ChatSharing(attachmentDelivery = true).delivery)
        val file = MatrixMediaUpload.seal(byteArrayOf(1, 2, 3)).fileAt("mxc://example.test/blob")
        val examples = listOf(attachmentMetadata("photo.jpg", "image/jpeg", 3, false, null),
            attachmentMetadata("clip.mp4", "video/mp4", 3, false, 420),
            attachmentMetadata("document.txt", "text/plain", 3, false, null),
            attachmentMetadata("voice.ogg", "audio/ogg", 3, true, 420))
        for (meta in examples) {
            fun packet() = mediaContent(meta, "", file)
            fun accepted(content: JSONObject) = isOrdinaryDeliveryMedia(content, "example.test")
            assertTrue(meta.name, accepted(packet()))
            assertFalse(isOrdinaryDeliveryMedia(packet(), "elsewhere.test"))
            for (key in listOf(VIEW_ONCE_FIELD, EXPIRY_FIELD, PROFILE_SHARE_FIELD, DEVICE_DELIVERY_FIELD,
                "com.vellivex.forwarded", "m.relates_to", "m.new_content", "arbitrary.future.control")) {
                assertFalse(key, accepted(packet().put(key, true)))
            }
            assertFalse(accepted(packet().put("msgtype", "m.text")))
            assertFalse(accepted(packet().put("file", JSONObject())))
            assertFalse(accepted(packet().apply { getJSONObject("info").put("size", "3") }))
            assertFalse(accepted(packet().apply { getJSONObject("info").put("size", 0) }))
            assertFalse(accepted(packet().apply { getJSONObject("info").put("expiry", 5000) }))
            val message = MessengerMessage(id, own, "", 1, true, MessengerDelivery.Sent, meta)
            assertTrue(message.canShowDeviceDelivery())
            assertFalse(message.copy(attachment = meta.copy(viewOnce = true)).canShowDeviceDelivery())
            assertFalse(message.copy(forwarded = true).canShowDeviceDelivery())
            assertFalse(message.copy(expiresAt = 300L).canShowDeviceDelivery())
        }
        assertFalse(isOrdinaryDeliveryText(JSONObject(text.toString()).put(PROFILE_SHARE_FIELD, true)))
    }

    @Test fun queuedConfirmationIsDroppedWhenTheVerifiedKeyChanges() {
        val target = room.copy(contactKeyRevision = ContactKeyRevision("original"))
        val pending = DeliveryCandidate(room.id, peer, id, 1_000, attachment = true, revision = target.contactKeyRevision)
        assertTrue(pending.matchesKey(target))
        assertFalse(pending.matchesKey(room))
        assertFalse(pending.copy(revision = null).matchesKey(room))
        assertFalse(pending.matchesKey(target.copy(contactKeyRevision = ContactKeyRevision("other"))))
        assertFalse(pending.matchesKey(target.copy(contactKeyChanged = true)))
        assertFalse(pending.matchesKey(target.copy(id = "another")))
    }

    @Test fun voiceAndFileSubfieldsCannotCarryFutureControls() {
        val voice = attachmentMetadata("note.ogg", "audio/ogg", 3, true, 100)
        fun packet() = mediaContent(voice, "", MatrixMediaUpload.seal(byteArrayOf(1, 2, 3)).fileAt("mxc://example.test/note"))
        for (key in listOf("file", "org.matrix.msc1767.audio", "org.matrix.msc3245.voice")) {
            val altered = packet().apply { getJSONObject(key).put("control", true) }
            assertFalse(isOrdinaryDeliveryMedia(altered, "example.test"))
        }
        assertTrue(isOrdinaryDeliveryMedia(JSONObject(packet().toString()), "example.test"))
    }
}
