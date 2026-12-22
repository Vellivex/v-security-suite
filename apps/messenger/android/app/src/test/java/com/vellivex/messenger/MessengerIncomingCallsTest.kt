package com.vellivex.messenger

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class MessengerIncomingCallsTest {
    @Test fun aResumedAnswerCanOutlastTheLastFramesOfKeyguardDismissal() = runBlocking {
        var elapsed = 0L
        assertTrue(awaitAnswerScreen(current = { true }, unlocked = { elapsed >= 300 }) { elapsed += it })
        assertEquals(300L, elapsed)
        assertTrue(awaitAnswerScreen(current = { true }, unlocked = { true }) { fail("Already unlocked") })
    }

    @Test fun aStaleOrStillLockedAnswerIsNeverReleased() = runBlocking {
        var elapsed = 0L
        // Loss of the invitation, recipient or resumed state wins even on the unlock frame.
        assertFalse(awaitAnswerScreen(current = { elapsed < 200 }, unlocked = { elapsed >= 200 }) { elapsed += it })
        assertEquals(200L, elapsed)
        elapsed = 0L
        assertFalse(awaitAnswerScreen(current = { true }, unlocked = { false }) { elapsed += it })
        assertEquals(2_000L, elapsed)
        assertFalse(awaitAnswerScreen(current = { false }, unlocked = { true }) { fail("Stale gesture") })
    }

    private fun invite() = newMessengerCallInvite("!chat:example.org", "@a:example.org", "@b:example.org", true)

    @Test fun cameraFreeAnswerPreservesTheInvitationAndOnlyAsksForMicrophone() {
        val video = invite()
        val answer = AcceptedCall(video, allowStun = false, withoutCamera = true)
        assertSame(video, answer.invite)
        assertTrue(answer.invite.video)
        assertFalse(answer.wantsCamera)
        assertFalse(answer.allowStun)
        assertArrayEquals(arrayOf(android.Manifest.permission.RECORD_AUDIO), answer.permissions())
        val next = AcceptedCall(invite(), allowStun = true)
        assertTrue(next.wantsCamera)
        assertArrayEquals(arrayOf(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.CAMERA),
            next.permissions())
        assertArrayEquals(answer.permissions(), AcceptedCall(video.copy(video = false), false).permissions())
        assertThrows(IllegalArgumentException::class.java) {
            AcceptedCall(video.copy(video = false), false, withoutCamera = true)
        }
    }

    @Test fun aRestartWakesTheIdleSignalLoopBeforeTheNextPoll() = runBlocking<Unit> {
        val signals = kotlinx.coroutines.channels.Channel<String>(4)
        val reply = CompletableDeferred<String?>()
        val receiver = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            reply.complete(awaitCallDescription(signals, 3_000L))
        }
        signals.send("restart")
        assertEquals("restart", withTimeout(1_000L) { reply.await() })
        receiver.join()
        assertTrue(signals.tryReceive().isFailure)
        signals.close()
    }

    @Test fun callDescriptionSurvivesAnExpiredReplyWaitAndIsConsumedOnce() = runBlocking {
        val signals = kotlinx.coroutines.channels.Channel<String>(4)
        assertNull(awaitCallDescription(signals, 1L))
        signals.send("offer")
        assertEquals("offer", awaitCallDescription(signals, 0L))
        assertTrue(signals.tryReceive().isFailure)
        signals.send("answer")
        assertEquals("answer", awaitCallDescription(signals))
        signals.close()
        assertNull(awaitCallDescription(signals))
    }

    @Test fun multicastRequiresAnActualDirectUdpMdnsHostCandidate() {
        val candidate = "a=candidate:256 1 udp 2122260223 c94c02df-f498.local 60941 typ host generation 0"
        assertTrue(needsCallMulticast("v=0\r\n${candidate}\r\n", false))
        assertTrue(needsCallMulticast(candidate.replace("udp", "UDP"), false))
        val absoluteName = candidate.replace(".local", ".LOCAL.")
        assertTrue(needsCallMulticast(absoluteName, false))
        assertFalse(needsCallMulticast(absoluteName, true))
        assertFalse(needsCallMulticast(candidate.replace(".local", ".local.."), false))
        assertFalse(needsCallMulticast(candidate, true))
        for (invalid in listOf(
            candidate.replace("typ host", "typ relay"), candidate.replace("typ host", "typ srflx"),
            candidate.replace("udp", "tcp"), candidate.replace(".local", ".local.example"),
            candidate.replace("c94c02df-f498.local", "192.0.2.1"),
            candidate.replace("c94c02df-f498.local", "2001:db8::1"),
            candidate.replace("60941", "0"), candidate.replace("60941", "65536"),
            candidate.replace("a=candidate:", "a=other:"), "s=secret.local",
            "v=0\r\n" + "x".repeat(65_000) + "\r\n" + candidate,
        )) assertFalse(needsCallMulticast(invalid, false))
    }

    @Test fun relayMustConfirmCallAndAnswerCanOnlyConsumeItOnce() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val relay = CompletableDeferred<Boolean>()
            val calls = MessengerIncomingCalls(scope, { relay.await() })
            val invite = invite()
            calls.offer(invite)
            assertNull(calls.incoming.value)
            relay.complete(true)
            withTimeout(1000) { calls.incoming.first { it == invite } }
            assertNull(calls.take("other"))
            assertEquals(invite, calls.take(invite.callId))
            calls.offer(invite)
            assertNull(calls.take(invite.callId))
            assertNull(calls.incoming.value)
        } finally { scope.cancel() }
    }

    @Test fun endedExpiredAndRevokedCallsAreWithdrawn() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var ringing = false
            val calls = MessengerIncomingCalls(scope, { ringing })
            calls.offer(invite())
            assertNull(calls.incoming.value)

            ringing = true
            val ended = invite()
            calls.offer(ended)
            assertEquals(ended, calls.incoming.value)
            ringing = false
            withTimeout(4000) { calls.incoming.first { it == null } }
            calls.offer(ended)
            assertNull(calls.incoming.value)

            ringing = true
            val revoked = invite()
            calls.offer(revoked)
            calls.retainOnly(emptyList())
            assertNull(calls.incoming.value)

            val expiry = System.currentTimeMillis() + 700
            val expiring = invite().copy(expiresAt = expiry)
            calls.offer(expiring)
            assertEquals(expiring, calls.incoming.value)
            withTimeout(2000) { calls.incoming.first { it == null } }
            assertNull(calls.take(expiring.callId))
        } finally { scope.cancel() }
    }

    @Test fun redialCanArriveBeforeHangupButNeedsFreshRelayConfirmationAndANewAnswer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val old = invite()
            val skipped = invite().copy(expiresAt = old.expiresAt + 1)
            val latest = invite().copy(expiresAt = old.expiresAt + 2)
            val pending = CompletableDeferred<Boolean>()
            val redial = CompletableDeferred<Boolean>()
            val checked = mutableListOf<String>()
            val calls = MessengerIncomingCalls(scope, { call ->
                checked += call.callId
                if (call == old) pending.await() else redial.await()
            })
            calls.offer(old)
            calls.offer(skipped)
            calls.offer(latest)
            calls.offer(skipped)
            calls.offer(invite().copy(roomId = "!other:example.org", expiresAt = old.expiresAt + 3))
            assertEquals(listOf(old.callId), checked)
            pending.complete(false)
            assertNull(calls.incoming.value)
            assertNull(calls.take(latest.callId))
            redial.complete(true)
            withTimeout(1000) { calls.incoming.first { it == latest } }
            assertEquals(listOf(old.callId, latest.callId), checked)
            assertNull(calls.take(old.callId))
            assertNull(calls.take(skipped.callId))
            assertEquals(latest, calls.take(latest.callId))
            assertNull(calls.take(latest.callId))
            calls.offer(old)
            calls.offer(skipped)
            calls.offer(latest)
            assertNull(calls.incoming.value)
        } finally { scope.cancel() }
    }

    @Test fun expiredOrRevokedRedialsCannotSurviveAStalledRelayOrBackwardsClockChange() = runBlocking {
        for (mode in listOf("expiry", "reset", "revoked")) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val old = invite()
                val fresh = invite().copy(expiresAt = old.expiresAt + 1)
                var wall = old.expiresAt - 15_000L
                var elapsed = 5_000L
                val relay = CompletableDeferred<Boolean>()
                val checked = mutableListOf<String>()
                val calls = MessengerIncomingCalls(scope, { call ->
                    checked += call.callId
                    if (call == old) relay.await() else true
                }, now = { wall }, elapsed = { elapsed })
                calls.offer(old)
                calls.offer(fresh)
                when (mode) {
                    "expiry" -> { elapsed += 15_001L; wall -= 2_000L }
                    "reset" -> calls.reset()
                    "revoked" -> calls.retainOnly(emptyList())
                }
                relay.complete(false)
                assertEquals(listOf(old.callId), checked)
                assertNull(calls.incoming.value)
                assertNull(calls.take(fresh.callId))
            } finally { scope.cancel() }
        }
    }

    @Test fun acceptingOneCallDropsItsPendingRedialAndTrustLossWithdrawsTheCard() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val first = invite()
            val next = invite().copy(expiresAt = first.expiresAt + 100L)
            val peer = MessengerRoom(first.roomId, "Peer", first.caller, MessengerMembership.Joined, true, true)
            val checked = mutableListOf<String>()
            val calls = MessengerIncomingCalls(scope, { checked += it.callId; true })
            calls.offer(first)
            calls.offer(next)
            calls.retainOnly(listOf(peer))
            assertEquals(first, calls.take(first.callId))
            assertNull(calls.incoming.value)
            assertEquals(listOf(first.callId), checked)
            val revoked = invite()
            calls.offer(revoked)
            assertEquals(revoked, calls.incoming.value)
            calls.retainOnly(listOf(peer.copy(contactComparison = ContactComparison.Changed)))
            assertNull(calls.incoming.value)
            assertNull(calls.take(revoked.callId))
        } finally { scope.cancel() }
    }

    @Test fun aBackwardsWallClockCannotExtendAnAlreadyRingingInvitation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val first = invite()
            var wall = first.expiresAt - 30_000L
            var elapsed = 100L
            val calls = MessengerIncomingCalls(scope, { true }, { wall }, { elapsed })
            calls.offer(first)
            assertEquals(first, calls.incoming.value)
            wall -= 5_000L
            elapsed += 30_000L
            assertNull(calls.take(first.callId))
            assertNull(calls.incoming.value)
        } finally { scope.cancel() }
    }
}
