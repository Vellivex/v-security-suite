package com.vellivex.messenger

import kotlinx.coroutines.runBlocking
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

    @Test fun oneTransientLookupCanRecoverButCannotOutliveItsAuthority() = runBlocking<Unit> {
        var attempts = 0
        val route = readCallRoute {
            if (++attempts == 1) throw SocketException()
            "current route"
        }
        assertEquals("current route", route)
        assertEquals(2, attempts)

        attempts = 0
        val failed = runCatching { readCallRoute<String> { attempts++; throw SocketTimeoutException() } }
        assertTrue(failed.exceptionOrNull() is SocketTimeoutException)
        assertEquals(2, attempts)
        attempts = 0
        var allowed = true
        val stopped = runCatching {
            readCallRoute<String>(mayRetry = { allowed.also { allowed = false } }) { attempts++; throw EOFException() }
        }
        assertTrue(stopped.exceptionOrNull() is EOFException)
        assertEquals(1, attempts)
    }

    @Test fun noCallRouteRetryOnRefusalInvalidDataOrCancellation() = runBlocking<Unit> {
        for (error in listOf(401, 403, 404, 409, 429).map { MessengerCallRelay.RelayError(it) } +
            listOf(SSLHandshakeException("Untrusted issuer"), IOException("Invalid call response."),
                IllegalArgumentException(), kotlinx.coroutines.CancellationException())) {
            var attempts = 0
            val failure = runCatching { readCallRoute<String> { attempts++; throw error } }
            assertSame(error, failure.exceptionOrNull())
            assertEquals(1, attempts)
        }
        var attempts = 0
        assertNull(readCallRoute<JSONObject?> { attempts++; null })
        assertEquals(1, attempts)
    }

    @Test fun lostSendAcknowledgementReusesExactlyOneSignalAfterCheckingThePeer() = runBlocking<Unit> {
        for (error in listOf(EOFException(), SocketTimeoutException(), UnknownHostException(),
            SocketException(), MessengerCallRelay.RelayError(502), MessengerCallRelay.RelayError(503),
            MessengerCallRelay.RelayError(504))) {
            val events = mutableListOf<String>()
            val sealed = "same-synthetic-signal"
            sendSealedCallSignal(sealed, { true }, { events += "verified" }) { value ->
                assertSame(sealed, value)
                events += "sent"
                if (events.size == 1) throw error
            }
            assertEquals(listOf("sent", "verified", "sent"), events)
        }
    }

    @Test fun aDuplicateIsNeverSentAfterHangupExpiryRevocationOrASecondFailure() = runBlocking<Unit> {
        for (failure in listOf("ended", "expired", "revoked", "twice")) {
            var active = true
            var checks = 0
            var sends = 0
            val error = runCatching {
                sendSealedCallSignal("test", { active }, {
                    checks++
                    if (failure == "expired") active = false
                    check(failure != "revoked")
                }) {
                    sends++
                    if (failure == "ended") active = false
                    throw SocketTimeoutException()
                }
            }.exceptionOrNull()
            assertNotNull(error)
            assertEquals(if (failure == "ended") 0 else 1, checks)
            assertEquals(if (failure == "twice") 2 else 1, sends)
        }
    }

    @Test fun failedAuthenticationAndMalformedRepliesNeverRepeatASend() = runBlocking<Unit> {
        for (error in listOf(400, 401, 403, 404, 429, 500).map { MessengerCallRelay.RelayError(it) } +
            listOf(SSLHandshakeException("Untrusted issuer"), IOException("Invalid call response."))) {
            var sends = 0
            val result = runCatching {
                sendSealedCallSignal("test", { true }, { fail("Unexpected retry") }) { sends++; throw error }
            }
            assertSame(error, result.exceptionOrNull())
            assertEquals(1, sends)
        }
    }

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
        assertFalse(call.timedOut(start, true, change + 84_999L))
        assertEquals(1L, call.mediaTimeLeft(change + 84_999L))
        assertTrue(call.timedOut(start, true, change + 85_000L))
        assertEquals(0L, call.mediaTimeLeft(change + 999_999L))
    }

    @Test fun onlyAnEstablishedRestartOfferCanRearmSetupLocksAndNeverRenewTheDeadline() {
        val offer = JSONObject().put("type", "offer").put("restart", true)
        val duringSetup = CallRecoveryLease()
        assertNull(duringSetup.claim(offer, 1L))
        duringSetup.status("connected", 10L)
        assertNull(duringSetup.claim(offer, 11L))
        val call = CallRecoveryLease()
        call.status("connected", 100L)
        call.status("reconnecting", 5_000L)
        call.status("reconnecting", 8_000L)
        assertNull(call.claim(JSONObject().put("type", "answer").put("restart", true), 8_100L))
        assertNull(call.claim(JSONObject().put("type", "offer").put("restart", "true"), 8_200L))
        assertEquals(21_000L, call.claim(offer, 9_000L))
        call.status("connected", 10_000L)
        assertNull(call.claim(offer, 11_000L))
        val expired = CallRecoveryLease()
        expired.status("connected", 100L)
        expired.status("reconnecting", 200L)
        assertNull(expired.claim(offer, 25_200L))
        val otherSide = CallRecoveryLease()
        otherSide.status("connected", 100L)
        assertEquals(25_000L, otherSide.claim(offer, 45_000L))
    }

    @Test fun onlyAChangedOrReturnedDefaultNetworkTriggersRecovery() {
        val networks = CallNetworkChanges<Int>()
        assertFalse(networks.available(9))
        assertFalse(networks.available(9))
        assertFalse(networks.lost(8))
        assertTrue(networks.available(10))
        assertFalse(networks.lost(9))
        assertFalse(networks.available(10))
        assertTrue(networks.lost(10))
        assertFalse(networks.lost(10))
        assertTrue(networks.available(10))
        assertTrue(networks.lost(10))
        assertTrue(networks.available(12))
        assertFalse(networks.available(12))
    }

    @Test fun briefNetworkLossOnlyExtendsSafeReadsForAnEstablishedCall() {
        val call = MessengerCallContinuity()
        call.networkChanged(100L)
        assertEquals(400L, call.retryPollAfter(SocketException(), 150L))
        assertEquals(1_000L, call.retryPollAfter(SocketException(), 550L))
        assertNull(call.retryPollAfter(SocketException(), 1_550L))
        call.pollSucceeded()
        call.mediaChanged(true, 2_000L)
        call.networkChanged(3_000L)
        assertNull(call.retryPollAfter(SSLHandshakeException("Untrusted issuer"), 3_100L))
        for (status in listOf(400, 401, 403, 404, 429, 500)) {
            assertNull(call.retryPollAfter(MessengerCallRelay.RelayError(status), 3_100L))
        }
        assertEquals(750L, call.retryPollAfter(UnknownHostException(), 3_100L))
        assertEquals(1_500L, call.retryPollAfter(SocketTimeoutException(), 3_850L))
        assertEquals(2_500L, call.retryPollAfter(EOFException(), 5_350L))
        call.mediaChanged(false, 7_000L)
        call.networkChanged(13_000L)
        assertEquals(2_500L, call.retryPollAfter(MessengerCallRelay.RelayError(503), 18_000L))
        assertNull(call.retryPollAfter(SocketException(), 25_500L))
        assertNull(call.retryPollAfter(SocketException(), 28_000L))
        assertEquals(4_000L, call.mediaTimeLeft(28_000L))
        call.pollSucceeded()
        assertEquals(4_000L, call.mediaTimeLeft(28_000L))
        call.mediaChanged(true, 29_000L)
        assertNull(call.mediaTimeLeft(29_001L))
        assertEquals(750L, call.retryPollAfter(SocketException(), 31_000L))
        assertEquals(1_500L, call.retryPollAfter(SocketException(), 31_750L))
        assertNull(call.retryPollAfter(SocketException(), 33_250L))
    }

    @Test fun simultaneousMediaAndNetworkChangesHaveOneBoundedReadBudget() {
        val call = MessengerCallContinuity()
        call.mediaChanged(true, 1_000L)
        call.mediaChanged(false, 5_000L)
        repeat(11) { n ->
            call.networkChanged(5_000L + n)
            assertNotNull(call.retryPollAfter(EOFException(), 5_000L + n))
        }
        assertNull(call.retryPollAfter(EOFException(), 5_012L))
        assertTrue(call.timedOut(1_000L, true, 30_000L))
        assertNull(call.retryPollAfter(EOFException(), 30_000L))
    }

    @Test fun handoffAfterAnswerCanRetryTwoMoreReadsWithinTheOriginalSetupWindow() {
        val call = MessengerCallContinuity()
        call.accepted(100L)
        call.networkChanged(1_000L)
        assertEquals(400L, call.retryPollAfter(SocketException(), 1_000L))
        assertEquals(1_000L, call.retryPollAfter(SocketTimeoutException(), 1_400L))
        assertEquals(1_500L, call.retryPollAfter(UnknownHostException(), 2_400L))
        assertNull(call.retryPollAfter(MessengerCallRelay.RelayError(403), 3_900L))
        assertEquals(1_500L, call.retryPollAfter(EOFException(), 3_900L))
        assertNull(call.retryPollAfter(EOFException(), 5_400L))
        call.pollSucceeded()
        assertEquals(400L, call.retryPollAfter(SocketException(), 6_000L))
        assertEquals(1_000L, call.retryPollAfter(SocketException(), 6_400L))
        assertNull(call.retryPollAfter(SocketException(), 7_400L))
        call.networkChanged(38_600L)
        assertNull(call.retryPollAfter(SocketException(), 38_600L))
        assertEquals(1_500L, call.mediaTimeLeft(38_600L))
        assertTrue(call.timedOut(100L, true, 40_100L))
    }

    @Test fun waitingForSyncNeverExtendsSetupOrRecovery() {
        val call = MessengerCallContinuity()
        assertEquals(6_000L, call.syncWaitMs(1_000L))
        call.accepted(2_000L)
        assertEquals(6_000L, call.syncWaitMs(2_000L))
        assertEquals(100L, call.syncWaitMs(41_900L))
        call.mediaChanged(true, 41_950L)
        assertEquals(6_000L, call.syncWaitMs(60_000L))
        call.mediaChanged(false, 61_000L)
        assertEquals(24_000L, call.syncWaitMs(62_000L))
        assertEquals(1L, call.syncWaitMs(85_999L))
        assertEquals(0L, call.syncWaitMs(86_000L))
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

    @Test fun answeringStartsOneSetupDeadlineEvenWhenNoOfferOrMediaCallbackArrives() {
        val call = MessengerCallContinuity()
        val start = 1_000L
        val answer = 9_000L
        assertNull(call.mediaTimeLeft(answer - 1))
        call.accepted(answer)
        assertEquals(40_000L, call.mediaTimeLeft(answer))
        call.mediaChanged(false, answer + 5_000L)
        call.accepted(answer + 10_000L)
        call.networkChanged(answer + 15_000L)
        call.pollSucceeded()
        assertEquals(1L, call.mediaTimeLeft(answer + 39_999L))
        assertFalse(call.timedOut(start, true, answer + 39_999L))
        assertTrue(call.timedOut(start, true, answer + 40_000L))
        assertEquals(0L, call.mediaTimeLeft(answer + 100_000L))
        assertFalse(call.established)
    }

    @Test fun firstAudioCancelsSetupAndOnlyANewInterruptionStartsRecovery() {
        val call = MessengerCallContinuity()
        call.accepted(1_000L)
        call.mediaChanged(true, 40_999L)
        assertNull(call.mediaTimeLeft(41_000L))
        call.accepted(42_000L)
        assertFalse(call.timedOut(0L, true, 600_000L))
        call.mediaChanged(false, 601_000L)
        assertEquals(25_000L, call.mediaTimeLeft(601_000L))
        call.mediaChanged(false, 605_000L)
        assertEquals(1L, call.mediaTimeLeft(625_999L))
        assertTrue(call.timedOut(0L, true, 626_000L))
    }

    @Test fun connectionHelpHonoursRelayOnlyAndSeparatesAnAnswerFromWorkingAudio() {
        for (allowStun in listOf(false, true)) {
            val relay = directCallRouteHelp(relayOnly = true, allowStun = allowStun)
            assertTrue(relay.contains("Direct calling stayed off"))
            assertFalse(relay.contains("Help connect across networks"))
        }
        assertTrue(directCallRouteHelp(false, false).contains("non-guest Wi-Fi"))
        assertTrue(directCallRouteHelp(false, true).contains("both phones"))
        assertEquals("Answering…", DirectCallStage.AwaitingOffer.title)
        assertEquals("Connecting…", DirectCallStage.CheckingAudio.title)
        assertEquals("Connected", DirectCallStage.Connected.title)
        assertTrue(DirectCallStage.CheckingAudio.step > DirectCallStage.AwaitingOffer.step)
    }

    @Test fun routeHintsCannotDeclareSuccessOrOfferDirectRoutesForARelayOnlyCall() {
        assertNull(callRouteStage("connected", false))
        assertNull(callRouteStage("other", true))
        assertEquals(DirectCallStage.CheckingPair, callRouteStage("pairing", true))
        assertEquals(DirectCallStage.CheckingPair, callRouteStage("local", true))
        assertEquals(DirectCallStage.CheckingLocal, callRouteStage("local", false))
        assertEquals(DirectCallStage.CheckingAudio, callRouteStage("audio", false))
        assertNull(callRouteStage("relay", false))
        assertNull(callRouteStage("mixed", false))
        assertNull(callRouteStage("secure", false))
        assertEquals(DirectCallStage.CheckingMixedRelay, callRouteStage("mixed", true))
        assertEquals(DirectCallStage.CheckingSecureRelay, callRouteStage("secure", true))
        for (stage in listOf(DirectCallStage.CheckingMixedRelay, DirectCallStage.CheckingSecureRelay))
            assertTrue(directCallRouteHelp(true, false, stage).contains("Direct calling stayed off"))
        assertNull(callRouteStage("busy", false))
        assertEquals(DirectCallStage.RelayBusy, callRouteStage("busy", true))
        assertTrue(directCallRouteHelp(true, false, DirectCallStage.RelayBusy).contains("busy"))
        assertEquals(DirectCallStage.CheckingRelay, callRouteStage("relay", true))
        assertEquals(DirectCallStage.CheckingReceiver, callRouteStage("stats", true))
        assertTrue(directCallRouteHelp(true, false, DirectCallStage.CheckingRelay).contains("Direct calling stayed off"))
        assertTrue(directCallRouteHelp(true, false, DirectCallStage.CheckingReceiver).contains("WebView"))
        assertTrue(directCallRouteHelp(true, false, DirectCallStage.CheckingLocal).contains("Direct calling stayed off"))
        assertTrue(directCallRouteHelp(false, false, DirectCallStage.CheckingLocal).contains("non-guest Wi-Fi"))
        assertTrue(directCallRouteHelp(false, true, DirectCallStage.CheckingAudio).contains("microphone access"))
        assertFalse(directCallRouteHelp(true, false, DirectCallStage.CheckingAudio).contains("Help connect"))
    }

    @Test fun pausedPlaybackDoesNotDeclareSuccessOrHideNetworkFailures() {
        for (stage in DirectCallStage.entries) {
            val displayed = directCallDisplayStage(stage, false, stage == DirectCallStage.Connected, true)
            assertEquals(if (stage == DirectCallStage.Connected) DirectCallStage.PlaybackPaused else stage, displayed)
            assertEquals(stage, directCallDisplayStage(stage, false, true, false))
        }
        assertEquals(DirectCallStage.ServiceInterrupted,
            directCallDisplayStage(DirectCallStage.Connected, true, true, true))
        assertEquals(DirectCallStage.RetryingSetup,
            directCallDisplayStage(DirectCallStage.CheckingAudio, true, false, true))
        assertEquals(DirectCallStage.Reconnecting,
            directCallDisplayStage(DirectCallStage.Reconnecting, true, true, true))
        assertNull(callRouteStage("paused", true))
    }

    @Test fun audioDirectionsStayAdvisoryAndNeverSuggestDisablingPrivateCalling() {
        for ((hint, expected) in mapOf(
            "mic" to DirectCallStage.CheckingMicrophone,
            "nosend" to DirectCallStage.CheckingSender,
            "sent" to DirectCallStage.WaitingForPeerAudio,
            "arrived" to DirectCallStage.WaitingForPlayback,
        )) {
            assertTrue(hint.length <= 7)
            assertEquals(expected, callRouteStage(hint, true))
            assertEquals(expected, callRouteStage(hint, false))
            assertEquals("Connecting…", expected.title)
            val help = directCallRouteHelp(true, false, expected)
            assertFalse(help.contains("Help connect"))
            assertTrue(help.contains(when (hint) {
                "sent" -> "other phone"
                "arrived" -> "WebView"
                else -> "mic"
            }))
        }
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

    @Test fun callRequiresDistinctDirectionalMediaKeysAndRejectsOlderInvitations() {
        val invite = newMessengerCallInvite(room, caller, callee, true)
        val outgoing = invite.mediaKeys(true)
        val incoming = invite.mediaKeys(false)
        assertTrue(outgoing.getString(0) == incoming.getString(1) && outgoing.getString(1) == incoming.getString(0))
        assertEquals(3, setOf(invite.secret, invite.callerMedia, invite.calleeMedia).size)
        assertFalse(invite.toString().contains(invite.callerMedia))
        assertFalse(invite.copy(calleeMedia = invite.callerMedia).isCurrent(room, caller, callee))
        assertFalse(invite.copy(callerMedia = invite.secret).isCurrent(room, caller, callee))
        val body = JSONObject(invite.toCallContent())
        assertEquals(invite.expiresAt, callMediaExpiry(body, System.currentTimeMillis()))
        assertThrows(IllegalArgumentException::class.java) { callMediaExpiry(body, invite.expiresAt) }
        val envelope = body.getJSONObject(CALL_INVITE_KEY)
        envelope.put("v", 1)
        assertNull(parseMessengerCallInvite(body))
        envelope.put("v", 2).remove("media")
        assertNull(parseMessengerCallInvite(body))
    }

    @Test fun priorCallLabelsOnlyExistForTheOriginalTrustedEventAndCarryNoKeys() {
        val invite = newMessengerCallInvite(room, caller, callee, true)
        val conversation = MessengerRoom(room, "Example", caller, MessengerMembership.Joined, true, true)
        val history = MessengerCallHistory()
        val at = invite.expiresAt - 60_000L
        val id = "$" + "event"
        history.record(conversation, callee, id, caller, at, false, JSONObject(invite.toCallContent()))
        fun earlier(current: MessengerRoom = conversation, account: String = callee,
            event: String = id, now: Long = invite.expiresAt) =
            history.prior(current, account, event, caller, at, false, MessengerDelivery.Received, now)
        assertNull(earlier(now = invite.expiresAt - 1))
        val record = requireNotNull(earlier())
        assertTrue(record.callRecord && record.automaticProtected)
        assertNull(record.callInvite)
        assertNull(record.groupCallEvent)
        assertEquals("Incoming video call", record.text)
        assertTrue(listOf(invite.callId, invite.secret, invite.callerMedia, invite.calleeMedia).none { it in record.toString() })
        assertNull(earlier(event = "$" + "other"))
        assertNull(earlier(account = "@other:example.org"))
        assertNull(earlier(conversation.copy(id = "!other:example.org")))
        assertNull(earlier(conversation.copy(contactKeyChanged = true)))
        assertNull(earlier(conversation.copy(peerVerified = false)))
        history.clear()
        assertNull(earlier())
    }

    @Test fun groupSenderKeyIsRequiredAndNeverAppearsInThePublicSeat() {
        val members = listOf(caller, callee, "@carol:example.org").mapIndexed { i, user ->
            MessengerGroupMember(user, MessengerMembership.Joined, true, "$" + i)
        }
        val group = MessengerRoom("!group:example.org", "Group", null, MessengerMembership.Joined,
            encrypted = true, peerVerified = true, isGroup = true, members = members, canReadHistory = true)
        val binding = MessengerGroupCallBinding(group.id, "active", members.map {
            MessengerGroupCallMember(it.userId, requireNotNull(it.membershipEvent))
        })
        val call = MessengerGroupCall.new(MessengerGroupCall.newId(), binding, caller, true)
        val public = groupBase64.encodeToString(ByteArray(65).apply { this[0] = 4 })
        val event = MessengerGroupCallEvent(call, caller, "A", public)
        val key = requireNotNull(event.mediaKey)
        assertFalse(event.toString().contains(key))
        assertFalse(event.verifiedEnvelope().toString().contains(key))
        val content = JSONObject(event.toGroupCallContent())
        val invitation = JSONObject(MessengerGroupCallEvent(call, caller).toGroupCallContent())
        assertEquals(call.expiresAt, callMediaExpiry(invitation, System.currentTimeMillis()))
        assertEquals(call.expiresAt, callMediaExpiry(content, System.currentTimeMillis()))
        assertThrows(IllegalArgumentException::class.java) { callMediaExpiry(content, call.expiresAt) }
        val history = MessengerCallHistory()
        val at = call.expiresAt - 60_000L
        val first = "$" + "invite"
        val second = "$" + "accept"
        history.record(group, caller, first, caller, at, true, invitation)
        history.record(group, caller, second, caller, at, true, content)
        fun prior(id: String, room: MessengerRoom = group) =
            history.prior(room, caller, id, caller, at, true, MessengerDelivery.Sent, call.expiresAt)
        assertEquals("Outgoing group video call", requireNotNull(prior(first)).text)
        assertNull(prior(second))
        assertNull(prior(first, group.copy(members = members.drop(1))))
        assertNull(prior(first, group.copy(members = members.dropLast(1) + members.last().copy(membershipEvent = "$" + "new"))))
        assertEquals(event, parseMessengerGroupCallEvent(content, group, caller))
        content.getJSONObject(GROUP_CALL_FIELD).remove("media")
        assertNull(parseMessengerGroupCallEvent(content, group, caller))
        content.getJSONObject(GROUP_CALL_FIELD).put("media", "bad")
        assertNull(parseMessengerGroupCallEvent(content, group, caller))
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
