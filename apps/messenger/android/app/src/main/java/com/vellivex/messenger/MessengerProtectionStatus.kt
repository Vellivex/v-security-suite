// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

// The authenticated status of an individual event is independent of current room readiness.
// A changed key must take precedence over an earlier successful setup.
internal fun MessengerRoom.automaticStatus(connected: Boolean): String? {
    if (!encrypted || !peerVerified || contactKeyChanged || contactComparison.requiresCheck ||
        membership != MessengerMembership.Joined) return null
    return when {
        isGroup && !canPost -> "Only admins can post"
        !automaticReady && !connected -> "Waiting for connection"
        !automaticReady -> "Setting up encryption…"
        selfNotes -> "Encrypted on this phone"
        else -> "Post-quantum encryption"
    }
}

internal fun MessengerRoom.protectionExplanation(connected: Boolean): String = when {
    !encrypted -> "This conversation cannot be used for private messages."
    membership == MessengerMembership.Invited -> "Accept the invitation to set up encryption."
    contactComparison.requiresCheck || contactKeyChanged -> "Sending is paused. Review the contact security code."
    !peerVerified && isGroup -> "Encryption is paused. Check the group members."
    !peerVerified -> "Encryption is paused. Review this contact’s keys."
    isGroup && !canPost -> "Your phone exchanges keys with each sender automatically. You can read protected announcements. Only admins can post."
    !automaticReady && !connected -> "Reconnect to finish setting up encryption."
    !automaticReady && selfNotes -> "This phone is preparing the local encryption key for your notes."
    !automaticReady && isGroup -> "Encryption starts automatically when each joined member’s phone connects with a compatible version. Messages wait for every key."
    !automaticReady -> "Encryption starts automatically when both phones connect with a compatible version. You can check your contact’s code at any time."
    selfNotes -> "This phone holds the key for new notes and attachments. Keep this installation to read them."
    isGroup -> "New messages and attachments use a separate post-quantum key exchange with each joined member. Pending invitees get no keys."
    else -> "New messages and attachments use a hybrid post-quantum key exchange. You can compare security codes at any time."
}

internal fun MessengerRoom.identityReminder(): String? = when {
    selfNotes || !firstContact || !peerVerified || contactKeyChanged || contactComparison.requiresCheck -> null
    isGroup -> "Some members’ identities haven’t been checked in person. Compare security codes in your direct chats to confirm them."
    contactComparison == ContactComparison.Same -> "The security code matches the one saved on this phone."
    else -> "This phone remembered the first keys it received. To confirm who you’re talking to, compare security codes in person or through another trusted channel."
}

// The timeline gives a short action. The details dialog explains first-use trust in full.
internal fun MessengerRoom.chatProtectionNotice(connected: Boolean): String = when {
    automaticStatus(connected) == null || !automaticReady || (isGroup && !canPost) -> protectionExplanation(connected)
    selfNotes -> "Keep this phone’s keys to read your encrypted notes and attachments."
    isGroup -> "New messages and attachments are encrypted for joined members only."
    else -> "New messages and attachments are end-to-end encrypted."
}

internal fun MessengerRoom.chatIdentityNotice(): String? = when {
    identityReminder() == null -> null
    isGroup -> "Check security codes in direct chats to confirm each member’s identity."
    contactComparison == ContactComparison.Same -> "The saved code matches. You can compare it again at any time."
    else -> "Compare security codes to confirm this contact’s identity."
}
