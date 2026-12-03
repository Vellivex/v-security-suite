package com.vellivex.messenger

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
internal fun MessengerIncomingRingtone(callId: String?) {
    if (callId == null) return
    val context = LocalContext.current.applicationContext
    LifecycleResumeEffect(callId) {
        val ringtone = startIncomingRingtone(context)
        onPauseOrDispose { ringtone?.stop() }
    }
}

private fun startIncomingRingtone(context: Context): Ringtone? {
    val notifications = context.getSystemService(NotificationManager::class.java)
    val audio = context.getSystemService(AudioManager::class.java)
    if (!notifications.areNotificationsEnabled() || audio.ringerMode != AudioManager.RINGER_MODE_NORMAL ||
        notifications.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) return null
    notifications.createNotificationChannel(MessengerCallNotifications.channel())
    val channel = notifications.getNotificationChannel(MessengerCallNotifications.CHANNEL) ?: return null
    if (channel.importance < NotificationManager.IMPORTANCE_DEFAULT) return null
    val sound = channel.sound ?: return null
    return try {
        RingtoneManager.getRingtone(context, sound)?.apply {
            audioAttributes = channel.audioAttributes
            if (Build.VERSION.SDK_INT >= 28) isLooping = true
            play()
        }
    } catch (_: RuntimeException) {
        // The incoming screen still lets the recipient answer if the selected sound is unavailable.
        null
    }
}
