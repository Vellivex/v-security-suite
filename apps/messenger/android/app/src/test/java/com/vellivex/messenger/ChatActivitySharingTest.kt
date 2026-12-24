package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class ChatActivitySharingTest {
    private val alice = "@alice:test"
    private val bob = "@bob:test"
    private val room = MessengerRoom("!room:test", "Chat", bob, MessengerMembership.Joined, true, true)
    private fun message(id: String, own: Boolean, state: MessengerDelivery = if (own) MessengerDelivery.Sent
        else MessengerDelivery.Received) = MessengerMessage(id, if (own) alice else bob, "hello", 1, own, state)

    @Test fun receiptsRequireAnExplicitKnownPositionAndOnlyCountEachPeerOnce() {
        val messages = listOf(message("\$a", true), message("\$b", false), message("\$c", true),
            message("queued", true, MessengerDelivery.Queued))
        assertTrue(readCounts(messages, listOf(setOf("\$unknown"))).isEmpty())
        assertEquals(mapOf("\$a" to 2, "\$c" to 1), readCounts(messages, listOf(setOf("\$a", "\$b"), setOf("\$c"))))
    }

    @Test fun onlyAVisibleReceivedRemoteEventMayBeAcknowledged() {
        val messages = listOf(message("\$first", false), message("local", false), message("\$own", true),
            message("\$later", false))
        assertEquals("\$first", visibleReadTarget(messages, setOf("\$first", "local", "\$own")))
        assertNull(visibleReadTarget(messages, setOf("local", "\$own")))
    }

    @Test fun groupReadDetailFiltersDeparturesDeduplicatesThreadsAndDoesNotInferDelivery() {
        val carol = "@carol:test"
        val messages = listOf(message("\$a", true), message("\$b", false),
            message("\$c", true).copy(groupDeliveredTo = setOf(bob)), message("\$draft", true, MessengerDelivery.Queued))
        val positions = mapOf(bob to setOf("\$a", "\$b"), carol to setOf("\$c", "\$unknown"),
            "@left:test" to setOf("\$c"), alice to setOf("\$c"))
        val status = chatReadStatus(1, messages, positions, setOf(bob, carol))
        assertEquals(1, status.typing)
        assertEquals(mapOf("\$a" to 2, "\$c" to 1), status.readCounts)
        assertEquals(setOf(bob, carol), status.readers("\$a"))
        assertEquals(setOf(carol), status.readers("\$c"))
        assertTrue(status.readers("\$b").isEmpty())
        assertTrue(status.readers("\$draft").isEmpty())
        assertTrue(chatReadStatus(0, messages, emptyMap(), setOf(bob)).readers("\$c").isEmpty())
    }

    @Test fun readPositionsRemainAvailableBeyondTheSmallGroupDeliveryLimit() {
        val peers = (1 until GROUP_MAX_MEMBERS).map { "@member$it:test" }.toSet()
        val status = chatReadStatus(0, listOf(message("\$a", true)), peers.associateWith { setOf("\$a") }, peers)
        assertEquals(GROUP_MAX_MEMBERS - 1, status.readCounts["\$a"])
        assertEquals(peers, status.readers("\$a"))
    }

    @Test fun indicatorsUseJoinedVerifiedPeersAndNeverTheLocalAccount() {
        assertEquals(setOf(bob), room.activityPeers(alice))
        assertTrue(room.copy(encrypted = false).activityPeers(alice).isEmpty())
        assertTrue(room.copy(membership = MessengerMembership.Invited).activityPeers(alice).isEmpty())
        val participants = listOf(MessengerGroupMember(alice, MessengerMembership.Joined, true),
            MessengerGroupMember(bob, MessengerMembership.Joined, true),
            MessengerGroupMember("@invited:test", MessengerMembership.Invited, true),
            MessengerGroupMember("@unverified:test", MessengerMembership.Joined, false))
        val group = room.copy(isGroup = true, peerId = null, canReadHistory = true, members = participants)
        assertEquals(setOf(bob), group.activityPeers(alice))
        assertTrue(group.copy(canReadHistory = false).activityPeers(alice).isEmpty())
        assertTrue(group.copy(peerVerified = false).activityPeers(alice).isEmpty())
    }

    @Test fun receiptsSkipSliversAndMessagesWhoseEndIsStillOffscreen() {
        assertFalse(readableReceiptRow(-39, 40, 0, 100))
        assertFalse(readableReceiptRow(-50, 200, 0, 100))
        assertFalse(readableReceiptRow(80, 40, 0, 100))
        assertTrue(readableReceiptRow(-100, 200, 0, 100))
        assertTrue(readableReceiptRow(60, 40, 0, 100))
    }

    @Test fun typingRenewsAtIntervalsAndRestartsImmediatelyAfterStopping() {
        val visit = ChatVisit(alice, room.id)
        assertTrue(visit.typingDue(1))
        visit.typingSent(1)
        for (now in 2L..8_000L step 100L) assertFalse(visit.typingDue(now))
        assertTrue(visit.typingDue(8_001))
        visit.typingSent(8_001)
        assertFalse(visit.typingDue(8_100))
        visit.typingStopped()
        assertTrue(visit.typingDue(8_101))
        visit.visible = false
        assertFalse(visit.typingDue(99_000))
    }

    @Test fun existingOrLaterPublicReceiptsPreventDuplicatesAndBackwardUpdates() {
        val visit = ChatVisit(alice, room.id)
        val first = message("\$first", false)
        val second = message("\$second", false)
        val third = message("\$third", false)
        val own = message("\$own", true)
        val messages = listOf(first, second, third, own)
        assertFalse(visit.canAdvance(messages, own.id))
        assertFalse(visit.canAdvance(messages, "local"))
        assertFalse(visit.canAdvance(messages, first.id, setOf(second.id)))
        assertFalse(visit.canAdvance(messages, second.id, setOf(second.id)))
        assertTrue(visit.canAdvance(messages, second.id, setOf(first.id)))
        visit.readSent(second)
        assertFalse(visit.canAdvance(messages, first.id))
        assertFalse(visit.canAdvance(messages, second.id))
        assertTrue(visit.canAdvance(messages, third.id))
        assertFalse(visit.canAdvance(listOf(first), first.id))
        assertTrue(visit.canAdvance(listOf(third.copy(timestampMillis = 2)), third.id))
        visit.visible = false
        assertFalse(visit.canAdvance(messages, third.id))
    }
}
