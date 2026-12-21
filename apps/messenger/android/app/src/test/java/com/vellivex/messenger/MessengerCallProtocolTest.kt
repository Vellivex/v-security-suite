package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class MessengerCallProtocolTest {
    private val room = "!dm:example.org"
    private val caller = "@alice:example.org"
    private val callee = "@bob:example.org"

    @Test fun delayedAcceptCannotReviveAnInvitationAfterSleepOrClockCorrections() {
        val window = MessengerAnswerWindow(expiresAt = 35_000L, wallNow = 30_000L, elapsedStart = 800L)
        assertEquals(5_000L, window.duration)
        assertTrue(window.isOpen(wallNow = 34_999L, elapsedNow = 5_799L))
        assertFalse(window.isOpen(wallNow = 35_000L, elapsedNow = 3_000L))
        assertFalse(window.isOpen(wallNow = 12_000L, elapsedNow = 5_800L))
        assertFalse(window.isOpen(wallNow = 12_000L, elapsedNow = 190_000L))
        val stale = MessengerAnswerWindow(expiresAt = 30_000L, wallNow = 30_000L, elapsedStart = 0L)
        assertFalse(stale.isOpen(wallNow = 25_000L, elapsedNow = 1L))
    }

    @Test fun lateNetworkChangesUseTheInterruptionTimeNotTheOriginalCallTime() {
        val call = MessengerCallContinuity()
        val start = 1_000L
        val change = start + 12 * 60_000L
        call.mediaChanged(true, start + 7_000L)
        call.mediaChanged(false, change)
        assertFalse(call.timedOut(start, true, change))
        assertFalse(call.timedOut(start, true, change + 9_999L))
        call.mediaChanged(true, change + 9_999L)
        assertFalse(call.timedOut(start, true, change + 55_000L))
        call.mediaChanged(false, change + 60_000L)
        call.mediaChanged(false, change + 69_000L)
        assertFalse(call.timedOut(start, true, change + 69_999L))
        assertTrue(call.timedOut(start, true, change + 70_000L))
    }

    @Test fun unestablishedMediaKeepsItsOriginalSetupLimit() {
        val call = MessengerCallContinuity()
        val start = 15_000L
        val deadline = start + CALL_INVITE_LIFETIME + 40_000L
        call.mediaChanged(false, deadline - 1)
        assertFalse(call.timedOut(start, true, deadline - 1))
        assertTrue(call.timedOut(start, true, deadline))
        assertFalse(call.established)
    }

    @Test fun aTransientSetupReadCanRecoverWithoutExtendingTheInvitation() {
        val call = MessengerCallContinuity()
        val window = MessengerAnswerWindow(1_400L, 100L, 0L)
        assertNull(call.retryPollAfter(MessengerCallRelay.RelayError(401)))
        assertNull(call.retryPollAfter(MessengerCallRelay.RelayError(403)))
        assertNull(call.retryPollAfter(SSLHandshakeException("Untrusted issuer")))
        assertNull(call.retryPollAfter(IOException("Invalid call response.")))
        assertEquals(400L, call.retryPollAfter(SocketException()))
        assertEquals(1_000L, call.retryPollAfter(MessengerCallRelay.RelayError(504)))
        assertNull(call.retryPollAfter(SocketTimeoutException()))
        assertFalse(window.isOpen(1_200L, 1_400L))
        assertFalse(call.established)
        call.pollSucceeded()
        assertEquals(400L, call.retryPollAfter(UnknownHostException()))
        assertEquals(1_000L, call.retryPollAfter(EOFException()))
        assertNull(call.retryPollAfter(SocketException()))
    }

    @Test fun establishedCallNetworkRetriesRemainBounded() {
        val call = MessengerCallContinuity()
        call.mediaChanged(true, 2_000L)
        assertEquals(750L, call.retryPollAfter(SocketTimeoutException()))
        call.mediaChanged(false, 3_000L)
        assertEquals(1_500L, call.retryPollAfter(UnknownHostException()))
        call.mediaChanged(true, 4_000L)
        assertNull(call.retryPollAfter(EOFException()))
        call.pollSucceeded()
        assertEquals(750L, call.retryPollAfter(EOFException()))
        assertEquals(1_500L, call.retryPollAfter(SocketException()))
        assertNull(call.retryPollAfter(SocketException()))
    }

    @Test fun failedIdentityAccessAndProtocolChecksNeverGrantNetworkRetries() {
        val call = MessengerCallContinuity()
        call.mediaChanged(true, 100L)
        for (status in listOf(401, 403, 404, 429, 500)) {
            assertNull(call.retryPollAfter(MessengerCallRelay.RelayError(status)))
        }
        assertNull(call.retryPollAfter(SSLHandshakeException("Untrusted issuer")))
        assertNull(call.retryPollAfter(IOException("Invalid call response.")))
        assertEquals(750L, call.retryPollAfter(SocketException()))
    }

    @Test fun invitationIsBoundToOneRoomPairAndShortLifetime() {
        val invite = newMessengerCallInvite(room, caller, callee, true)
        assertEquals(invite, parseMessengerCallInvite(JSONObject(invite.toCallContent())))
        assertTrue(invite.isCurrent(room, caller, callee))
        assertFalse(invite.isCurrent(room, callee, caller))
        assertFalse(invite.isCurrent("!other:example.org", caller, callee))
        assertFalse(invite.isCurrent(room, caller, callee, invite.expiresAt))
        assertFalse(invite.copy(secret="bad").isCurrent(room, caller, callee))
        assertFalse(invite.copy(callId="abc").isCurrent(room, caller, callee))
        assertFalse(invite.toString().contains(invite.secret))
    }

    @Test fun eachDirectionHasAuthenticatedOrderAndIdentity() {
        val invite = newMessengerCallInvite(room, caller, callee, false)
        val outgoing = MessengerCallCipher(invite, caller)
        val incoming = MessengerCallCipher(invite, callee)
        try {
            val accept = incoming.seal("""{"type":"accept"}""")
            assertThrows(Exception::class.java) { incoming.open(accept) }
            assertEquals("""{"type":"accept"}""", outgoing.open(accept))
            assertThrows(Exception::class.java) { outgoing.open(accept) }
            val offer = outgoing.seal("secret SDP fingerprint")
            assertFalse(offer.contains("secret"))
            for (wrong in listOf(invite.copy(roomId = "!other:example.org"), invite.copy(video = true),
                    invite.copy(caller = "@mallory:example.org"),
                    newMessengerCallInvite(room,caller,callee,false))) {
                val foreign = MessengerCallCipher(wrong, callee)
                try { assertThrows(Exception::class.java) { foreign.open(offer) } } finally { foreign.close() }
            }
            val corrupted = offer.replaceRange(20,21,if (offer[20]=='a') "b" else "a")
            assertThrows(Exception::class.java) { incoming.open(corrupted) }
            assertEquals("secret SDP fingerprint", incoming.open(offer))
        } finally {
            outgoing.close()
            incoming.close()
        }
    }
}
