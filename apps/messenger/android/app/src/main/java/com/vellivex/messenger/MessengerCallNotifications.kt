package com.vellivex.messenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import java.util.UUID

internal object MessengerCallNotifications {
    const val CHANNEL = "vellivex_incoming_calls"
    const val ID = 1003
    private const val ACTION_RING = "com.vellivex.messenger.action.SHOW_INCOMING_CALL"
    private const val ACTION_ANSWER = "com.vellivex.messenger.action.ANSWER_CALL"
    const val ACTION_DECLINE = "com.vellivex.messenger.action.DECLINE_CALL"
    private const val EXTRA_TICKET = "vellivex_call_action_ticket"

    // Only a ticket created for our immutable PendingIntent can request Answer on the exported activity.
    // Keep invitations, account/room IDs and encryption material out of Android notification extras.
    private class Ticket(val nonce: String, val callId: String, val expiresAt: Long)
    private var current: Ticket? = null

    fun channel() = NotificationChannel(CHANNEL, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
        enableVibration(true)
        setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
    }

    fun answerRequest(intent: Intent): String? = consume(intent, ACTION_ANSWER)
    fun declineRequest(intent: Intent): String? = consume(intent, ACTION_DECLINE)

    fun ringingCallId(intent: Intent): String? = find(intent, ACTION_RING)?.callId

    fun answerFromRinging(context: Context, intent: Intent): Intent? {
        val ticket = find(intent, ACTION_RING) ?: return null
        return Intent(context, MainActivity::class.java).setAction(ACTION_ANSWER)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_TICKET, ticket.nonce)
    }

    fun declineFromRinging(context: Context, intent: Intent): Intent? {
        val ticket = find(intent, ACTION_RING) ?: return null
        return Intent(context, MessengerBackgroundSyncService::class.java).setAction(ACTION_DECLINE)
            .putExtra(EXTRA_TICKET, ticket.nonce)
    }

    @Synchronized private fun consume(intent: Intent, action: String): String? {
        val ticket = find(intent, action) ?: return null
        current = null
        return ticket.callId
    }

    @Synchronized private fun find(intent: Intent, action: String): Ticket? {
        if (intent.action != action) return null
        val ticket = current ?: return null
        if (System.currentTimeMillis() >= ticket.expiresAt) {
            current = null
            return null
        }
        if (intent.getStringExtra(EXTRA_TICKET) != ticket.nonce) return null
        return ticket
    }

    @Synchronized fun invalidate() { current = null }

    @Synchronized fun notification(context: Context, invite: MessengerCallInvite): Notification {
        val ticket = Ticket(UUID.randomUUID().toString(), invite.callId, invite.expiresAt)
        current = ticket
        val flags = PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = Intent(context, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val answer = PendingIntent.getActivity(context, ID, Intent(open).setAction(ACTION_ANSWER)
            .putExtra(EXTRA_TICKET, ticket.nonce), flags)
        val decline = PendingIntent.getService(context, ID, Intent(context, MessengerBackgroundSyncService::class.java)
            .setAction(ACTION_DECLINE).putExtra(EXTRA_TICKET, ticket.nonce), flags)
        // Android may collapse the CallStyle actions. Tapping the notification itself
        // always opens the same actionable card, even when full-screen alerts are disabled.
        val ring = Intent(context, MessengerRingingActivity::class.java).setAction(ACTION_RING)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_TICKET, ticket.nonce)
        val card = PendingIntent.getActivity(context, ID, ring, flags)
        return incomingCard(context, "Vellivex caller", invite.video, invite.expiresAt, card, decline, answer)
    }

    fun incomingCard(context: Context, publicTitle: String, video: Boolean, expiresAt: Long,
        card: PendingIntent, decline: PendingIntent, answer: PendingIntent): Notification {
        val caller = Person.Builder().setName(publicTitle).build()
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_messenger_notification)
            .setContentIntent(card)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, decline, answer).setIsVideo(video))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setLocalOnly(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter((expiresAt - System.currentTimeMillis()).coerceIn(1L, CALL_INVITE_LIFETIME + 10_000))
        // Android checks full-screen access when the notification is posted. If access is
        // denied it strips this intent and can show a heads-up call with actionable content.
        // Omitting it here can make Android reject this standalone CallStyle entirely.
        builder.setFullScreenIntent(card, true)
        return builder.build().apply { this.flags = this.flags or Notification.FLAG_INSISTENT }
    }
}
