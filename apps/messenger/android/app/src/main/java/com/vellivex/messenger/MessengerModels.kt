package com.vellivex.messenger

enum class MessengerConnection {
    SignedOut,
    Connecting,
    Syncing,
    Synced,
    Offline,
}

enum class MessengerMembership { Invited, Joined }

enum class MessengerDelivery { Received, Queued, Sent, Failed }

internal const val GROUP_MAX_MEMBERS = 100
internal const val GROUP_MAX_NAME_LENGTH = 60

internal fun validGroupInvitees(creator: String?, invitees: List<String>): Boolean =
    creator != null && invitees.size in 2 until GROUP_MAX_MEMBERS &&
        creator !in invitees && invitees.toSet().size == invitees.size

internal fun normalizedGroupName(value: String): String? {
    val name = value.trim()
    if (name.isEmpty() || name.length > GROUP_MAX_NAME_LENGTH) return null
    // Room names are shared labels. Keep each on one line and preserve the surrounding text direction.
    return name.takeUnless { label ->
        label.any { char ->
            char.isISOControl() || char in '\u2028'..'\u202e' || char in '\u2066'..'\u2069' ||
                char == '\u061c' || char == '\u200e' || char == '\u200f'
        }
    }
}

data class MessengerGroupMember(
    val userId: String,
    val membership: MessengerMembership,
    val verified: Boolean,
    val membershipEvent: String? = null,
    val label: String? = null,
    // Never serialised into room state. Invalidate a reviewed roster if a peer changes
    // their verified identity, even if they keep the same account and join event.
    val contactRevision: ContactKeyRevision? = null,
)

internal fun List<MessengerGroupMember>.isCompleteGroupRoster(
    ownId: String, active: ULong, joined: ULong, invited: ULong,
): Boolean {
    val joinedCount = count { it.membership == MessengerMembership.Joined }
    return size <= GROUP_MAX_MEMBERS && size.toULong() == active &&
        joinedCount.toULong() == joined && (size - joinedCount).toULong() == invited &&
        map { it.userId }.toSet().size == size &&
        any { it.userId == ownId && it.membership == MessengerMembership.Joined }
}

data class MessengerRoom(
    val id: String,
    val title: String,
    val peerId: String?,
    val membership: MessengerMembership,
    val encrypted: Boolean,
    val peerVerified: Boolean,
    val isGroup: Boolean = false,
    val members: List<MessengerGroupMember> = emptyList(),
    val canInvite: Boolean = false,
    val canReadHistory: Boolean = false,
    val pinned: Boolean = false,
    val hasConferenceCall: Boolean = false,
    val canPublishConferenceMembership: Boolean = false,
    val archived: Boolean = false,
    val unread: Boolean = false,
    val selfNotes: Boolean = false,
    val canPost: Boolean = true,
    val contactKeyChanged: Boolean = false,
    val contactKeyRevision: ContactKeyRevision? = null,
    val sharedTextMillis: Long = 0L,
    val sharedTimerUnavailable: Boolean = false,
    val canSetSharedTimer: Boolean = false,
    val contactComparison: ContactComparison = ContactComparison.None,
    val automaticContactCheck: Boolean = false,
    val earlierTimersUnavailable: Boolean = false,
    val automaticReady: Boolean = false,
    val firstContact: Boolean = false,
)

internal const val MAX_ATTACHMENT_BYTES = 12 * 1024 * 1024

enum class MessengerAttachmentKind { Image, Gif, Video, File, Audio, Voice }

data class MessengerAttachment(
    val kind: MessengerAttachmentKind,
    val name: String,
    val mimeType: String,
    val size: Long,
    val durationMillis: Long? = null,
    val viewOnce: Boolean = false,
)

internal val MESSENGER_REACTIONS = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

data class MessengerReaction(val emoji: String, val count: Int, val mine: Boolean)

data class MessengerMessage(
    val id: String,
    val sender: String,
    val text: String,
    val timestampMillis: Long,
    val own: Boolean,
    val delivery: MessengerDelivery,
    val attachment: MessengerAttachment? = null,
    val callInvite: MessengerCallInvite? = null,
    val replyToId: String? = null,
    val reactions: List<MessengerReaction> = emptyList(),
    val edited: Boolean = false,
    val forwarded: Boolean = false,
    val expiresAt: Long? = null,
    val callRecord: Boolean = false,
    val deviceDelivered: Boolean = false,
    val groupCallEvent: MessengerGroupCallEvent? = null,
    val poll: MessengerPoll? = null,
    val location: MessengerLocation? = null,
    val openedHere: Boolean = false,
    val groupRequest: MessengerGroupRequest? = null,
    val pinOrder: Int = -1,
    val sitePreview: SitePreview? = null,
    val groupDeliveredTo: Set<String> = emptySet(),
    val openWindowMillis: Long = 0L,
    val waitingForRead: Boolean = false,
    val automaticProtected: Boolean = false,
    val sealedDelivery: Boolean = false,
) {
    val messagePinned: Boolean get() = pinOrder >= 0
}

enum class MessengerVerificationStage { Incoming, Waiting, Compare, Done, Failed }

data class MessengerVerification(
    val userId: String,
    val stage: MessengerVerificationStage,
    val symbols: List<String> = emptyList(),
    val numbers: List<Int> = emptyList(),
) {
    override fun toString() = "MessengerVerification($stage, redacted)"
}

enum class MessengerRecovery { Checking, SetupRequired, KeyRequired, NoRecovery, Ready }

data class MessengerState(
    val userId: String? = null,
    val hasSavedSession: Boolean = false,
    val savedSessionError: String? = null,
    val pendingSignInEmail: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val connection: MessengerConnection = MessengerConnection.SignedOut,
    val recovery: MessengerRecovery = MessengerRecovery.Checking,
    val recoveredWithKey: Boolean = false,
    val rooms: List<MessengerRoom> = emptyList(),
    val selectedRoomId: String? = null,
    val messages: List<MessengerMessage> = emptyList(),
    val verification: MessengerVerification? = null,
) {
    val needsSessionRestore: Boolean get() = hasSavedSession && userId == null
    val canStartSignIn: Boolean get() = !hasSavedSession && userId == null
    val codeRequested: Boolean get() = canStartSignIn && pendingSignInEmail != null
    val selectedRoom: MessengerRoom? get() = rooms.firstOrNull { it.id == selectedRoomId }
    val canSend: Boolean
        get() = recovery == MessengerRecovery.Ready && selectedRoom?.let {
            it.membership == MessengerMembership.Joined && it.encrypted && it.peerVerified && !it.contactComparison.requiresCheck && it.canPost &&
                (!it.isGroup || (connection == MessengerConnection.Synced &&
                    it.members.any { member -> member.userId != userId && member.membership == MessengerMembership.Joined }))
        } == true
}

/** Keep persisted-session routing separate from transient snackbar messages. */
internal fun MessengerState.withSavedSessionPresence(present: Boolean): MessengerState = copy(
    hasSavedSession = present,
    pendingSignInEmail = if (present) null else pendingSignInEmail,
    savedSessionError = if (present) savedSessionError else null,
)

internal fun MessengerState.withOperationError(message: String): MessengerState = copy(
    error = message,
    savedSessionError = if (needsSessionRestore) savedSessionError ?: message else savedSessionError,
)
