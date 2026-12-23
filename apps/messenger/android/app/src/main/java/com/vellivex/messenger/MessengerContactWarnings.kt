package com.vellivex.messenger

// An SDK warning can interrupt trust. A "verified" callback never grants it. Ordinary refresh
// still checks both public identities and every send still checks the current room separately.
private fun MessengerRoom.warningPeers(account: String): Set<String> {
    if (!encrypted || !peerVerified || selfNotes || membership != MessengerMembership.Joined ||
        contactKeyChanged || contactComparison.requiresCheck) return emptySet()
    if (!isGroup) return setOfNotNull(peerId?.takeIf { it != account && contactKeyRevision != null })
    if (!canReadHistory || peerId != null || members.size !in 2..GROUP_MAX_MEMBERS ||
        members.any { !it.verified } || members.map { it.userId }.toSet().size != members.size ||
        members.none { it.userId == account && it.membership == MessengerMembership.Joined }) return emptySet()
    return members.filter { it.userId != account && it.membership == MessengerMembership.Joined }
        .mapTo(mutableSetOf()) { it.userId }
}

internal fun privateCopyTextAllowed(value: String): Boolean =
    value.isNotBlank() && value.length <= 4096 && value.encodeToByteArray().size <= 4096 &&
        messengerTransferName(value) == null && value.none { it == '\u0000' }

internal fun MessengerState.matchesPrivateCopy(owner: String, reviewed: MessengerRoom): Boolean {
    if (!canReviewContacts(owner) || connection != MessengerConnection.Synced || reviewed.archived ||
        reviewed.contactWarning() || !reviewed.mayShareProfile(owner)) return false
    val live = rooms.singleOrNull { it.id == reviewed.id } ?: return false
    return !live.archived && !live.contactWarning() && reviewed.sameProfileRecipient(owner, live) &&
        reviewed.title == live.title && reviewed.contactComparison == live.contactComparison
}

internal fun MessengerState.privateListReady(owner: String, chosen: List<MessengerRoom>): Boolean =
    chosen.size in 2 until GROUP_MAX_MEMBERS && chosen.map { it.peerId }.toSet().size == chosen.size &&
        chosen.all { matchesPrivateCopy(owner, it) }

// One bounded queue per visible timeline. A burst of callbacks needs at most one pending refresh.
// Drop late callbacks after leaving, switching accounts, losing verification or changing the roster.
internal class ContactWarningWatch(private val account: String, private val source: MessengerRoom) {
    private val peers = source.warningPeers(account)
    private val pending = mutableSetOf<String>()
    val active get() = peers.isNotEmpty()

    @Synchronized
    fun enqueue(users: Sequence<String>): Boolean {
        val idle = pending.isEmpty()
        users.filterTo(pending) { it in peers }
        return idle && pending.isNotEmpty()
    }

    @Synchronized
    fun take(state: MessengerState): Set<String> {
        val affected = pending.toSet()
        pending.clear()
        val current = state.selectedRoom ?: return emptySet()
        if (state.userId != account || state.recovery != MessengerRecovery.Ready || current.id != source.id ||
            current.isGroup != source.isGroup || source.members != current.members ||
            (!source.isGroup && !source.sameVerifiedContact(current))) return emptySet()
        return affected.intersect(current.warningPeers(account))
    }
}
