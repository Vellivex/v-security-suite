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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
    val hold = LocalHoldToRead.current
    val scope = rememberCoroutineScope()
    val revision by prefs.revision.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf(false) }
    var replies by remember { mutableStateOf(false) }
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
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = manager?.getNotificationChannel(MessengerBackgroundSyncService.INCOMING_MESSAGES_CHANNEL)
        messagesAllowed = systemAllowed && manager != null &&
            MessengerBackgroundSyncService.channelEnabled(manager, MessengerBackgroundSyncService.INCOMING_MESSAGES_CHANNEL)
        callsAllowed = systemAllowed && manager != null &&
            MessengerBackgroundSyncService.channelEnabled(manager, MessengerCallNotifications.CHANNEL)
        if (!messagesAllowed) testResult = null
        replies = prefs.quickReplies
        sound = channel?.sound != null
        vibration = channel?.shouldVibrate() == true
        enabled = prefs.previews
        appLocked = app.emergency.lock.enabled
        onPauseOrDispose { }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        QuietHoursControl(prefs)
        MessengerAlertSwitch("Show message text while unlocked", enabled && !appLocked && !hold, !appLocked && !hold) { value ->
            scope.launch {
                val ok = withContext(Dispatchers.IO) { prefs.setPreviews(value) }
                error = if (ok) null else "Could not save notification previews."
            }
        }
        Text(if (hold) "Hold to read keeps previews hidden." else if (appLocked) "App Lock keeps message previews hidden." else
            "Text previews require a screen lock. Messenger asks Android to remove them within five minutes. Notification history and connected devices may retain shown text.")
        MessengerAlertSwitch("Reply from notifications", replies && enabled && !appLocked && !hold, enabled && !appLocked && !hold) { value ->
            scope.launch {
                val ok = withContext(Dispatchers.IO) { prefs.setQuickReplies(value) }
                error = if (ok) null else "Could not save notification replies."
            }
        }
        Text(when {
            hold -> "Hold to read keeps replies inside Messenger."
            appLocked -> "App Lock keeps replies inside Messenger."
            !enabled -> "Turn on unlocked previews to use quick replies."
            else -> "Shows the sender’s name for eligible verified chats. Unlock your phone to reply. Apps with notification access may see or act on alerts."
        }, color = VxMuted, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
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
    var status by remember(account, roomId) { mutableStateOf<ChatSilence?>(null) }
    var details by remember(account, roomId) { mutableStateOf<ChatAlertDetails?>(null) }
    var saving by remember(account, roomId) { mutableStateOf(false) }
    var error by remember(account, roomId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(account, roomId, revision) {
        details = withContext(Dispatchers.IO) { prefs.alertDetails(account, roomId) }
        while (true) {
            val latest = withContext(Dispatchers.IO) { prefs.silence(account, roomId) }
            status = latest
            if (latest !is ChatSilence.Until) break
            kotlinx.coroutines.delay((latest.end - System.currentTimeMillis()).coerceIn(100L, 60_000L))
        }
    }
    fun currentScope(): Boolean {
        val state = app.repository.state.value
        return state.userId == account && state.selectedRoomId == roomId
    }
    fun save(change: () -> Boolean) {
        if (saving || !currentScope()) return
        saving = true
        scope.launch {
            try {
                error = !withContext(Dispatchers.IO) { change() }
            } finally { saving = false }
        }
    }
    fun mute(value: Boolean, period: MutePeriod? = null) {
        if (status == null || status == ChatSilence.Unavailable) return
        save { prefs.updateMute(account, roomId, value, period, ::currentScope) }
    }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MessengerAlertSwitch("Hide notification details", details == ChatAlertDetails.Hidden || details == ChatAlertDetails.Unavailable,
            !saving && details != null && details != ChatAlertDetails.Unavailable) { value ->
            save { prefs.setDetailsHidden(account, roomId, value, ::currentScope) }
        }
        Text(when (details) {
            null -> "Checking notification privacy…"
            ChatAlertDetails.Unavailable -> "Details are hidden because the saved setting could not be checked."
            ChatAlertDetails.Hidden -> "New message alerts show no name, text or reply button, even when this phone is unlocked."
            ChatAlertDetails.Inherit -> "This chat follows your Messenger settings. Turn this on to hide names, message text and quick replies for this chat only."
        }, color = VxMuted, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
        if (error) Text("Could not save this setting. Close and check again.")
        androidx.compose.material3.HorizontalDivider()
        val ready = !saving && status != null && status != ChatSilence.Unavailable
        Text(when (val state = status) {
            null -> "Checking alerts…"
            ChatSilence.Unavailable -> "Cannot read the setting. Alerts will stay silent until it can be checked."
            ChatSilence.Off -> "This conversation is unmuted."
            ChatSilence.Permanent -> "Muted until you turn alerts back on."
            is ChatSilence.Until -> "Muted until " + java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(state.end))
        })
        Text("Mute message and incoming call notifications for this chat on this phone. Timed mutes use the phone clock.")
        if (status != null && status != ChatSilence.Off && status != ChatSilence.Unavailable) {
            OutlinedButton(onClick = { mute(false) }, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text("Unmute") }
        }
        MutePeriod.entries.forEach { period ->
            OutlinedButton(onClick = { mute(true, period) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                Text("Mute for " + period.label)
            }
        }
        OutlinedButton(onClick = { mute(true) }, enabled = ready && status != ChatSilence.Permanent,
            modifier = Modifier.fillMaxWidth()) { Text("Mute until I turn it off") }
    }
}

@Composable
internal fun MessengerAlertSwitch(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = change)
        .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
