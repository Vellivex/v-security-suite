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
}
