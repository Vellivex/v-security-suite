package com.vellivex.messenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerSwipeReplyPolicyTest {
    private val room = MessengerRoom("!gesture:example.test", "Fixture", "@peer:example.test",
        MessengerMembership.Joined, encrypted = true, peerVerified = true)
    private val state = MessengerState(userId = "@owner:example.test", selectedRoomId = room.id, rooms = listOf(room),
        connection = MessengerConnection.Synced, recovery = MessengerRecovery.Ready)
    private val message = MessengerMessage("\$received", requireNotNull(room.peerId), "A message", 100L, false,
        MessengerDelivery.Received)

    @Test fun replyAndMenuShareTheSameDeliveryAndConversationChecks() {
        assertTrue(state.allowsMessageActions(message))
        assertTrue(state.allowsMessageActions(message.copy(own = true, delivery = MessengerDelivery.Sent)))
        assertFalse(state.allowsMessageActions(message.copy(delivery = MessengerDelivery.Failed)))
        assertFalse(state.allowsMessageActions(message.copy(delivery = MessengerDelivery.Queued)))
        assertFalse(state.copy(busy = true).allowsMessageActions(message))
        assertFalse(state.copy(connection = MessengerConnection.Offline).allowsMessageActions(message))
        assertFalse(state.copy(recovery = MessengerRecovery.KeyRequired).allowsMessageActions(message))
        for (blocked in listOf(room.copy(peerVerified = false), room.copy(encrypted = false), room.copy(canPost = false),
            room.copy(membership = MessengerMembership.Invited), room.copy(contactComparison = ContactComparison.Changed))) {
            assertFalse(state.copy(rooms = listOf(blocked)).allowsMessageActions(message))
        }
    }

    @Test fun onlyLiveEventTargetsRemainAvailableWhileTheTimerRuns() {
        assertTrue(message.isReplyTargetAt(200L))
        assertFalse(message.copy(id = "local-echo").isReplyTargetAt(200L))
        val timed = message.copy(expiresAt = 200L)
        assertTrue(timed.isReplyTargetAt(199L))
        assertFalse(timed.isReplyTargetAt(200L))
        assertFalse(timed.isReplyTargetAt(201L))
    }

    @Test fun aScrollAnOutwardSwipeOrALongPressLeavesTheBubbleStill() {
        val drag = ReplyDrag(8f, 64f, 500L)
        assertTrue(drag.move(4f, 2f, 20L))
        assertFalse(drag.claimed)
        assertFalse(drag.move(2f, -16f, 40L))
        assertFalse(drag.move(12f, 10f, 40L))
        assertFalse(drag.move(-25f, 0f, 40L))
        assertFalse(drag.move(90f, 0f, 500L))
        assertFalse(drag.claimed)
        assertFalse(drag.ready)
        assertEquals(0f, drag.distance, 0f)
    }

    @Test fun thresholdRequiresAnIntentionalPullAndBackingOutDisarmsIt() {
        val drag = ReplyDrag(8f, 64f, 500L)
        assertTrue(drag.move(24f, -2f, 30L))
        assertTrue(drag.claimed)
        drag.move(63f, -2f, 60L)
        assertFalse(drag.ready)
        drag.move(64f, -2f, 90L)
        assertTrue(drag.ready)
        drag.move(400f, 0f, 120L)
        assertEquals(80f, drag.distance, 0f)
        drag.move(26f, 1f, 150L)
        assertFalse(drag.ready)
        drag.move(-10f, 0f, 180L)
        assertEquals(0f, drag.distance, 0f)
    }
}
