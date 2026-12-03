package com.vellivex.messenger

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class MessengerIncomingCallsTest {
    private fun invite() = newMessengerCallInvite("!chat:example.org", "@a:example.org", "@b:example.org", true)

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
}
