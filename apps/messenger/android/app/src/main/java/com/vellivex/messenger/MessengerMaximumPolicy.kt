// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject

internal const val MAXIMUM_MEDIA_BLOCK =
    "Maximum Protection blocks attachments, forwarding and profile sharing, even with verified contacts."
internal const val MAXIMUM_GROUP_BLOCK =
    "Maximum Protection limits messages and calls to verified one-to-one chats."
internal const val MAXIMUM_CONTACT_BLOCK =
    "Maximum Protection requires a verified contact. Use Verify contact in the chat menu and check the numbers together."
internal const val MAXIMUM_PAUSE =
    "Maximum Protection has paused messages and calls. Open VGuard to check your protection."

// Applied to the authenticated inner content, including retries. A direct envelope
// may carry a group delivery. A text fallback may carry media or a timed card.
internal enum class MaximumDelivery {
    Regular, VerifiedOnly, Suspended;

    fun block(owner: String, room: MessengerRoom, content: JSONObject? = null): String? {
        if (this == Regular) return null
        if (this == Suspended) return MAXIMUM_PAUSE
        if (room.isGroup || room.members.isNotEmpty() || content?.let {
                it.has(GROUP_CALL_FIELD) || it.has(PRIVATE_ROSTER_FIELD) || it.has(PRIVATE_THREAD_FIELD) ||
                    it.has(GROUP_REQUEST_FIELD) || it.has(GROUP_LABEL_FIELD) || it.has(GROUP_PROFILE_FIELD)
            } == true) return MAXIMUM_GROUP_BLOCK
        if (owner.isBlank() || room.id.isBlank() || room.membership != MessengerMembership.Joined ||
            !room.encrypted || !room.peerVerified || room.contactKeyChanged ||
            room.contactComparison.requiresCheck || room.firstContact) return MAXIMUM_CONTACT_BLOCK
        if (room.selfNotes) {
            if (room.peerId != null || content?.has(CALL_INVITE_KEY) == true) return MAXIMUM_CONTACT_BLOCK
        } else if (room.peerId.isNullOrBlank() || room.peerId == owner ||
            room.contactReviewStatus() != ContactReviewStatus.Verified) return MAXIMUM_CONTACT_BLOCK

        if (content == null) return null
        val timed = content.optJSONObject(EXPIRY_FIELD)
        if (isProtectedMediaContent(content) || content.has(PROFILE_SHARE_FIELD) || content.has(FORWARDED_FIELD) ||
            messengerTransferName(content.optString("body")) != null ||
            timed?.let { messengerTransferName(it.optString("text")) } != null) return MAXIMUM_MEDIA_BLOCK
        if (content.has(SITE_PREVIEW_FIELD) || content.has("geo_uri") || content.opt("msgtype") == "m.location" ||
            content.has(POLL_FIELD) || timed?.has("card") == true)
            return "Maximum Protection blocks location sharing, polls and link previews."
        if (content.has(DEVICE_DELIVERY_FIELD)) return "Maximum Protection keeps delivery updates private."
        return null
    }
}
