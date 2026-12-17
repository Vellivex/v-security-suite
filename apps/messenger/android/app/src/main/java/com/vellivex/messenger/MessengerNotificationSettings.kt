package com.vellivex.messenger

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MessengerNotificationOptions() {
    val context = LocalContext.current
    val app = context.applicationContext as MessengerApplication
    val prefs = app.alertPreferences
    val scope = rememberCoroutineScope()
    val revision by prefs.revision.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf(false) }
    var appLocked by remember { mutableStateOf(true) }
    var systemAllowed by remember { mutableStateOf(false) }
    var messagesAllowed by remember { mutableStateOf(false) }
    var callsAllowed by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var sound by remember { mutableStateOf(false) }
    var vibration by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LifecycleResumeEffect(revision) {
        systemAllowed = MessengerBackgroundSyncService.canShowNotifications(app)
        val channel = app.getSystemService(NotificationManager::class.java)
            ?.getNotificationChannel(MessengerBackgroundSyncService.INCOMING_MESSAGES_CHANNEL)
        sound = channel?.sound != null
        vibration = channel?.shouldVibrate() == true
        enabled = prefs.previews
        appLocked = app.emergency.lock.enabled
        onPauseOrDispose { }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        MessengerAlertSwitch("Show message text while unlocked", enabled && !appLocked, !appLocked) { value ->
            scope.launch {
                val ok = withContext(Dispatchers.IO) { prefs.setPreviews(value) }
                error = if (ok) null else "Could not save notification previews."
            }
        }
        Text(if (appLocked) "App Lock keeps message previews hidden." else
            "Text previews require a screen lock. Android notification history and connected devices may retain shown text.")
        Text("Messages " + (if (messagesAllowed) "allowed" else "blocked") +
            " · Calls " + (if (callsAllowed) "allowed" else "blocked") + " in Android")
        OutlinedButton(onClick = { context.startActivity(MessengerBackgroundSyncService.settingsIntent(context)) }) {
            Text(if (systemAllowed) "Sound and vibration" else "Open Android notification settings")
        }
        if (messagesAllowed) {
            OutlinedButton(onClick = {
                testResult = if (postLocalAlertTest(context)) "Check this phone’s notifications. This tests Android display and sound only."
                    else "Android could not post the test. Check message notification settings."
            }) { Text("Test message notification") }
            testResult?.let { Text(it) }
        }
        if (messagesAllowed) Text("Sound ${if (sound) "on" else "off"} · Vibration ${if (vibration) "on" else "off"}")
        OutlinedButton(onClick = {
            context.startActivity(MessengerBackgroundSyncService.settingsIntent(context, MessengerCallNotifications.CHANNEL))
        }) { Text("Incoming call ringtone and vibration") }
        error?.let { Text(it) }
    }
}

// Local-only probe on the real channel. It never rings another phone, replaces a
// real notification, opens an account or persists a delivery receipt.
@SuppressLint("MissingPermission")
private fun postLocalAlertTest(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    val channel = MessengerBackgroundSyncService.INCOMING_MESSAGES_CHANNEL
    if ((context.applicationContext as MessengerApplication).emergency.phase().blocksMessenger ||
        !MessengerBackgroundSyncService.canShowNotifications(context) ||
        !MessengerBackgroundSyncService.channelEnabled(manager, channel)) return false
    val test = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_messenger_notification)
        .setContentTitle("Vellivex notification test")
        .setContentText("This test runs only on this phone.")
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setLocalOnly(true)
        .setTimeoutAfter(30_000L)
        .build()
    return try {
        manager.notify("message-channel-test", 1, test)
        true
    } catch (_: SecurityException) { false }
}

@Composable
internal fun MessengerChatMuteOption(roomId: String) {
    val app = LocalContext.current.applicationContext as MessengerApplication
    val prefs = app.alertPreferences
    val account = app.repository.state.value.userId ?: return
    val revision by prefs.revision.collectAsStateWithLifecycle()
    var muted by remember(account, roomId) { mutableStateOf<Boolean?>(null) }
    var error by remember(account, roomId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(account, roomId, revision) { muted = withContext(Dispatchers.IO) { prefs.isMuted(account, roomId) } }
    MessengerAlertSwitch("Mute this conversation", muted == true, muted != null) { value ->
        scope.launch {
            val ok = withContext(Dispatchers.IO) { prefs.setMuted(account, roomId, value) }
            error = if (ok) null else "Could not save this conversation’s notification setting."
        }
    }
    error?.let { Text(it) }
}

@Composable
private fun MessengerAlertSwitch(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = change)
        .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
