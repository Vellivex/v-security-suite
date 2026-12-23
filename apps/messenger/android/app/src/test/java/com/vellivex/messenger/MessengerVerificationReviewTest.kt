package com.vellivex.messenger

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class MessengerVerificationReviewTest {
    private val owner = "@owner:example.test"
    private val peer = "@peer:example.test"
    private fun key(seed: Int) = Base64.getEncoder().withoutPadding()
        .encodeToString(ByteArray(32) { (it + seed).toByte() })
    private val code = MessengerContactCode.from(owner, key(1), peer, key(2))
    private val room = MessengerRoom("!dm:example.test", "Example", peer, MessengerMembership.Joined,
        encrypted = true, peerVerified = false, contactKeyRevision = ContactKeyRevision(key(2)))
    private val challenge = MessengerVerification(peer, MessengerVerificationStage.Compare,
        numbers = listOf(1000, 4123, 9191))
    private val symbols = challenge.copy(numbers = emptyList(), symbols = List(7) { "🐶" })

    private fun start() = checkNotNull(MessengerVerificationReview.start(owner, peer, room, code))

    @Test fun aFailureAfterLocalApprovalStillBelongsToTheDisplayedChallenge() {
        val review = start()
        assertFalse(review.challengeShown)
        assertEquals(ChallengeUpdate.Reject, review.observe(challenge.copy(userId = owner)))
        assertFalse(review.challengeShown)
        assertEquals(ChallengeUpdate.Display, review.observe(challenge))
        assertTrue(review.challengeShown)
        assertTrue(review.approve(challenge, challenge))
        assertTrue(review.challengeShown)
        assertEquals(ChallengeUpdate.Repeat, review.observe(challenge.copy()))
        assertTrue(review.challengeShown)
        assertFalse(start().challengeShown)
    }

    @Test fun callbackMustBelongToTheDisplayedRequestAndCanOnlyBeUsedOnce() {
        val review = start()
        assertEquals(ChallengeUpdate.Display, review.observe(challenge))
        assertFalse(review.approve(challenge.copy(), challenge))
        assertFalse(review.approve(challenge, challenge.copy()))
        assertFalse(review.approve(null, null))
        assertEquals(ChallengeUpdate.Reject, review.observe(symbols))
        assertFalse(review.approved)
        assertTrue(review.approve(challenge, challenge))
        assertTrue(review.approved)
        assertFalse(review.approve(challenge, challenge))
        assertEquals(ChallengeUpdate.Reject, review.observe(symbols))
        assertFalse(review.toString().contains(peer))
        assertFalse(challenge.toString().contains(peer))
        assertFalse(challenge.toString().contains("4123"))
    }

    @Test fun repeatedSdkUpdateRetainsOriginalObjectAcrossApprovalAndRejectsDifferentValues() {
        val review = start()
        assertEquals(ChallengeUpdate.Display, review.observe(challenge))
        assertEquals(ChallengeUpdate.Repeat, review.observe(challenge.copy()))
        assertTrue(review.approve(challenge, challenge))
        assertEquals(ChallengeUpdate.Repeat, review.observe(challenge.copy()))
        assertFalse(review.approve(challenge, challenge))
        assertEquals(ChallengeUpdate.Reject, review.observe(challenge.copy(numbers = listOf(1001, 4123, 9191))))
    }

    @Test fun onlyOnePendingGuestMayWaitAndOnlyTwoJoinedHumansCanProceed() {
        assertEquals(VerificationPair.Joining, verificationPair(1uL, 1uL, 0uL))
        assertEquals(VerificationPair.Joined, verificationPair(2uL, 0uL, 0uL))
        for (joined in 0uL..3uL) for (invited in 0uL..3uL) {
            if (joined != 1uL || invited != 1uL) {
                if (joined != 2uL || invited != 0uL)
                    assertEquals(VerificationPair.Invalid, verificationPair(joined, invited, 0uL))
            }
            assertEquals(VerificationPair.Invalid, verificationPair(joined, invited, 1uL))
        }
    }

    @Test fun onlyACompleteSdkChallengeForThisPeerMayBeCompared() {
        for (invalid in listOf(challenge.copy(userId = owner), challenge.copy(stage = MessengerVerificationStage.Waiting),
            challenge.copy(numbers = emptyList()), challenge.copy(numbers = listOf(999, 1020, 9110)),
            challenge.copy(numbers = listOf(1020, 2010, 9192)), challenge.copy(numbers = listOf(1020, 1650)),
            symbols.copy(numbers = challenge.numbers), symbols.copy(symbols = List(6) { "🐶" }),
            symbols.copy(symbols = List(7) { " " }))) {
            val review = start()
            assertEquals(ChallengeUpdate.Reject, review.observe(invalid))
            assertFalse(review.approve(invalid, invalid))
        }
        val review = start()
        assertEquals(ChallengeUpdate.Display, review.observe(symbols))
        assertTrue(review.approve(symbols, symbols))
    }

    @Test fun eitherIdentityChangingOrGoingMissingInvalidatesDisplayedCodes() {
        val review = start()
        assertTrue(review.current(owner, room.copy(title = "New display name"), code))
        assertFalse(review.current(owner, room, MessengerContactCode.from(owner, key(3), peer, key(2))))
        assertFalse(review.current(owner, room, MessengerContactCode.from(owner, key(1), peer, key(3))))
        assertFalse(review.current(owner, room, MessengerContactCode.from(peer, key(2), owner, key(1))))
        assertFalse(review.current(peer, room, code))
        assertFalse(review.current(owner, null, code))
        assertFalse(review.current(owner, room, null))
        assertFalse(review.current(owner, room.copy(id = "!changed:example.test"), code))
        assertFalse(review.current(owner, room.copy(contactKeyRevision = ContactKeyRevision(key(3))), code))
        assertFalse(review.current(owner, room.copy(contactKeyChanged = true), code))
    }

    @Test fun onlyJoinedEncryptedDirectRoomsWithNoUnresolvedHoldCanBeReviewed() {
        val review = start()
        assertNull(MessengerVerificationReview.start(owner, owner, room, code))
        assertNull(MessengerVerificationReview.start(owner, peer, room, null))
        for (bad in listOf(room.copy(encrypted = false), room.copy(isGroup = true),
            room.copy(peerId = owner), room.copy(selfNotes = true), room.copy(peerId = null),
            room.copy(membership = MessengerMembership.Invited), room.copy(contactKeyRevision = null),
            room.copy(contactComparison = ContactComparison.Changed),
            room.copy(contactComparison = ContactComparison.Unavailable),
            room.copy(contactComparison = ContactComparison.Disagreement))) {
            assertNull(MessengerVerificationReview.start(owner, peer, bad, code))
            assertFalse(review.current(owner, bad, code))
        }
    }

    @Test fun successfulReverificationCanClearTheSdkWarningButCannotSubstituteAnotherKey() {
        val changed = room.copy(contactKeyChanged = true, contactComparison = ContactComparison.Same)
        val review = checkNotNull(MessengerVerificationReview.start(owner, peer, changed, code))
        val verified = changed.copy(contactKeyChanged = false, peerVerified = true)
        assertTrue(review.current(owner, changed, code))
        assertFalse(review.current(owner, verified, code))
        assertEquals(ChallengeUpdate.Display, review.observe(challenge))
        assertTrue(review.approve(challenge, challenge))
        assertTrue(review.current(owner, verified, code))
        assertFalse(review.current(owner, verified, MessengerContactCode.from(owner, key(1), peer, key(3))))
        assertFalse(review.current(owner, verified.copy(contactComparison = ContactComparison.Disagreement), code))
    }

    @Test fun reviewListOnlyUsesVisibleDirectChatsAndPreservesUnreadState() {
        val warning = room.copy(id = "!warning", contactComparison = ContactComparison.Disagreement,
            peerId = "@warning:example.test", unread = true)
        val trusted = room.copy(id = "!known", peerId = "@known:example.test", peerVerified = true)
        val snapshot = MessengerState(userId = owner, recovery = MessengerRecovery.Ready,
            connection = MessengerConnection.Synced, rooms = listOf(trusted, room, warning,
                room.copy(id = "!blocked-invitation", membership = MessengerMembership.Invited),
                room.copy(id = "!self", selfNotes = true), room.copy(id = "!other", archived = true),
                room.copy(id = "!group", isGroup = true), room.copy(id = "!plain", encrypted = false)))
        assertEquals(listOf(warning, room, trusted), snapshot.contactChecks(owner))
        assertTrue(snapshot.contactChecks(owner).first().unread)
        assertTrue(snapshot.contactChecks(peer).isEmpty())
        for (state in listOf(snapshot.copy(recovery = MessengerRecovery.Checking), snapshot.copy(userId = null),
            snapshot.copy(verification = challenge), snapshot.copy(selectedRoomId = room.id),
            snapshot.copy(connection = MessengerConnection.SignedOut))) assertTrue(state.contactChecks(owner).isEmpty())
    }
}
