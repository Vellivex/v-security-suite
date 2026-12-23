package com.vellivex.messenger

// Keep the reviewed identity across the UI and repository queues. Never store this choice in saved
// state, send a revision to the service, or substitute a new direct chat for the same account.
internal data class GroupInviteContact(
    val id: String, val title: String, private val account: String, private val direct: String,
    private val revision: ContactKeyRevision,
) {
    override fun toString() = "GroupInviteContact"

    fun matches(owner: String, room: MessengerRoom): Boolean =
        owner == account && room.title == title && room.contactKeyRevision == revision &&
            room.matchesVerifiedDirect(direct, id) && id != owner
}

internal fun MessengerRoom.groupInviteContact(owner: String): GroupInviteContact? {
    val peer = peerId ?: return null
    val revision = contactKeyRevision ?: return null
    if (owner == peer || !matchesVerifiedDirect(id, peer)) return null
    return GroupInviteContact(peer, title, owner, id, revision)
}

internal fun groupInviteContacts(state: MessengerState): List<GroupInviteContact> {
    val owner = state.userId ?: return emptyList()
    return state.rooms.mapNotNull { it.groupInviteContact(owner) }.distinctBy { it.id }
        .sortedWith(compareBy({ it.title.lowercase() }, { it.id }))
}
