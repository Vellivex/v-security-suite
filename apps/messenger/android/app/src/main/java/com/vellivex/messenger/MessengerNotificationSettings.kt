package com.vellivex.messenger

import android.app.NotificationManager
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
    val backgroundEnabled by prefs.enabled.collectAsStateWithLifecycle()
    var callAlerts by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(false) }
    var appLocked by remember { mutableStateOf(true) }
    var systemAllowed by remember { mutableStateOf(false) }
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
        callAlerts = prefs.callAlerts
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
        OutlinedButton(onClick = { context.startActivity(MessengerBackgroundSyncService.settingsIntent(context)) }) {
            Text(if (systemAllowed) "Sound and vibration" else "Open Android notification settings")
        }
        if (systemAllowed) Text("Sound ${if (sound) "on" else "off"} · Vibration ${if (vibration) "on" else "off"}")
        MessengerAlertSwitch("Ring for incoming calls", callAlerts, backgroundEnabled) { value ->
            scope.launch {
                val ok = withContext(Dispatchers.IO) { prefs.setCallAlerts(value) }
                error = if (ok) null else "Could not save incoming call alerts."
            }
        }
        if (!backgroundEnabled) Text("Turn on background alerts to receive calls outside the chat.")
        if (callAlerts && backgroundEnabled) {
            Text("Tap the alert to open the chat and answer. Your caller’s details stay hidden on the lock screen.")
            OutlinedButton(onClick = {
                context.startActivity(MessengerBackgroundSyncService.settingsIntent(context, MessengerBackgroundSyncService.INCOMING_CALLS_CHANNEL))
            }) { Text("Call sound and vibration") }
        }
        error?.let { Text(it) }
    }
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
