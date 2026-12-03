package com.vellivex.messenger

import android.Manifest
import android.app.KeyguardManager
import android.os.PowerManager
import android.content.pm.PackageManager
import android.os.SystemClock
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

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
}

private data class AcceptedCall(val invite: MessengerCallInvite, val allowStun: Boolean)

private fun callPermissions(invite: MessengerCallInvite) = if (invite.video) {
    arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
} else arrayOf(Manifest.permission.RECORD_AUDIO)

@Composable
internal fun MessengerCallHost(self: String, rooms: List<MessengerRoom>, repository: MatrixRepository, foreground: Boolean,
    outgoing: MessengerCallInvite?, clearOutgoing: () -> Unit, answerCallId: String?, clearAnswer: () -> Unit,
    onStatus: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val relay = remember(self) { MessengerCallRelay(context.applicationContext, self) }
    val incoming by repository.incomingCall.collectAsStateWithLifecycle()
    val settings = (context.applicationContext as MessengerApplication).alertPreferences
    val preferencesRevision by settings.revision.collectAsStateWithLifecycle()
    var active by remember { mutableStateOf<AcceptedCall?>(null) }
    var waitingPermission by remember { mutableStateOf<AcceptedCall?>(null) }
    var accepted by remember { mutableStateOf<AcceptedCall?>(null) }
    var permissionMessage by remember(incoming?.callId) { mutableStateOf<String?>(null) }
    fun hasPermission(invite: MessengerCallInvite) = callPermissions(invite).all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    fun deviceUnlocked() = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        context.getSystemService(PowerManager::class.java)?.isInteractive == true
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val request = waitingPermission
        waitingPermission = null
        if (request != null) {
            if (hasPermission(request.invite)) accepted = request else {
                val message = if (request.invite.video) "Video calling needs access to the microphone and camera."
                    else "Voice calling needs access to the microphone."
                if (request.invite.callee == self) permissionMessage = message else onStatus(message)
            }
        }
    }
    fun begin(invite: MessengerCallInvite, allowStun: Boolean) {
        if (!foreground || !deviceUnlocked() || active != null || accepted != null || waitingPermission != null) return
        val request = AcceptedCall(invite, allowStun)
        if (hasPermission(invite)) accepted = request else {
            waitingPermission = request
            permission.launch(callPermissions(invite))
        }
    }
    LaunchedEffect(accepted, foreground) {
        val request = accepted ?: return@LaunchedEffect
        if (!foreground || !deviceUnlocked()) return@LaunchedEffect
        accepted = null
        val invite = request.invite
        if (!invite.isCurrent(invite.roomId, invite.caller, invite.callee) ||
            (invite.callee == self && !repository.consumeIncomingCall(invite.callId))) {
            onStatus("This call has ended.")
        } else {
            clearOutgoing()
            active = request
        }
    }
    LaunchedEffect(answerCallId, incoming?.callId, foreground) {
        val id = answerCallId ?: return@LaunchedEffect
        if (!foreground || !deviceUnlocked()) return@LaunchedEffect
        clearAnswer()
        val invite = repository.incomingCall.value
        if (invite?.callId == id && invite.callee == self) begin(invite, false)
    }
    LaunchedEffect(active?.invite?.callId, incoming?.callId) {
        val other = incoming ?: return@LaunchedEffect
        if (active != null && active?.invite?.callId != other.callId) repository.declineIncomingCall(other.callId)
    }

    val ring = incoming?.takeIf { it.callee == self && active == null && accepted == null && waitingPermission == null }
    val muted = remember(ring?.roomId, preferencesRevision) { ring?.let { settings.isMuted(self, it.roomId) } ?: true }
    MessengerIncomingRingtone(ring?.callId?.takeIf { foreground && !muted })
    if (ring != null && foreground) {
        var discover by remember(ring.callId) { mutableStateOf(false) }
        val callerName = rooms.firstOrNull { it.id == ring.roomId && it.peerId == ring.caller }?.title
        MessengerIncomingCallDialog(ring, callerName, discover, onDiscovery = { discover = it }, message = permissionMessage,
            answer = { begin(ring, discover) }, decline = {
                scope.launch { repository.declineIncomingCall(ring.callId) }
            })
    } else if (outgoing != null && foreground && active == null && accepted == null && waitingPermission == null) {
        var discover by remember(outgoing.callId) { mutableStateOf(false) }
        AlertDialog(onDismissRequest = clearOutgoing,
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(if (outgoing.video) "Start video call?" else "Start voice call?") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Call ${outgoing.callee} directly. Each phone may see the other’s network address.")
                CallNetworkDiscovery(discover) { discover = it }
            } },
            confirmButton = { TextButton(onClick = {
                clearOutgoing()
                begin(outgoing, discover)
            }) { Text("Call") } },
            dismissButton = { TextButton(onClick = clearOutgoing) { Text("Cancel") } })
    }

    active?.let { call ->
        val peer = if (self == call.invite.caller) call.invite.callee else call.invite.caller
        MessengerCallDialog(call.invite, self, peer, repository, relay, call.allowStun) { result ->
            active = null
            onStatus(result)
        }
    }
}

@Composable
private fun CallNetworkDiscovery(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = enabled, onCheckedChange = null)
        Text("Help connect across networks")
    }
    if (enabled) Text("Cloudflare will see your public IP address to help the phones connect.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun MessengerIncomingCallDialog(invite: MessengerCallInvite, callerName: String?, discover: Boolean, onDiscovery: (Boolean) -> Unit,
    message: String?, answer: () -> Unit, decline: () -> Unit) {
    AlertDialog(onDismissRequest = decline, modifier = Modifier.testTag("incoming_call"),
        properties = DialogProperties(dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (invite.video) "Incoming video call" else "Incoming voice call") },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(callerName?.takeIf { it.isNotBlank() } ?: invite.caller, style = MaterialTheme.typography.titleLarge)
            if (!callerName.isNullOrBlank() && callerName != invite.caller) Text(invite.caller, style = MaterialTheme.typography.bodyMedium)
            Text("Direct calls can reveal your network address to this verified contact.",
                style = MaterialTheme.typography.bodySmall)
            CallNetworkDiscovery(discover, onDiscovery)
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { Button(onClick = answer, modifier = Modifier.testTag("incoming_call_answer")) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Call, contentDescription = null)
                Text("Answer")
            }
        } },
        dismissButton = { OutlinedButton(onClick = decline, modifier = Modifier.testTag("incoming_call_decline")) { Text("Decline") } })
}

private fun finishRelay(relay: MessengerCallRelay, id: String) {
    // Best effort after the UI scope has closed. The server expires abandoned sessions itself.
    CoroutineScope(Dispatchers.IO).launch { runCatching { relay.end(id) } }
}

private enum class CallStep(val failureMessage: String) {
    VerifyPeer("Check that this contact is still verified and both phones are online."),
    StartMedia("Couldn’t start the call. Check microphone, camera and Android System WebView access."),
    CreateSession("Couldn’t open the private call service. Try again in a moment."),
    Invite("Couldn’t send the call invitation. Check your connection and try again."),
    SendSignal("Couldn’t send the call setup to the other phone. Check your connection."),
    ReadSignals("Couldn’t receive the call setup from the private call service. Check your connection."),
    OpenSignal("Couldn’t verify the other phone’s call setup. End the call and try again."),
    SealSignal("Couldn’t prepare a secure call. End the call and try again."),
    ApplySignal("The other phone’s call setup isn’t supported. Check that both phones are up to date."),
}

// Enabled only by a debug instrumentation test. Nothing is written to disk or emitted in a release.
internal object MessengerCallTestDiagnostics {
    @Volatile var observer: ((String) -> Unit)? = null
}

private fun reportCallFailure(step: CallStep, error: Exception) {
    if (!BuildConfig.DEBUG) return
    val observer = MessengerCallTestDiagnostics.observer ?: return
    val location = if (error is MessengerCallRelay.RelayError) {
        "http=${error.status}"
    } else {
        val frame = error.stackTrace.firstOrNull { it.className.startsWith("com.vellivex.messenger.") }
        if (frame != null) "at=${frame.className.substringAfterLast('.')}.${frame.methodName}:${frame.lineNumber}" else ""
    }
    observer("step=${step.name} error=${error.javaClass.simpleName} $location".trimEnd())
}

@Composable
private fun MessengerCallDialog(invite: MessengerCallInvite, self: String, peer: String, repository: MatrixRepository,
    relay: MessengerCallRelay, allowStun: Boolean, onFinish: (String) -> Unit) {
    val caller = invite.caller == self
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var stage by remember(invite) { mutableStateOf(if (caller) "Opening call…" else "Answering…") }
    var connected by remember(invite) { mutableStateOf(false) }
    var muted by remember(invite) { mutableStateOf(false) }
    var camera by remember(invite) { mutableStateOf(invite.video) }
    var completed by remember(invite) { mutableStateOf(false) }
    var relayStarted by remember(invite) { mutableStateOf(false) }
    fun finish(result: String) {
        if (!completed) {
            completed = true
            onFinish(result)
        }
    }
    val browser = remember(invite) {
        MessengerCallWebView(invite.video, { value ->
            connected = value == "connected"
            stage = when (value) { "connected" -> "Connected"; "reconnecting" -> "Reconnecting…"; else -> "Connecting…" }
        }, { reason ->
            finish(if (reason == "route") "Couldn’t connect the phones directly. Try the same Wi-Fi network."
                else "Couldn’t start the call. Check microphone, camera and Android System WebView access.")
        })
    }
    DisposableEffect(browser) {
        onDispose {
            browser.close()
            if (relayStarted) finishRelay(relay, invite.callId)
        }
    }
    LifecycleResumeEffect(browser) {
        onPauseOrDispose {
            browser.close()
            finish("Call ended.")
        }
    }
    LaunchedEffect(browser) {
        val cipher = MessengerCallCipher(invite, self)
        var step = CallStep.VerifyPeer
        try {
            lifecycle.withResumed {}
            check(invite.isCurrent(invite.roomId, invite.caller, invite.callee) && repository.checkCallPeer(invite.roomId, peer))
            step = CallStep.StartMedia
            withTimeout(10_000) { browser.ready.await() }
            if (caller) {
                // The relay exists before publishing the invitation; a missing service can't ring a contact.
                relayStarted = true
                step = CallStep.CreateSession
                withContext(Dispatchers.IO) { relay.create(invite) }
                step = CallStep.Invite
                check(repository.sendCallInvite(invite.roomId, invite))
                stage = "Waiting for $peer to answer…"
            } else {
                relayStarted = true
            }
            step = CallStep.StartMedia
            browser.start(caller, allowStun)
            if (!caller) {
                val accept = withTimeout(8000) { browser.outgoing.receive() }
                check(JSONObject(accept).getString("type") == "accept")
                step = CallStep.SealSignal
                val sealed = cipher.seal(accept)
                step = CallStep.SendSignal
                withContext(Dispatchers.IO) { relay.send(invite.callId, sealed) }
            }
            var after = 0
            val started = SystemClock.elapsedRealtime()
            var nextTrustCheck = started + 12_000
            var answered = !caller
            while (!completed) {
                val now = SystemClock.elapsedRealtime()
                if (now - started > 3_600_000L || (!answered && System.currentTimeMillis() >= invite.expiresAt)) {
                    finish(if (answered) "Call ended." else "No answer.")
                    break
                }
                if (now >= nextTrustCheck) {
                    step = CallStep.VerifyPeer
                    check(repository.checkCallPeer(invite.roomId, peer))
                    nextTrustCheck = now + 12_000
                }
                while (true) {
                    val outgoing = browser.outgoing.tryReceive().getOrNull() ?: break
                    step = CallStep.SealSignal
                    val sealed = cipher.seal(outgoing)
                    step = CallStep.SendSignal
                    withContext(Dispatchers.IO) { relay.send(invite.callId, sealed) }
                }
                step = CallStep.ReadSignals
                val response = withContext(Dispatchers.IO) { relay.poll(invite.callId, after) }
                step = CallStep.OpenSignal
                if (response.getBoolean("ended")) { finish("Call ended."); break }
                val events = response.getJSONArray("events")
                require(events.length() <= 8)
                for (index in 0 until events.length()) {
                    step = CallStep.OpenSignal
                    val event = events.getJSONObject(index)
                    val seq = event.getInt("seq")
                    require(seq == after + 1)
                    val plain = cipher.open(event.getString("data"))
                    step = CallStep.ApplySignal
                    val type = JSONObject(plain).getString("type")
                    require(if (caller) type == "accept" || type == "answer" else type == "offer")
                    if (type == "accept") answered = true
                    browser.receive(plain)
                    after = seq
                }
                if (!connected && answered && now - started >= CALL_INVITE_LIFETIME + 40_000) {
                    finish("Couldn’t connect the phones directly. Try the same Wi-Fi network.")
                    break
                }
                delay(if (connected) 3000 else 700)
            }
        } catch (error: CancellationException) {
            if (error !is kotlinx.coroutines.TimeoutCancellationException) throw error
            reportCallFailure(step, error)
            finish(step.failureMessage)
        } catch (error: Exception) {
            reportCallFailure(step, error)
            finish(step.failureMessage)
        } finally { cipher.close() }
    }

    AlertDialog(
        onDismissRequest = { finish("Call ended.") },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (invite.video) "Video call" else "Voice call") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(peer)
            Text(stage)
            AndroidView(factory = { browser.create(it) },
                modifier = Modifier.fillMaxWidth().height(if (invite.video) 210.dp else 1.dp))
            if (connected) Row {
                TextButton(onClick = { muted = !muted; browser.mute(muted) }) { Text(if (muted) "Unmute" else "Mute") }
                if (invite.video) TextButton(onClick = { camera = !camera; browser.camera(camera) }) {
                    Text(if (camera) "Camera off" else "Camera on")
                }
            }
        } },
        confirmButton = { TextButton(onClick = { finish("Call ended.") }) { Text("End call") } },
    )
}
