package com.vellivex.messenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

class MessengerActiveCallService : Service() {
    private val calls get() = (application as MessengerApplication).calls
    private var serving: MessengerActiveCall? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val call = calls.current
        if (call == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.getStringExtra(TICKET) != call.ticket) return START_NOT_STICKY
        if (intent.action == END) {
            call.end()
            return START_NOT_STICKY
        }
        if (intent.action != START || serving === call) return START_NOT_STICKY
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            ServiceCompat.startForeground(this, ID, notification(call.ticket), type)
        } catch (_: RuntimeException) {
            call.serviceFailed()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        serving = call
        call.serviceStarted()
        return START_NOT_STICKY
    }

    private fun notification(ticket: String): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Ongoing calls", NotificationManager.IMPORTANCE_LOW))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT
        val end = PendingIntent.getService(this, ID, Intent(this, MessengerActiveCallService::class.java)
            .setAction(END).putExtra(TICKET, ticket), flags)
        val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_messenger_notification)
            .setContentTitle("Vellivex call").setContentText("Tap to return to the call")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL).setLocalOnly(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "End call", end).build()
    }

    override fun onDestroy() {
        // The OS stopped the service or its grant. Release the matching WebRTC session.
        val previous = serving
        serving = null
        if (previous != null && calls.current === previous) previous.end()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        internal const val ID = 1004
        private const val CHANNEL = "vellivex_active_call"
        private const val TICKET = "active_call_ticket"
        private const val START = "com.vellivex.messenger.action.ACTIVE_CALL_START"
        private const val END = "com.vellivex.messenger.action.ACTIVE_CALL_END"
        internal fun startIntent(context: Context, ticket: String): Intent =
            Intent(context, MessengerActiveCallService::class.java).setAction(START).putExtra(TICKET, ticket)
    }
}
