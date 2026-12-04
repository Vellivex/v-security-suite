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
    private var nonce: String? = null
    private var id: String? = null
    private var expiresAt = 0L

    @Synchronized fun invalidate() { nonce = null; id = null; expiresAt = 0L }

    @Synchronized private fun validId(intent: Intent, action: String): String? {
        if (System.currentTimeMillis() >= expiresAt) { invalidate(); return null }
        return id.takeIf { nonce != null && intent.action == action && intent.getStringExtra(TICKET) == nonce }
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
        .setAction(DECLINE).putExtra(TICKET, nonce)

    @Synchronized fun notification(context: Context, call: MessengerGroupCall): Notification {
        id = call.id
        expiresAt = call.expiresAt
        nonce = UUID.randomUUID().toString()
        val flags = PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        // The public card and navigation carry no group, participant, event or device identifiers.
        val decline = PendingIntent.getService(context, ID, declineIntent(context), flags)
        val ring = Intent(context, MessengerRingingActivity::class.java).setAction(RING)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(TICKET, nonce)
        val card = PendingIntent.getActivity(context, ID, ring, flags)
        val review = PendingIntent.getActivity(context, ID, Intent(ring).setAction(ANSWER), flags)
        val title = if (call.video) "Incoming group video call" else "Incoming group voice call"
        return MessengerCallNotifications.incomingCard(context, title, call.video, call.expiresAt,
            card, decline, review)
    }
}
