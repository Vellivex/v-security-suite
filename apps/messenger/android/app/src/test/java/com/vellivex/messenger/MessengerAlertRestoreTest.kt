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
import org.matrix.rustcomponents.sdk.SyncServiceState

class MessengerAlertRestoreTest {
    private class Monitor(var status: AlertRestoreState) {
        var now = 0L
        var restores = 0
        var restarts = 0
        val waits = mutableListOf<Long?>()

        suspend fun run(
            restore: () -> Boolean = { error("unexpected session restore") },
            restart: () -> Unit = { error("unexpected sync restart") },
            wake: suspend (Long?) -> Boolean,
        ) = maintainAlertSession({ status }, { restores++; restore() }, { restarts++; restart() }, { now }) {
            check(waits.size < 30)
            waits.add(it)
            wake(it)
        }
    }

    @Test fun outageLongerThanInitialRetriesRecoversOnTheSameNetwork() = runBlocking {
        val monitor = Monitor(AlertRestoreState.Try)
        monitor.run(restore = {
            (monitor.restores == 8).also { if (it) monitor.status = AlertRestoreState.Ready }
        }) {
            if (it == null) monitor.status = AlertRestoreState.Stop else monitor.now += it
            false
        }
        assertEquals(8, monitor.restores)
        assertEquals(listOf(5000L, 20000L, 60000L, 120000L, 300000L, 300000L, 300000L, null), monitor.waits)
    }

    @Test fun networkReturnWakesLongWaitAndRestartsShortRetries() = runBlocking {
        val monitor = Monitor(AlertRestoreState.Offline)
        monitor.run(restore = { false }) {
            monitor.status = AlertRestoreState.Try
            when (monitor.waits.size) {
                1 -> true // Initial network availability wakes a five-minute offline wait.
                2 -> true // The registration callback cannot start a second restore immediately.
                3 -> { monitor.now += requireNotNull(it); false }
                4 -> { monitor.now += 6_000; true } // A new network arrives during the 20-second delay.
                else -> { monitor.status = AlertRestoreState.Stop; false }
            }
        }
        assertEquals(listOf(300000L, 5000L, 5000L, 20000L, 5000L), monitor.waits)
        assertEquals(3, monitor.restores)
        assertEquals(11_000L, monitor.now)
    }

    @Test fun handoverDuringTheRetryFloorShortensFiveMinuteOutageWithoutAnImmediateRetry() = runBlocking {
        val monitor = Monitor(AlertRestoreState.Try)
        monitor.run(restore = { false }) {
            when (monitor.waits.size) {
                1, 2, 3, 4, 7 -> { monitor.now += requireNotNull(it); false }
                5, 6 -> { monitor.now += 1_000L; true }
                else -> { monitor.status = AlertRestoreState.Stop; false }
            }
        }
        assertEquals(listOf(5000L, 20000L, 60000L, 120000L, 300000L, 4000L, 3000L, 5000L), monitor.waits)
        assertEquals(210_000L, monitor.now)
        assertEquals(6, monitor.restores)
    }

    @Test fun routineWakeupsCannotOverwriteOrReplayTheNetworkReturn() = runBlocking {
        val signals = AlertRestoreWakeups()
        try {
            signals.check()
            signals.networkReturned()
            repeat(50) { signals.check() }
            assertTrue(signals.waitForChange(1_000L))
            signals.check()
            assertFalse(signals.waitForChange(1_000L))
            signals.networkReturned()
            signals.networkReturned()
            assertTrue(signals.waitForChange(1_000L))
            signals.check()
            assertFalse(signals.waitForChange(1_000L))
        } finally { signals.close() }
    }

    @Test fun wakingAfterOptOutDoesNotReopenSession() = runBlocking {
        val monitor = Monitor(AlertRestoreState.Try)
        monitor.run(restore = { false }) {
            monitor.status = AlertRestoreState.Stop
            true
        }
        assertEquals(1, monitor.restores)
    }

    @Test fun foregroundRestoreWinsWithoutSecondLogin() = runBlocking {
        val monitor = Monitor(AlertRestoreState.Busy)
        monitor.run {
            monitor.status = if (it == null) AlertRestoreState.Stop else AlertRestoreState.Ready
            false
        }
        assertEquals(listOf(5000L, null), monitor.waits)
    }

    @Test fun stoppingServiceCancelsPendingRetry() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val monitor = Monitor(AlertRestoreState.Try)
        val job = launch {
            monitor.run(restore = { false }) {
                waiting.complete(Unit)
                awaitCancellation()
            }
        }
        waiting.await()
        job.cancelAndJoin()
        assertEquals(1, monitor.restores)
    }

    @Test fun openSessionDoesNotPollAndCanRecoverAfterAnotherLoss() = runBlocking {
        val monitor = Monitor(AlertRestoreState.Ready)
        monitor.run(restore = { monitor.status = AlertRestoreState.Ready; true }) {
            monitor.status = if (monitor.restores == 2) AlertRestoreState.Stop else AlertRestoreState.Try
            false
        }
        assertEquals(listOf(null, null, null), monitor.waits)
        assertEquals(2, monitor.restores)
    }

    @Test fun transientRunningAndRepeatedNetworkSignalsCannotCauseARestartLoop() = runBlocking {
        val monitor = Monitor(AlertRestoreState.Restart)
        monitor.run(restart = { monitor.status = AlertRestoreState.Ready }) {
            if (it != null) monitor.now += it
            monitor.status = if (monitor.restarts == 6) AlertRestoreState.Stop else AlertRestoreState.Restart
            true
        }
        assertEquals(6, monitor.restarts)
        assertEquals(listOf(5000L, 20000L, 60000L, 120000L, 300000L, 300000L), monitor.waits.filterNotNull())
    }

    @Test fun authenticationFailureDuringGracePeriodCancelsRestart() = runBlocking {
        val monitor = Monitor(AlertRestoreState.Restart)
        monitor.run {
            monitor.status = AlertRestoreState.Stop
            true
        }
        assertEquals(listOf(5000L), monitor.waits)
    }

    @Test fun sdkOwnsOfflineRetriesAndIdleNeverRestarts() {
        for (state in SyncServiceState.entries) {
            assertEquals(AlertSyncHealth.AuthRejected, state.alertHealth(authRejected = true))
            val stopped = state == SyncServiceState.ERROR || state == SyncServiceState.TERMINATED
            assertEquals(if (stopped) AlertSyncHealth.Stopped else AlertSyncHealth.Managed,
                state.alertHealth(authRejected = false))
        }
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
