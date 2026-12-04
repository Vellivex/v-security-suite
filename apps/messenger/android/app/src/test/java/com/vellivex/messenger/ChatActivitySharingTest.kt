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
}
