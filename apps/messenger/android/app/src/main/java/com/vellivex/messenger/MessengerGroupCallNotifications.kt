package com.vellivex.messenger

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.util.UUID

internal object MessengerGroupCallNotifications {
    const val ID = 1005
    const val DECLINE = "com.vellivex.messenger.action.DECLINE_GROUP_CALL"
    private const val ANSWER = "com.vellivex.messenger.action.REVIEW_GROUP_CALL"
    private const val RING = "com.vellivex.messenger.action.SHOW_GROUP_CALL"
    private const val TICKET = "group_call_ticket"
    private class Ticket(val call: MessengerGroupCall, val self: String) {
        val nonce = UUID.randomUUID().toString()
        fun eligible() = call.current() && self != call.caller &&
            call.members.any { it.userId == self } && call.members.any { it.userId == call.caller }
    }
    private var current: Ticket? = null

    @Synchronized fun invalidate() { current = null }

    @Synchronized fun retainOnly(call: MessengerGroupCall, self: String) {
        current = current?.takeIf { it.self == self && it.call == call && it.eligible() }
    }

    @Synchronized private fun validId(intent: Intent, action: String): String? {
        val ticket = current ?: return null
        if (!ticket.eligible()) { invalidate(); return null }
        return ticket.call.id.takeIf { intent.action == action && intent.getStringExtra(TICKET) == ticket.nonce }
    }

    fun ringingCallId(intent: Intent) = validId(intent, RING) ?: validId(intent, ANSWER)
    fun requestsReview(intent: Intent) = validId(intent, ANSWER) != null

    @Synchronized fun takeDecline(intent: Intent): String? =
        validId(intent, DECLINE)?.also { invalidate() }

    @Synchronized fun declineFromRinging(context: Context, intent: Intent): Intent? =
        ringingCallId(intent)?.let { declineIntent(context) }

    @Synchronized fun reviewFromRinging(context: Context, intent: Intent): Intent? =
        ringingCallId(intent)?.let { reviewIntent(context) }

    private fun reviewIntent(context: Context) = Intent(context, MainActivity::class.java)
        .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    private fun declineIntent(context: Context) = Intent(context, MessengerBackgroundSyncService::class.java)
        .setAction(DECLINE).putExtra(TICKET, current?.nonce)

    @Synchronized fun notification(context: Context, call: MessengerGroupCall, self: String): Notification {
        // A foreground transition can repost an invitation while its card is still open.
        // Keep the card only for the same recipient, membership epoch, roster and call.
        retainOnly(call, self)
        val existing = current
        current = existing ?: Ticket(call, self).takeIf { it.eligible() }
        val flags = PendingIntent.FLAG_IMMUTABLE or (if (existing == null) PendingIntent.FLAG_CANCEL_CURRENT else 0)
        // The public card and navigation carry no group, participant, event or device identifiers.
        val decline = PendingIntent.getService(context, ID, declineIntent(context), flags)
        val ring = Intent(context, MessengerRingingActivity::class.java).setAction(RING)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(TICKET, current?.nonce)
        val card = PendingIntent.getActivity(context, ID, ring, flags)
        val review = PendingIntent.getActivity(context, ID, Intent(ring).setAction(ANSWER), flags)
        val title = if (call.video) "Incoming group video call" else "Incoming group voice call"
        return MessengerCallNotifications.incomingCard(context, title, call.video, call.expiresAt,
            card, decline, review)
    }
}
