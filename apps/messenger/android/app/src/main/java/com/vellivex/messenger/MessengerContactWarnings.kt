package com.vellivex.messenger

import org.matrix.rustcomponents.sdk.IdentityStatusChange
import uniffi.matrix_sdk_crypto.IdentityState

internal fun identityViolations(changes: List<IdentityStatusChange>): Sequence<String> =
    changes.asSequence().filter {
        it.changedTo == IdentityState.VERIFICATION_VIOLATION || it.changedTo == IdentityState.PIN_VIOLATION
    }.map { it.userId }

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
        reviewed.title == live.title && reviewed.contactComparison == live.contactComparison &&
        reviewed.firstContact == live.firstContact && reviewed.automaticContactCheck == live.automaticContactCheck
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

// An account warning requires a change from a previously verified public master
// key on this session. A missing key cannot prove either a change or continuity.
// A new observation never signs the replacement or clears a saved warning.
internal class AccountIdentityCheck {
    private var verified: ContactKeyRevision? = null
    private var warningPending = false

    fun changed(current: ContactKeyRevision?, trusted: Boolean): Boolean {
        if (current == null) return false
        if (verified != null && verified != current) warningPending = true
        if (trusted) verified = current
        return warningPending
    }

    // A temporarily unreadable comparison store must not lose the observation.
    // Clear only after the hold is installed. The repository retries disk writes.
    fun recorded() { warningPending = false }
}

private fun MessengerRoom.enrolledDirect(owner: String, blocked: Set<String>): Boolean {
    val peer = peerId ?: return false
    return owner.isNotBlank() && peer.isNotBlank() && peer != owner && peer !in blocked &&
        matchesVerifiedDirect(id, peer) &&
        contactKeyRevision != null && (automaticContactCheck || contactComparison == ContactComparison.Same)
}

// Preserve an SDK violation caught by a local snapshot before a listener attaches.
// Only the transition from a trusted pair qualifies. Repeated SDK warnings while
// the user is re-verifying cannot overwrite their newly compared code.
internal fun MessengerState.lostVerifiedContact(owner: String, room: String, peer: String, blocked: Set<String>) =
    userId == owner && recovery == MessengerRecovery.Ready && rooms.any {
        it.id == room && it.peerId == peer && it.enrolledDirect(owner, blocked)
    }

// One SDK subscription per enrolled contact. It follows the verified account
// pair across chat navigation without opening timelines or querying a directory.
// Registration and retirement run under the repository gate. Native callbacks
// can race either, so keep their tiny inbox separate from SDK handle management.
internal class ContactIdentityMonitor<H : Any>(private val release: (H) -> Unit) {
    private class Watch(val room: String, val revision: ContactKeyRevision) {
        var current = true
    }

    private val handles = mutableMapOf<String, Pair<Watch, H>>()
    private val retryAt = mutableMapOf<String, Long>()
    private val pending = mutableSetOf<String>()
    private var scheduled = false
    private var closed = false

    // Coalesce both account and peer notifications into a single fresh local read.
    @Synchronized
    fun schedule(): Boolean {
        if (closed || scheduled) return false
        scheduled = true
        return true
    }

    @Synchronized
    private fun warn(watch: Watch, peer: String): Boolean =
        !closed && watch.current && pending.add(peer)

    @Synchronized
    fun interrupted(peer: String): Boolean = peer in pending

    @Synchronized
    fun take(blocked: Set<String>): Set<String> {
        val affected = pending - blocked
        pending.clear()
        scheduled = false
        return affected
    }

    fun covers(room: MessengerRoom): Boolean {
        val watch = handles[room.peerId ?: return false]?.first ?: return false
        return watch.room == room.id && watch.revision == room.contactKeyRevision
    }

    private fun retire(peer: String) {
        val (watch, handle) = handles.remove(peer) ?: return
        synchronized(this) { watch.current = false }
        release(handle)
    }

    fun block(users: Set<String>, rooms: Set<String>) {
        // Losing permission cuts off native callbacks immediately, before the
        // next scheduled room refresh. Unblocking requires a fresh observation.
        for (peer in handles.keys.toList()) {
            if (peer in users || handles.getValue(peer).first.room in rooms) retire(peer)
        }
        synchronized(this) { pending.removeAll(users) }
    }

    suspend fun update(
        owner: String,
        rooms: List<MessengerRoom>,
        blocked: Set<String>,
        now: Long,
        wake: () -> Unit,
        attach: suspend (String, (Sequence<String>) -> Unit) -> H?,
    ) {
        check(!closed)
        val eligible = rooms.asSequence().filter { it.enrolledDirect(owner, blocked) }
            .sortedBy { it.id }.distinctBy { it.peerId }.associateBy { requireNotNull(it.peerId) }
        for (peer in handles.keys.toList()) {
            val watch = handles.getValue(peer).first
            val room = eligible[peer]
            if (room == null || room.id != watch.room || room.contactKeyRevision != watch.revision) retire(peer)
        }
        retryAt.keys.retainAll(eligible.keys)
        // Bound work on the session gate. A slow room backs off, leaving other
        // contacts first on the next pass. Local snapshot checks always continue.
        var remaining = 4
        for ((peer, room) in eligible) {
            if (peer in handles || now < (retryAt[peer] ?: 0L) || interrupted(peer)) continue
            val watch = Watch(room.id, requireNotNull(room.contactKeyRevision))
            try {
                val handle = attach(room.id) { violations ->
                    if (violations.any { it == peer } && warn(watch, peer)) wake()
                }
                if (handle == null) {
                    retryAt[peer] = now + 30_000L
                    break
                }
                handles[peer] = watch to handle
                retryAt.remove(peer)
            } finally {
                if (peer !in handles) synchronized(this) { watch.current = false }
            }
            if (--remaining == 0) break
        }
    }

    fun close() {
        synchronized(this) {
            closed = true
            pending.clear()
            scheduled = false
        }
        handles.keys.toList().forEach(::retire)
        retryAt.clear()
    }
}
