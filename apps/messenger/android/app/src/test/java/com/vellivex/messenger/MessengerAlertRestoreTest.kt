package com.vellivex.messenger

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerAlertRestoreTest {
    @Test fun outageLongerThanInitialRetriesRecoversOnTheSameNetwork() = runBlocking {
        val waits = mutableListOf<Long>()
        var attempts = 0
        val result = restoreAlertSession({ AlertRestoreState.Try }, { ++attempts == 8 }) {
            waits.add(it)
            false
        }
        assertTrue(result)
        assertEquals(8, attempts)
        assertEquals(listOf(5000L, 20000L, 60000L, 120000L, 300000L, 300000L, 300000L), waits)
    }

    @Test fun networkReturnWakesLongWaitAndRestartsShortRetries() = runBlocking {
        var status = AlertRestoreState.Offline
        val waits = mutableListOf<Long>()
        var attempts = 0
        assertTrue(restoreAlertSession({ status }, { ++attempts == 2 }) {
            waits.add(it)
            status = AlertRestoreState.Try
            waits.size == 1
        })
        assertEquals(listOf(300000L, 5000L), waits)
        assertEquals(2, attempts)
    }

    @Test fun wakingAfterOptOutDoesNotReopenSession() = runBlocking {
        var status = AlertRestoreState.Try
        var attempts = 0
        assertFalse(restoreAlertSession({ status }, { attempts++; false }) {
            status = AlertRestoreState.Stop
            true
        })
        assertEquals(1, attempts)
    }

    @Test fun foregroundRestoreWinsWithoutSecondLogin() = runBlocking {
        var status = AlertRestoreState.Busy
        assertTrue(restoreAlertSession({ status }, { error("duplicate restore") }) {
            status = AlertRestoreState.Ready
            false
        })
    }

    @Test fun stoppingServiceCancelsPendingRetry() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        var attempts = 0
        val job = launch {
            restoreAlertSession({ AlertRestoreState.Try }, { attempts++; false }) {
                waiting.complete(Unit)
                awaitCancellation()
            }
        }
        waiting.await()
        job.cancelAndJoin()
        assertEquals(1, attempts)
    }

    @Test fun directRingingFollowsTrustAccountAndDeadline() {
        val self = "@bob:test"
        val peer = "@alice:test"
        val invite = newMessengerCallInvite("!chat:test", peer, self, true)
        val room = MessengerRoom(invite.roomId, "Contact", peer, MessengerMembership.Joined, true, true)
        val state = MessengerState(userId = self, recovery = MessengerRecovery.Ready, rooms = listOf(room))
        val now = invite.expiresAt - 1
        assertTrue(state.allowsRinging(invite, now))
        assertFalse(state.allowsRinging(invite, invite.expiresAt))
        assertFalse(state.copy(userId = peer).allowsRinging(invite, now))
        assertFalse(state.copy(rooms = emptyList()).allowsRinging(invite, now))
        assertFalse(state.copy(rooms = listOf(room.copy(peerVerified = false))).allowsRinging(invite, now))
        assertFalse(state.copy(rooms = listOf(room.copy(contactComparison = ContactComparison.Changed))).allowsRinging(invite, now))
    }

    @Test fun groupRingingNeedsACurrentVerifiedRosterAndOriginalSender() {
        val participants = listOf("@a:test", "@b:test", "@c:test").mapIndexed { index, user ->
            MessengerGroupMember(user, MessengerMembership.Joined, true, "join-$index")
        }
        val room = MessengerRoom("!group:test", "Group", null, MessengerMembership.Joined, true, true,
            isGroup = true, members = participants, canReadHistory = true)
        val binding = MessengerGroupCallBinding(room.id, "epoch",
            participants.map { MessengerGroupCallMember(it.userId, requireNotNull(it.membershipEvent)) })
        val call = MessengerGroupCall.new("call", binding, participants.first().userId, false)
        val event = MessengerGroupCallEvent(call, call.caller)
        val state = MessengerState(userId = participants.last().userId, recovery = MessengerRecovery.Ready, rooms = listOf(room))
        val now = call.expiresAt - 1
        assertTrue(state.allowsRinging(event, now))
        assertFalse(state.allowsRinging(event, call.expiresAt))
        assertFalse(state.allowsRinging(event.copy(sender = participants[1].userId), now))
        assertFalse(state.allowsRinging(event.copy(deviceId = "device"), now))
        assertFalse(state.copy(userId = null).allowsRinging(event, now))
        assertFalse(state.copy(userId = "@other:test").allowsRinging(event, now))
        assertFalse(state.copy(userId = call.caller).allowsRinging(event, now))
        assertFalse(state.copy(recovery = MessengerRecovery.Checking).allowsRinging(event, now))
        val changed = participants.dropLast(1) + participants.last().copy(membershipEvent = "rejoined")
        assertFalse(state.copy(rooms = listOf(room.copy(members = changed))).allowsRinging(event, now))
        assertFalse(state.copy(rooms = listOf(room.copy(peerVerified = false))).allowsRinging(event, now))
    }
}
