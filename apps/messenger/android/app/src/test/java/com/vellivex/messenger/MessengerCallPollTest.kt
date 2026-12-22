package com.vellivex.messenger

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class MessengerCallPollTest {
    @Test fun lateDescriptionAndRestartLeaveInOrderDuringOneStalledRead() = runBlocking<Unit> {
        val outgoing = Channel<String>(4)
        val read = CompletableDeferred<Int>()
        val sent = CompletableDeferred<Unit>()
        val actions = mutableListOf<String>()
        var polls = 0
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            pollWithCallDescriptions(outgoing, poll = { polls++; read.await() },
                verify = { actions += "check $it" }, send = {
                    actions += "send $it"
                    if (it == "restart") sent.complete(Unit)
                })
        }
        outgoing.send("offer")
        outgoing.send("restart")
        withTimeout(2_000L) { sent.await() }
        assertFalse(result.isCompleted)
        assertEquals(1, polls)
        assertEquals(listOf("check offer", "send offer", "check restart", "send restart"), actions)
        read.complete(3)
        val response = withTimeout(2_000L) { result.await() }
        assertEquals(3, response.read.getOrThrow())
        assertNull(response.queued)
        assertTrue(outgoing.tryReceive().isFailure)
        assertEquals(1, polls)
    }

    @Test fun completedReadHasPriorityAndLeavesQueuedDescriptionForTheCaller() = runBlocking<Unit> {
        val outgoing = Channel<String>(4)
        outgoing.send("answer")
        val result = pollWithCallDescriptions(outgoing, poll = { "ended" },
            verify = { fail("Unexpected check") }, send = { fail("Sent after end") })
        assertEquals("ended", result.read.getOrThrow())
        assertNull(result.queued)
        assertEquals("answer", outgoing.tryReceive().getOrNull())
    }

    @Test fun readFinishingDuringVerificationDefersOriginalWithoutResealingOrReordering() = runBlocking<Unit> {
        val outgoing = Channel<String>(4)
        val read = CompletableDeferred<Unit>()
        outgoing.send("first")
        outgoing.send("second")
        val result = withTimeout(2_000L) {
            pollWithCallDescriptions(outgoing, poll = { read.await(); "next" },
                verify = { read.complete(Unit); yield() }, send = { fail("Result must be inspected first") })
        }
        assertEquals("next", result.read.getOrThrow())
        assertEquals("first", result.queued)
        assertEquals("second", outgoing.tryReceive().getOrNull())
    }

    @Test fun cancellationDuringTrustCheckCancelsPollingAndNoDescriptionIsSent() = runBlocking<Unit> {
        val outgoing = Channel<String>(4)
        val checking = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        var sends = 0
        val operation = async(start = CoroutineStart.UNDISPATCHED) {
            pollWithCallDescriptions<Unit>(outgoing, poll = {
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }, verify = { checking.complete(Unit); awaitCancellation() }, send = { sends++ })
        }
        outgoing.send("restart")
        withTimeout(2_000L) { checking.await() }
        operation.cancelAndJoin()
        assertTrue(stopped.isCompleted)
        assertEquals(0, sends)
    }

    @Test fun writeFailureDoesNotSpendThePollRetryBudget() = runBlocking<Unit> {
        val outgoing = Channel<String>(4)
        outgoing.send("answer")
        var sends = 0
        val failure = runCatching {
            pollWithCallDescriptions<Unit>(outgoing, poll = { awaitCancellation() },
                verify = {}, send = { sends++; throw IOException("write") })
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("write", failure?.message)
        assertEquals(1, sends)
        val read = pollWithCallDescriptions<Unit>(outgoing, poll = { throw SocketTimeoutException() },
            verify = {}, send = { fail("Unexpected send") })
        assertTrue(read.read.exceptionOrNull() is SocketTimeoutException)
    }

    @Test fun handoffDuringAStalledPollKeepsTheOriginalReconnectDeadline() = runBlocking<Unit> {
        val outgoing = Channel<String>(4)
        val continuity = MessengerCallContinuity()
        continuity.accepted(0)
        continuity.mediaChanged(true, 500)
        continuity.networkChanged(1_000)
        continuity.mediaChanged(false, 1_000)
        val read = CompletableDeferred<Unit>()
        var sent = 0
        outgoing.send("restart")
        val result = withTimeout(2_000L) {
            pollWithCallDescriptions<Unit>(outgoing,
                poll = { read.await(); throw SocketTimeoutException() },
                verify = { assertEquals(1_000L, continuity.mediaTimeLeft(25_000)) },
                send = {
                    sendSealedCallSignal("sealed", active = { continuity.mediaTimeLeft(25_000) != 0L },
                        verify = { fail("Unexpected resend") }, send = { sent++ })
                    read.complete(Unit)
                })
        }
        assertEquals(1, sent)
        val failure = result.read.exceptionOrNull() as IOException
        assertNull(continuity.retryPollAfter(failure, 26_000L))
        assertTrue(continuity.timedOut(0, true, 26_000L))
    }
}
