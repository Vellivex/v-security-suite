package com.vellivex.messenger

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

@Composable
internal fun ConferenceTools(
    session: MessengerConferenceSession,
    room: MessengerRoom,
    video: Boolean,
    available: () -> Boolean,
    joined: () -> Unit,
) {
    val activity = session.activity
    val state by activity.state.collectAsState()
    val capture by session.media.state.collectAsState()
    val mediaFailures by session.mediaDeliveryFailures.collectAsState()
    val self = session.ownId
    var joinedAt by remember(session) { mutableStateOf<Long?>(null) }
    if (self !in state.participants) {
        if (state.checkingAdmission || state.checkingSeat) Text(
            when {
                state.checkingAdmission -> "Checking conference access…"
                joinedAt == null -> "Joining the conference…"
                else -> "Checking who’s still in the call…"
            },
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        return
    }
    LaunchedEffect(session) {
        if (joinedAt == null) {
            joinedAt = android.os.SystemClock.elapsedRealtime()
            joined()
        }
    }
    var attendance by remember(session) { mutableStateOf(false) }
    val labels = remember(room.members) { room.members.associate { it.userId to it.label } }
    fun name(user: String) = if (user == self) "You" else labels[user]?.takeIf { it.isNotBlank() } ?: user

    val notice = state.notice
    if (state.participants.any { it in mediaFailures }) {
        Text("Some members couldn’t receive your encrypted media. Ask them to update Messenger and rejoin.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall)
    }
    if (notice != null || state.hands.isNotEmpty() || state.reactions.isNotEmpty()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .semantics { liveRegion = LiveRegionMode.Polite }) {
            if (notice != null) Text(notice, style = MaterialTheme.typography.bodySmall)
            for (user in state.hands) {
                Text("✋ " + name(user), Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall)
            }
            for ((user, symbol) in state.reactions) {
                Text(name(user) + " " + symbol, Modifier.padding(horizontal = 6.dp),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { attendance = true }) { Text("People · ${state.participants.size}/$CONFERENCE_LIMIT") }
        capture?.let { current ->
            TextButton(enabled = !current.pending, onClick = {
                if (available()) session.media.toggle(camera = false)
            }) { Text(if (current.audio) "Mute" else "Unmute") }
            if (video) TextButton(enabled = !current.pending, onClick = {
                if (available()) session.media.toggle(camera = true)
            }) { Text(if (current.video) "Camera off" else "Camera on") }
        }
        joinedAt?.let { CallTimer(it) }
        if (Build.VERSION.SDK_INT >= 31) CallAudioOutput(available = available)
    }
    if (state.participants.size > 1) {
        val raised = self in state.hands
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            TextButton(enabled = !state.busy, onClick = {
                if (available()) activity.request(if (raised) "down" else "up")
            }) { Text(if (raised) "Lower hand" else "Raise hand") }
            for ((code, emoji) in callEmoji) {
                TextButton(enabled = !state.busy, onClick = { if (available()) activity.request(code) },
                    modifier = Modifier.semantics { contentDescription = "React with $code" }) { Text(emoji) }
            }
        }
    }
    if (attendance) AlertDialog(
        onDismissRequest = { attendance = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("In this call · ${state.participants.size}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Raised hands appear first and lower after 45 seconds. Reactions appear briefly on updated phones.",
                    style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    if (available()) activity.showReactions(!state.showReactions)
                }) { Text(if (state.showReactions) "Hide reactions for me" else "Show reactions for me") }
                if (video) Text("Use the camera switch on your own tile to flip between available cameras.",
                    style = MaterialTheme.typography.bodySmall)
                for (user in (state.hands + state.participants).distinct()) {
                    val hand = if (user in state.hands) "✋ " else ""
                    Text(hand + name(user), Modifier.padding(top = 10.dp))
                    if (user != name(user)) Text(user, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = { attendance = false }) { Text("Done") } },
    )
}

@RequiresApi(31)
private fun routeName(device: AudioDeviceInfo): String = when (device.type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth headset"
    AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth speaker"
    AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing aid"
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headset"
    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB audio"
    else -> "Audio device"
}

// Direct calls can outlive their dialog. Their foreground service owns the route until hang-up.
internal class CallAudioSelection {
    var selected by mutableStateOf(false)
        private set

    @RequiresApi(31)
    fun select(manager: AudioManager, device: AudioDeviceInfo): Boolean = runCatching {
        val current = manager.availableCommunicationDevices.firstOrNull { it.id == device.id && it.type == device.type }
        (current != null && manager.setCommunicationDevice(current)).also { if (it) selected = true }
    }.getOrDefault(false)

    @RequiresApi(31)
    fun clear(manager: AudioManager?): Boolean = runCatching {
        if (selected) requireNotNull(manager).clearCommunicationDevice()
        selected = false
    }.isSuccess
}

/** Only routes this app's communications audio. Never change the system microphone or save a route. */
@RequiresApi(31)
@Composable
internal fun CallAudioOutput(persistent: CallAudioSelection? = null, available: () -> Boolean) {
    val manager = LocalContext.current.getSystemService(AudioManager::class.java) ?: return
    var open by remember { mutableStateOf(false) }
    val route = persistent ?: remember { CallAudioSelection() }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(manager, route) {
        onDispose { if (persistent == null) route.clear(manager) }
    }
    TextButton(onClick = { failed = false; open = true }) { Text("Audio output") }
    if (!open) return
    var devices by remember(manager) { mutableStateOf(emptyList<AudioDeviceInfo>()) }
    var active by remember(manager) { mutableStateOf<Int?>(null) }
    LaunchedEffect(manager) {
        while (true) {
            devices = runCatching { manager.availableCommunicationDevices }.getOrDefault(emptyList())
            active = runCatching { manager.communicationDevice?.id }.getOrNull()
            kotlinx.coroutines.delay(1_000)
        }
    }
    AlertDialog(onDismissRequest = { open = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Audio output") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (devices.isEmpty() || failed) Text("This output is unavailable. Check your connected devices.")
                if (route.selected) TextButton(onClick = {
                    if (available()) {
                        failed = !route.clear(manager)
                        if (!failed) open = false
                    }
                }) { Text("Use system default") }
                for (device in devices) {
                    TextButton(onClick = {
                        if (available()) {
                            if (route.select(manager, device)) open = false else failed = true
                        }
                    }) { Text(routeName(device) + if (device.id == active) " · Current" else "") }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Done") } },
    )
}
