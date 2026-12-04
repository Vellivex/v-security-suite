package com.vellivex.messenger

import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.matrix.rustcomponents.sdk.ShieldState
import uniffi.matrix_sdk_ui.TimelineEventShieldStateCode

class MessengerStateTest {
    private val verifiedRoom = MessengerRoom(
        id = "!direct:example.test",
        title = "Local test peer",
        peerId = "@peer:example.test",
        membership = MessengerMembership.Joined,
        encrypted = true,
        peerVerified = true,
    )

    @Test
    fun groupSendButtonWaitsForConnectionAndAnotherJoinedMember() {
        val me = MessengerGroupMember("@me:example.test", MessengerMembership.Joined, true)
        val guest = MessengerGroupMember("@guest:example.test", MessengerMembership.Invited, true)
        val group = verifiedRoom.copy(isGroup = true, peerId = null, members = listOf(me, guest))
        val state = MessengerState(userId = me.userId, connection = MessengerConnection.Synced,
            recovery = MessengerRecovery.Ready, selectedRoomId = group.id, rooms = listOf(group))
        assertFalse(state.canSend)
        val joined = state.copy(rooms = listOf(group.copy(members = listOf(me, guest.copy(membership = MessengerMembership.Joined)))))
        assertTrue(joined.canSend)
        assertFalse(joined.copy(connection = MessengerConnection.Offline).canSend)
        assertFalse(joined.copy(rooms = joined.rooms.map { it.copy(peerVerified = false) }).canSend)
    }

    @Test
    fun groupNameKeepsOrdinaryUnicodeAndRejectsHiddenDirectionChanges() {
        assertEquals("Family 🎂", normalizedGroupName("  Family 🎂  "))
        assertNull(normalizedGroupName(""))
        assertNull(normalizedGroupName("a".repeat(GROUP_MAX_NAME_LENGTH + 1)))
        assertNull(normalizedGroupName("Family\u202e123"))
        assertNull(normalizedGroupName("Family\nroom"))
    }

    @Test
    fun groupCreatorOccupiesOneOfOneHundredPlaces() {
        val own = "@owner:example.test"
        val contacts = (1..100).map { "@member$it:example.test" }
        assertTrue(validGroupInvitees(own, contacts.take(98)))
        assertTrue(validGroupInvitees(own, contacts.take(99)))
        assertFalse(validGroupInvitees(own, contacts))
        assertFalse(validGroupInvitees(own, contacts.take(98) + contacts.first()))
        assertFalse(validGroupInvitees(own, contacts.take(98) + own))
        assertFalse(validGroupInvitees(null, contacts.take(2)))
    }

    @Test
    fun completeGroupRosterCountsJoinedAndInvitedAcrossMembershipPages() {
        val own = "@owner:example.test"
        val owner = MessengerGroupMember(own, MessengerMembership.Joined, true)
        val joined = (1..63).map { MessengerGroupMember("@member$it:example.test", MessengerMembership.Joined, true) }
        val invited = (64..100).map { MessengerGroupMember("@member$it:example.test", MessengerMembership.Invited, true) }
        val pageOne = listOf(owner) + joined
        val full = pageOne + invited.take(36)
        assertTrue((pageOne + invited.take(35)).isCompleteGroupRoster(own, 99uL, 64uL, 35uL))
        assertTrue(full.isCompleteGroupRoster(own, 100uL, 64uL, 36uL))
        assertFalse((pageOne + invited).isCompleteGroupRoster(own, 101uL, 64uL, 37uL))
        assertFalse(full.dropLast(1).isCompleteGroupRoster(own, 100uL, 64uL, 36uL))
        assertFalse((full.dropLast(1) + invited.first()).isCompleteGroupRoster(own, 100uL, 64uL, 36uL))
        assertFalse(full.isCompleteGroupRoster(own, 100uL, 63uL, 37uL))
    }

    @Test
    fun savedSessionTakesPriorityOverAStaleEmailChallenge() {
        val pending = MessengerState(pendingSignInEmail = "fixture@example.test")
        assertTrue(pending.codeRequested)
        val saved = pending.withSavedSessionPresence(true)
        assertTrue(saved.needsSessionRestore)
        assertFalse(saved.canStartSignIn)
        assertFalse(saved.codeRequested)
        assertNull(saved.pendingSignInEmail)
        assertFalse(saved.copy(userId = "@fixture:example.test").needsSessionRestore)
        assertFalse(saved.copy(userId = "@fixture:example.test").canStartSignIn)
    }

    @Test
    fun firstRestoreErrorSurvivesSnackbarDismissalAndAnotherFailedRetry() {
        val first = "Could not finish encryption setup. Your session is saved. Reconnect and restore it."
        val failed = MessengerState(hasSavedSession = true).withOperationError(first)
        val retrying = failed.copy(error = null, busy = true).withSavedSessionPresence(true)
        assertEquals(first, retrying.savedSessionError)
        val retried = retrying.withOperationError("Could not restore the saved session.").copy(busy = false)
        assertEquals(first, retried.savedSessionError)
        assertTrue(retried.needsSessionRestore)
        assertFalse(retried.codeRequested)
    }

    @Test
    fun savedSessionRemovedOrAbsentReturnsToFreshSignInWithoutAnOldRestoreError() {
        val stale = MessengerState(hasSavedSession = true, savedSessionError = "Previous restore failure")
        val absent = stale.withSavedSessionPresence(false)
        assertFalse(absent.needsSessionRestore)
        assertTrue(absent.canStartSignIn)
        assertNull(absent.savedSessionError)
        val ordinaryFailure = absent.withOperationError("That code could not be verified.")
        assertNull(ordinaryFailure.savedSessionError)
    }

    @Test
    fun canSendRequiresSelectedJoinedEncryptedRoomWithVerifiedPeer() {
        val validState = MessengerState(
            recovery = MessengerRecovery.Ready,
            rooms = listOf(verifiedRoom),
            selectedRoomId = verifiedRoom.id,
        )

        assertTrue(validState.canSend)
        assertFalse(validState.copy(recovery = MessengerRecovery.KeyRequired).canSend)
        assertFalse(validState.copy(selectedRoomId = null).canSend)
        assertFalse(validState.copy(selectedRoomId = "!missing:example.test").canSend)
        assertFalse(validState.copy(rooms = listOf(verifiedRoom.copy(encrypted = false))).canSend)
        assertFalse(validState.copy(rooms = listOf(verifiedRoom.copy(peerVerified = false))).canSend)
        assertFalse(
            validState.copy(
                rooms = listOf(verifiedRoom.copy(membership = MessengerMembership.Invited)),
            ).canSend,
        )
    }

    @Test
    fun strictRenderingRejectsRemoteCleartextAndUntrustedEvents() {
        assertFalse(canRenderStrictTimelineText(true, ShieldState.Red(TimelineEventShieldStateCode.SENT_IN_CLEAR)))
        assertFalse(canRenderStrictTimelineText(true, ShieldState.Red(TimelineEventShieldStateCode.VERIFICATION_VIOLATION)))
        assertFalse(canRenderStrictTimelineText(true, ShieldState.Grey(TimelineEventShieldStateCode.UNKNOWN_DEVICE)))
        assertFalse(canRenderStrictTimelineText(true, null))
        assertTrue(canRenderStrictTimelineText(true, ShieldState.None))
        assertTrue(canRenderStrictTimelineText(false, null))
    }

    @Test
    fun serviceCapacityRequiresATypedMarkerAndNeverDisplaysRemoteText() {
        val body = JSONObject().put("error", "Untrusted remote text").put("vellivex_capacity_exhausted", true)
        assertEquals("Vellivex Messenger has reached its sign-in capacity. Try again later.", messengerRateLimitMessage(body, "60"))

        body.put("vellivex_capacity_exhausted", "true")
        assertEquals("Too many attempts. Try again in 1 minute.", messengerRateLimitMessage(body, "60"))
    }

    @Test
    fun rateLimitUsesNumericDelayOrHttpDateWithoutOverflow() {
        val body = JSONObject().put("retry_after_ms", 2_678_400_000L)
        val now = Instant.parse("2026-11-17T12:00:00Z")
        assertEquals("Too many attempts. Try again in 31 days.", messengerRateLimitMessage(body, "60"))
        assertEquals("Too many attempts. Try again in 2 minutes.", messengerRateLimitMessage(null, "Tue, 17 Nov 2026 12:02:00 GMT", now))

        body.put("retry_after_ms", Long.MAX_VALUE)
        assertEquals("Too many attempts. Wait before trying again.", messengerRateLimitMessage(body, "not a delay", now))
    }

    @Test
    fun onlyTypedHardLogoutConfirmsAnAlreadyEndedSession() {
        val body = JSONObject().put("errcode", "M_UNKNOWN_TOKEN")
        assertTrue(isHardMatrixLogout(401, body))
        assertTrue(isHardMatrixLogout(401, body.put("soft_logout", false)))
        assertFalse(isHardMatrixLogout(401, body.put("soft_logout", true)))
        assertFalse(isHardMatrixLogout(401, body.put("soft_logout", "false")))
        assertFalse(isHardMatrixLogout(401, body.put("soft_logout", JSONObject.NULL)))
        assertFalse(isHardMatrixLogout(403, body.put("soft_logout", false)))
        assertFalse(isHardMatrixLogout(401, body.put("errcode", "M_FORBIDDEN")))
        assertFalse(isHardMatrixLogout(401, null))
    }
}
