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
    fun inboxPinOrderAndArchiveWorkForBothGroupsAndDirectRooms() {
        val second = verifiedRoom.copy(id = "!second:test")
        val group = verifiedRoom.copy(id = "!group:test", isGroup = true)
        val rooms = listOf(verifiedRoom, group, second)
        val folders = MessengerInboxFolders().move(second.id, InboxDestination.Pinned)
            .move(group.id, InboxDestination.Archived)
        assertEquals(listOf(second, verifiedRoom), folders.roomsFor(rooms, InboxFilter.All))
        assertTrue(folders.roomsFor(rooms, InboxFilter.Groups).isEmpty())
        assertEquals(listOf(group), folders.roomsFor(rooms, InboxFilter.Archived))
        val restored = folders.move(group.id, InboxDestination.Inbox)
        assertEquals(listOf(group), restored.roomsFor(rooms, InboxFilter.Groups))
        assertEquals(emptySet<String>(), restored.move(second.id, InboxDestination.Archived).pinned)
        assertEquals(rooms, restored.move(second.id, InboxDestination.Inbox).roomsFor(rooms, InboxFilter.All))
    }

    @Test
    fun onlyDeliveredOwnTextInTheEditWindowCanBeRevised() {
        val now = 1_000_000L
        val own = MessengerMessage("\$event", "@me:test", "original", now, true, MessengerDelivery.Sent, editableText = true)
        assertTrue(own.canEditText(now))
        assertTrue(own.canEditText(now + 15 * 60_000))
        assertFalse(own.canEditText(now + 15 * 60_000 + 1))
        assertFalse(own.copy(own = false).canDeleteOwn())
        assertFalse(own.copy(id = "transaction").canDeleteOwn())
        assertFalse(own.copy(delivery = MessengerDelivery.Queued).canDeleteOwn())
        assertFalse(own.copy(editableText = false).canEditText(now))
        assertTrue(own.copy(editableText = false).canDeleteOwn())
    }

    @Test
    fun localSearchMatchesTextAndAttachmentNames() {
        val file = MessengerAttachment(MessengerAttachmentKind.File, "Invoice.pdf", "application/pdf", 128)
        val msg = MessengerMessage("\$event", "@me:test", "January summary", 1L, true, MessengerDelivery.Sent, file)
        assertTrue(matchesChatSearch(msg, "JANUARY"))
        assertTrue(matchesChatSearch(msg, " invoice "))
        assertFalse(matchesChatSearch(msg, "February"))
    }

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
