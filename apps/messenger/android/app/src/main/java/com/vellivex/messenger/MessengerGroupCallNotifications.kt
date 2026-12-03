package com.vellivex.messenger

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import java.util.UUID

internal object MessengerGroupCallNotifications {
    const val ID = 1005
    const val DECLINE = "com.vellivex.messenger.action.DECLINE_GROUP_CALL"
    private const val TICKET = "group_call_ticket"
    private var nonce: String? = null
    private var id: String? = null

    @Synchronized fun invalidate() { nonce = null; id = null }

    @Synchronized fun takeDecline(intent: Intent): String? {
        if (nonce == null || intent.action != DECLINE || intent.getStringExtra(TICKET) != nonce) return null
        return id.also { invalidate() }
    }

    @Synchronized fun notification(context: Context, call: MessengerGroupCall): Notification {
        id = call.id
        nonce = UUID.randomUUID().toString()
        val flags = PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        // The public card and navigation carry no group, participant, event or device identifiers.
        val open = PendingIntent.getActivity(context, ID, Intent(context, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        val decline = PendingIntent.getService(context, ID, Intent(context, MessengerBackgroundSyncService::class.java)
            .setAction(DECLINE).putExtra(TICKET, nonce), flags)
        return NotificationCompat.Builder(context, MessengerCallNotifications.CHANNEL)
            .setSmallIcon(R.drawable.ic_messenger_notification)
            .setContentTitle(if (call.video) "Incoming group video call" else "Incoming group voice call")
            .setContentText("Open Vellivex to review and join.")
            .setContentIntent(open).addAction(0, "View call", open).addAction(0, "Decline", decline)
            .setCategory(NotificationCompat.CATEGORY_CALL).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setLocalOnly(true).setOnlyAlertOnce(true).setOngoing(true)
            .setTimeoutAfter((call.expiresAt - System.currentTimeMillis()).coerceIn(1L, CALL_INVITE_LIFETIME + 10_000))
            .build()
    }
}
