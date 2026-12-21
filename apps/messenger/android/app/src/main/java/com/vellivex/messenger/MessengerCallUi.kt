package com.vellivex.messenger

import android.Manifest
import android.app.KeyguardManager
import android.os.PowerManager
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material3.Icon
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MessengerCallControls(state: MessengerState, start: (MessengerCallInvite) -> Unit) {
    val room = state.selectedRoom ?: return
    val self = state.userId ?: return
    val peer = room.peerId ?: return
    if (room.isGroup || !state.canSend || state.connection != MessengerConnection.Synced) return
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { start(newMessengerCallInvite(room.id, self, peer, false)) }) { Text("Voice call") }
        TextButton(onClick = { start(newMessengerCallInvite(room.id, self, peer, true)) }) { Text("Video call") }
    }
}

// A genuine notification tap survives rotation and App Lock, without persisting anything to disk.
internal class MessengerCallAnswerGesture : ViewModel() {
    var id by mutableStateOf<String?>(null)
    var link by mutableStateOf<MessengerCallLink?>(null)
}

// Bind the capture decision to this exact invitation, including while Android
// owns the permission prompt. A video invitation remains a video invitation on
// the wire even when this phone chooses only to receive the caller's picture.
internal class AcceptedCall(val invite: MessengerCallInvite, val allowStun: Boolean,
    val withoutCamera: Boolean = false) {
    init { require(!withoutCamera || invite.video) }

    val wantsCamera get() = invite.video && !withoutCamera
    fun permissions() = if (wantsCamera) {
        arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
    } else arrayOf(Manifest.permission.RECORD_AUDIO)
}

@Composable
internal fun MessengerCallHost(self: String, rooms: List<MessengerRoom>, repository: MatrixRepository, foreground: Boolean,
    outgoing: MessengerCallInvite?, clearOutgoing: () -> Unit, answerCallId: String?, clearAnswer: () -> Unit,
    onStatus: (String) -> Unit, restricted: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val calls = (context.applicationContext as MessengerApplication).calls
    val active = calls.current
    LaunchedEffect(calls.result, foreground) {
        val result = calls.result ?: return@LaunchedEffect
        if (foreground) { calls.result = null; onStatus(result) }
    }
    val incoming by repository.incomingCall.collectAsStateWithLifecycle()
    val settings = (context.applicationContext as MessengerApplication).alertPreferences
    val preferencesRevision by settings.revision.collectAsStateWithLifecycle()
    val relayOnly = remember(preferencesRevision) { settings.relayOnly }
    var waitingPermission by remember { mutableStateOf<AcceptedCall?>(null) }
    var accepted by remember { mutableStateOf<AcceptedCall?>(null) }
    var permissionMessage by remember(incoming?.callId) { mutableStateOf<String?>(null) }
    fun hasPermission(request: AcceptedCall) = request.permissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    fun deviceUnlocked() = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        context.getSystemService(PowerManager::class.java)?.isInteractive == true
    fun permitted(invite: MessengerCallInvite): Boolean {
        val app = context.applicationContext as MessengerApplication
        if (app.emergency.phase().blocksMessenger || !deviceUnlocked()) return false
        if (!restricted) return true
        return invite.callee == self && repository.incomingCall.value == invite &&
            settings.enabled.value && !settings.isMuted(self, invite.roomId) &&
            app.emergency.lock.allowCallAnswer && repository.state.value.permitsIncomingAnswer(invite)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val request = waitingPermission
        waitingPermission = null
        if (request != null) {
            if (hasPermission(request)) accepted = request else {
                val message = if (request.wantsCamera) "Video calling needs access to the microphone and camera."
                    else "Calling needs access to the microphone."
                if (request.invite.callee == self) permissionMessage = message else onStatus(message)
            }
        }
    }
    fun begin(invite: MessengerCallInvite, allowStun: Boolean, withoutCamera: Boolean = false) {
        if (!foreground || !permitted(invite) || calls.groupCallActive || active != null || accepted != null || waitingPermission != null) return
        val request = AcceptedCall(invite, allowStun, withoutCamera)
        if (hasPermission(request)) accepted = request else {
            waitingPermission = request
            permission.launch(request.permissions())
        }
    }
    LaunchedEffect(accepted, foreground) {
        val request = accepted ?: return@LaunchedEffect
        if (!foreground || !deviceUnlocked()) return@LaunchedEffect
        val invite = request.invite
        withContext(Dispatchers.Main.immediate) {
            if (!permitted(invite) || !hasPermission(request)) {
                onStatus("Couldn't answer. Check call permissions and try again.")
            } else if (calls.current != null || calls.groupCallActive) {
                if (invite.callee == self) repository.declineIncomingCall(invite.callId)
                clearOutgoing()
                onStatus("Another call is already in progress.")
            } else if (!invite.isCurrent(invite.roomId, invite.caller, invite.callee) ||
                (invite.callee == self && !repository.consumeIncomingCall(invite.callId))) {
                onStatus("This call has ended.")
            } else {
                clearOutgoing()
                calls.start(request, self)
            }
            accepted = null
        }
    }
    LaunchedEffect(answerCallId, incoming?.callId, foreground) {
        val id = answerCallId ?: return@LaunchedEffect
        if (!foreground || !deviceUnlocked()) return@LaunchedEffect
        clearAnswer()
        val invite = repository.incomingCall.value
        if (invite?.callId == id && invite.callee == self) begin(invite, settings.discoverNetworks)
    }
    LaunchedEffect(calls.groupCallActive, incoming?.callId) {
        val other = incoming ?: return@LaunchedEffect
        if (calls.groupCallActive) repository.declineIncomingCall(other.callId)
    }

    val ring = incoming?.takeIf { it.callee == self && !calls.groupCallActive && active == null &&
        accepted == null && waitingPermission == null && (!restricted || (settings.enabled.value &&
        !settings.isMuted(self, it.roomId) && repository.state.value.permitsIncomingAnswer(it))) }
    val muted = remember(ring?.roomId, preferencesRevision) { ring?.let { settings.isMuted(self, it.roomId) } ?: true }
    MessengerIncomingRingtone(ring?.callId?.takeIf { foreground && !muted && !restricted })
    if (ring != null && foreground) {
        var discover by remember(ring.callId, relayOnly) { mutableStateOf(settings.discoverNetworks) }
        val callerName = rooms.firstOrNull { it.id == ring.roomId && it.peerId == ring.caller }?.title
        MessengerIncomingCallDialog(ring, callerName, discover, relayOnly, restricted, onDiscovery = { discover = it }, message = permissionMessage,
            answer = { begin(ring, discover) },
            answerWithoutCamera = { begin(ring, discover, withoutCamera = true) }, decline = {
                scope.launch { repository.declineIncomingCall(ring.callId) }
            })
    } else if (!restricted && outgoing != null && foreground && !calls.groupCallActive && active == null && accepted == null && waitingPermission == null) {
        var discover by remember(outgoing.callId, relayOnly) { mutableStateOf(settings.discoverNetworks) }
        var retry by remember(outgoing.callId) { mutableStateOf(0) }
        val relay = checkCallRelay(self, relayOnly, retry)
        AlertDialog(onDismissRequest = clearOutgoing,
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(if (outgoing.video) "Start video call?" else "Start voice call?") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Call ${outgoing.callee}?")
                Text(if (outgoing.video) "Calling turns on your microphone and camera." else "Calling turns on your microphone.")
                if (relayOnly) CallRelayNotice(relay) { retry++ }
                else {
                    Text("Each phone may see the other’s network address.")
                    CallNetworkDiscovery(discover) { discover = it }
                }
            } },
            confirmButton = { TextButton(enabled = !relayOnly || relay == true, onClick = {
                clearOutgoing()
                begin(outgoing, discover)
            }) { Text("Call") } },
            dismissButton = { TextButton(onClick = clearOutgoing) { Text("Cancel") } })
    }

    if (active != null && active.self == self && foreground &&
        (!restricted || (active.invite.callee == self && deviceUnlocked()))) MessengerCallDialog(active, restricted)
}

// Only keep a boolean in the open dialog. The call must still fetch and enforce its own configuration.
@Composable
internal fun checkCallRelay(self: String, enabled: Boolean, retry: Int): Boolean? {
    if (!enabled) return null
    val app = LocalContext.current.applicationContext
    var offered by remember(self, retry) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(self, retry) {
        offered = withContext(Dispatchers.IO) { MessengerCallRelay(app, self).mediaRelay() != null }
    }
    return offered
}

internal fun relayCheckText(offered: Boolean?) = when (offered) {
    true -> "Relay settings available. The connection is checked during the call."
    false -> "No usable relay settings. Relay-only calls cannot start."
    null -> "Checking relay settings…"
}

@Composable
internal fun CallRelayNotice(offered: Boolean?, retry: () -> Unit) {
    Text("Relay only. The relay sees your network address. There is no fallback to a direct connection.",
        style = MaterialTheme.typography.bodySmall)
    Text(relayCheckText(offered), style = MaterialTheme.typography.bodySmall)
    if (offered == false) TextButton(onClick = retry) { Text("Check relay again") }
}

internal fun callTimeLabel(start: Long, now: Long): String {
    val seconds = (now - start).coerceAtLeast(0) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

@Composable
internal fun CallTimer(start: Long) {
    var now by remember(start) { mutableStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(start) {
        while (true) {
            delay(1000)
            now = android.os.SystemClock.elapsedRealtime()
        }
    }
    Text(callTimeLabel(start, now), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun CallNetworkDiscovery(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = enabled, onCheckedChange = null)
        Text("Help connect across networks")
    }
    if (!enabled) Text("On different networks? Select this on both phones for this call. To include notification answers, turn it on in Calls.",
        style = MaterialTheme.typography.bodySmall)
    if (enabled) Text("Cloudflare sees your IP address for connection discovery. If needed and available, the Messenger relay can see your IP address and forward encrypted call traffic.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun MessengerIncomingCallDialog(invite: MessengerCallInvite, callerName: String?, discover: Boolean, relayOnly: Boolean, restricted: Boolean, onDiscovery: (Boolean) -> Unit,
    message: String?, answer: () -> Unit, answerWithoutCamera: () -> Unit, decline: () -> Unit) {
    var retry by remember(invite.callId) { mutableStateOf(0) }
    val relay = checkCallRelay(invite.callee, relayOnly, retry)
    AlertDialog(onDismissRequest = decline, modifier = Modifier.testTag("incoming_call"),
        properties = DialogProperties(dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (invite.video) "Incoming video call" else "Incoming voice call") },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (restricted) Text("Verified caller · Chats stay locked")
            else {
                Text(callerName?.takeIf { it.isNotBlank() } ?: invite.caller, style = MaterialTheme.typography.titleLarge)
                if (!callerName.isNullOrBlank() && callerName != invite.caller) Text(invite.caller, style = MaterialTheme.typography.bodyMedium)
            }
            if (invite.video) {
                Text("Answer turns on your microphone and camera. You can also see the caller while keeping your camera off for this call.")
                OutlinedButton(onClick = answerWithoutCamera, enabled = !relayOnly || relay == true,
                    modifier = Modifier.fillMaxWidth().testTag("incoming_call_audio_answer")) {
                    Text("Answer without camera")
                }
            } else Text("Answering turns on your microphone.")
            if (relayOnly) CallRelayNotice(relay) { retry++ }
            else {
                Text("Direct calls can reveal your network address to this verified contact.",
                    style = MaterialTheme.typography.bodySmall)
                CallNetworkDiscovery(discover, onDiscovery)
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { Button(enabled = !relayOnly || relay == true, onClick = answer, modifier = Modifier.testTag("incoming_call_answer")) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Call, contentDescription = null)
                Text("Answer")
            }
        } },
        dismissButton = { OutlinedButton(onClick = decline, modifier = Modifier.testTag("incoming_call_decline")) { Text("Decline") } })
}

@Composable
private fun MessengerCallDialog(call: MessengerActiveCall, restricted: Boolean) {
    AlertDialog(
        onDismissRequest = { call.end() },
        properties = DialogProperties(dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (call.invite.video) "Video call" else "Voice call") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (restricted) "Chats stay locked" else call.peer)
            Text(if (call.relayOnly) "${call.stage} · Relay only" else call.stage)
            if (call.withoutCamera) Text("Your camera stays off for this call.", style = MaterialTheme.typography.bodySmall)
            call.cameraMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            AndroidView(factory = { call.browser.attach(it) }, onRelease = { it.removeAllViews() },
                modifier = Modifier.fillMaxWidth().height(if (call.invite.video) 210.dp else 1.dp))
            // Capture can continue during a short network interruption. Keep stop controls
            // available, but wait for a connection before permitting either input to restart.
            if (call.connectedAt != null) Row {
                TextButton(onClick = call::toggleMute, enabled = call.connected || !call.muted) {
                    Text(if (call.muted) "Unmute" else "Mute")
                }
                if (call.invite.video && !call.withoutCamera) TextButton(onClick = call::toggleCamera, enabled = call.connected || call.camera) {
                    Text(if (call.camera) "Camera off" else "Camera on")
                }
                if (call.connected && call.invite.video && call.camera) TextButton(onClick = call::switchCamera) { Text("Flip") }
            }
            call.connectedAt?.let { CallTimer(it) }
            if (call.connected && android.os.Build.VERSION.SDK_INT >= 31) CallAudioOutput(call.output) { call.connected }
            if (call.connected && !restricted) CallGestures(call.browser.events, listOf(call.peer), call.browser::gesture)
        } },
        confirmButton = { TextButton(onClick = call::end) { Text("End call") } },
    )
}
