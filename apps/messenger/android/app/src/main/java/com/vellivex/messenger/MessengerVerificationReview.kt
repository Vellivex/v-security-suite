package com.vellivex.messenger

// The SDK generates and verifies the challenge. Only present a complete result in
// one of the two formats supported by Matrix m.sas.v1, never an empty comparison.
internal fun MessengerVerification.completeChallenge(): Boolean =
    stage == MessengerVerificationStage.Compare && (
        (symbols.size == 7 && symbols.all { it.isNotBlank() } && numbers.isEmpty()) ||
        (numbers.size == 3 && numbers.all { it in 1000..9191 } && symbols.isEmpty())
    )

internal enum class VerificationPair { Joining, Joined, Invalid }

internal fun verificationPair(joined: ULong, invited: ULong, services: ULong): VerificationPair = when {
    services != 0uL -> VerificationPair.Invalid
    joined == 2uL && invited == 0uL -> VerificationPair.Joined
    joined == 1uL && invited == 1uL -> VerificationPair.Joining
    else -> VerificationPair.Invalid
}

internal enum class ChallengeUpdate { Display, Repeat, Reject }

// One review per SDK request. It is local, short lived and never placed in a saved
// state bundle. A matching pair merely allows the user to compare the SDK challenge.
// This code cannot add trust, update the saved comparison or dismiss a warning.
internal class MessengerVerificationReview private constructor(
    private val owner: String,
    val peer: String,
    val roomId: String,
    private val revision: ContactKeyRevision,
    private val changed: Boolean,
    private val pair: MessengerContactCode,
) {
    private var shown: MessengerVerification? = null
    // Approval moves the dialog back to Waiting. The partner can still reject
    // that comparison until the SDK completes this particular request.
    val challengeShown: Boolean get() = shown != null
    var approved = false
        private set

    fun current(account: String, room: MessengerRoom?, latest: MessengerContactCode?): Boolean =
        owner == account && room != null && room.id == roomId && room.eligible(peer) &&
            room.contactKeyRevision == revision && latest?.qr == pair.qr &&
            (room.contactKeyChanged == changed || approved && !room.contactKeyChanged)

    fun observe(challenge: MessengerVerification): ChallengeUpdate {
        // Matrix Rust exposes both KeysExchanged and MacReceived as the same
        // challenge. Never replace the original UI object on the second callback,
        // even when that callback was queued while the user tapped confirm.
        if (shown == challenge) return ChallengeUpdate.Repeat
        if (shown != null || approved || challenge.userId != peer || !challenge.completeChallenge())
            return ChallengeUpdate.Reject
        shown = challenge
        return ChallengeUpdate.Display
    }

    // Compare by reference. Two challenges with identical displayed values can
    // still be different requests. Consume exactly the one shown on this screen.
    fun approve(displayed: MessengerVerification?, active: MessengerVerification?): Boolean {
        if (approved || displayed == null || displayed !== shown || displayed !== active || !displayed.completeChallenge())
            return false
        approved = true
        return true
    }

    override fun toString() = "MessengerVerificationReview(redacted)"

    companion object {
        private fun MessengerRoom.eligible(peer: String): Boolean =
            !isGroup && !selfNotes && membership == MessengerMembership.Joined && encrypted &&
                peerId == peer && !contactComparison.requiresCheck && contactKeyRevision != null

        fun start(owner: String, peer: String, room: MessengerRoom?, pair: MessengerContactCode?): MessengerVerificationReview? {
            if (owner == peer || room == null || pair == null || !room.eligible(peer)) return null
            return MessengerVerificationReview(owner, peer, room.id,
                checkNotNull(room.contactKeyRevision), room.contactKeyChanged, pair)
        }
    }
}

// The inbox snapshot is already filtered by the account's block policy. Do not
// load timelines, send receipts or expose invitation, group or archived traffic.
internal fun MessengerState.canReviewContacts(owner: String) =
    owner == userId && recovery == MessengerRecovery.Ready && connection != MessengerConnection.SignedOut &&
        selectedRoomId == null && verification == null

internal fun MessengerRoom.contactWarning() = contactKeyChanged || contactComparison.requiresCheck

internal fun MessengerState.contactChecks(owner: String): List<MessengerRoom> {
    if (!canReviewContacts(owner)) return emptyList()
    return rooms.filter {
        it.membership == MessengerMembership.Joined && !it.isGroup && !it.selfNotes && !it.archived &&
            it.encrypted && it.peerId != null && it.peerId != owner
    }.sortedWith(compareByDescending<MessengerRoom> { it.contactWarning() }
        .thenBy { it.contactReviewStatus() }.thenBy { it.peerId }).distinctBy { it.id }
}
