package com.vellivex.messenger

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
        if (intent.action == MUTE) {
            if (serving === call) call.muteFromNotification()
            return START_NOT_STICKY
        }
        if (intent.action != START || serving === call) return START_NOT_STICKY
        val controls: Controls
        try {
            controls = createControls(call.ticket)
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            ServiceCompat.startForeground(this, ID, notification(controls, muted = null), type)
        } catch (_: RuntimeException) {
            call.serviceFailed()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        serving = call
        call.serviceStarted { muted ->
            if (serving === call && calls.current === call) updateControls(controls, muted)
        }
        return START_NOT_STICKY
    }

    private fun updateControls(controls: Controls, muted: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try {
            getSystemService(NotificationManager::class.java).notify(ID, notification(controls, muted))
        } catch (_: RuntimeException) {
            // A notification refresh must never interfere with muting or End call.
        }
    }

    private class Controls(val open: PendingIntent, val mute: PendingIntent, val end: PendingIntent)

    // One immutable action set per ticket. Updating the text or hiding Mute
    // keeps the existing End action intact even on a slow notification shade.
    private fun createControls(ticket: String): Controls {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Ongoing calls", NotificationManager.IMPORTANCE_LOW))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT
        val mute = PendingIntent.getService(this, ID, Intent(this, MessengerActiveCallService::class.java)
            .setAction(MUTE).putExtra(TICKET, ticket), flags)
        val end = PendingIntent.getService(this, ID, Intent(this, MessengerActiveCallService::class.java)
            .setAction(END).putExtra(TICKET, ticket), flags)
        val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        return Controls(open, mute, end)
    }

    private fun notification(controls: Controls, muted: Boolean?): Notification {
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_messenger_notification)
            .setContentTitle("Vellivex call")
            .setContentText(if (muted == true) "Microphone muted. Return to the call to unmute." else "Tap to return to the call")
            .setContentIntent(controls.open).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL).setLocalOnly(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply { if (muted == false) addAction(0, "Mute", controls.mute) }
            .addAction(0, "End call", controls.end).build()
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
        private const val MUTE = "com.vellivex.messenger.action.ACTIVE_CALL_MUTE"
        private const val END = "com.vellivex.messenger.action.ACTIVE_CALL_END"
        internal fun startIntent(context: Context, ticket: String): Intent =
            Intent(context, MessengerActiveCallService::class.java).setAction(START).putExtra(TICKET, ticket)
    }
}
