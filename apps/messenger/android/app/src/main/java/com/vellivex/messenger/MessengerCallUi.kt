package com.vellivex.messenger

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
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
internal fun MessengerCallControls(state: MessengerState, repository: MatrixRepository) {
    val room = state.selectedRoom ?: return
    if (room.isGroup) {
        MessengerGroupCallControls(state, repository)
        return
    }
    val self = state.userId ?: return
    val peer = room.peerId ?: return
    if (!state.canSend || state.connection != MessengerConnection.Synced) return

    val context = LocalContext.current
    val relay = remember(self) { MessengerCallRelay(context.applicationContext, self) }
    var active by remember(room.id, self) { mutableStateOf<MessengerCallInvite?>(null) }
    var proposed by remember(room.id, self) { mutableStateOf<MessengerCallInvite?>(null) }
    var waitingPermission by remember(room.id, self) { mutableStateOf<MessengerCallInvite?>(null) }
    var dismissed by remember(room.id, self) { mutableStateOf<List<String>>(emptyList()) }
    fun dismiss(id: String) { dismissed = (dismissed + id).takeLast(32) }
    var status by remember(room.id, self) { mutableStateOf<String?>(null) }
    var activeStun by remember(room.id, self) { mutableStateOf(false) }
    val incoming = state.messages.asReversed().firstNotNullOfOrNull { event ->
        event.callInvite?.takeIf { !event.own && event.sender == peer && it.callId !in dismissed && it.isCurrent(room.id, peer, self) }
    }
    LaunchedEffect(incoming?.callId, active?.callId) {
        if (incoming != null && active == null) {
            relay.awaitEndOfRing(incoming.callId, incoming.expiresAt) { true }
            dismiss(incoming.callId)
            if (proposed?.callId == incoming.callId) proposed = null
            if (waitingPermission?.callId == incoming.callId) waitingPermission = null
        }
    }
    fun required(invite: MessengerCallInvite) = if (invite.video)
        arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA) else arrayOf(Manifest.permission.RECORD_AUDIO)
    fun granted(invite: MessengerCallInvite) = required(invite).all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val invite = waitingPermission
        waitingPermission = null
        if (invite != null && granted(invite) && invite.isCurrent(room.id, invite.caller, invite.callee)) {
            if (invite.callee == self) dismiss(invite.callId)
            active = invite
        } else status = "The call needs microphone access. Video calls also need camera access."
    }

    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { status = null; proposed = newMessengerCallInvite(room.id,self,peer,false) }) { Text("Voice call") }
            TextButton(onClick = { status = null; proposed = newMessengerCallInvite(room.id,self,peer,true) }) { Text("Video call") }
        }
        if (incoming != null && active == null) {
            Text(if (incoming.video) "Incoming video call" else "Incoming voice call")
            Row {
                TextButton(onClick = {
                    (context.applicationContext as MessengerApplication).alertPreferences.silenceCall(self, room.id, incoming.expiresAt)
                    proposed = incoming
                    status = null
                }) { Text("Answer") }
                TextButton(onClick = {
                    (context.applicationContext as MessengerApplication).alertPreferences.silenceCall(self, room.id, incoming.expiresAt)
                    dismiss(incoming.callId)
                    finishRelay(relay, incoming.callId)
                }) { Text("Decline") }
            }
        }
        status?.let { Text(it) }
    }
    proposed?.let { invite ->
        var allowStun by remember(invite.callId) { mutableStateOf(false) }
        val caller = invite.caller == self
        val mode = if (invite.video) "video" else "voice"
        AlertDialog(onDismissRequest = { proposed = null },
            title = { Text(if (caller) "Start $mode call?" else "Answer $mode call?") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Call $peer directly. Each phone may see the other’s network address. Calling usually works on the same Wi-Fi. Keep this chat open during the call.")
                Row(Modifier.fillMaxWidth().toggleable(allowStun, role = Role.Checkbox) { allowStun = it },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = allowStun, onCheckedChange = null)
                    Text("Help connect across networks")
                }
                Text("If you turn this on, Cloudflare sees this phone’s public IP address and helps the phones find each other. Some mobile networks still need a media relay and cannot connect.")
            } },
            confirmButton = { TextButton(onClick = {
                proposed = null
                activeStun = allowStun
                if (!invite.isCurrent(room.id, invite.caller, invite.callee)) {
                    status = "This call invitation expired."
                } else if (granted(invite)) {
                    if (!caller) dismiss(invite.callId)
                    active = invite
                } else {
                    waitingPermission = invite
                    permissions.launch(required(invite))
                }
            }) { Text(if (caller) "Call" else "Answer call") } },
            dismissButton = { TextButton(onClick = { proposed = null }) { Text("Cancel") } })
    }
    active?.let { invite ->
        MessengerCallDialog(invite, self, peer, repository, relay, activeStun) { result ->
            active = null
            status = result
        }
    }
}

private fun finishRelay(relay: MessengerCallRelay, id: String) {
    // Best effort after the UI scope has closed. The server expires abandoned sessions itself.
    CoroutineScope(Dispatchers.IO).launch { runCatching { relay.end(id) } }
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
        try {
            lifecycle.withResumed {}
            check(invite.isCurrent(invite.roomId, invite.caller, invite.callee) && repository.checkCallPeer(invite.roomId, peer))
            withTimeout(10_000) { browser.ready.await() }
            if (caller) {
                // The relay exists before publishing the invitation; a missing service can't ring a contact.
                relayStarted = true
                withContext(Dispatchers.IO) { relay.create(invite) }
                check(repository.sendCallInvite(invite.roomId, invite))
                stage = "Waiting for $peer to answer…"
            } else {
                relayStarted = true
            }
            browser.start(caller, allowStun)
            if (!caller) {
                val accept = withTimeout(8000) { browser.outgoing.receive() }
                check(JSONObject(accept).getString("type") == "accept")
                val sealed = cipher.seal(accept)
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
                    check(repository.checkCallPeer(invite.roomId, peer))
                    nextTrustCheck = now + 12_000
                }
                while (true) {
                    val outgoing = browser.outgoing.tryReceive().getOrNull() ?: break
                    val sealed = cipher.seal(outgoing)
                    withContext(Dispatchers.IO) { relay.send(invite.callId, sealed) }
                }
                val response = withContext(Dispatchers.IO) { relay.poll(invite.callId, after) }
                if (response.getBoolean("ended")) { finish("Call ended."); break }
                val events = response.getJSONArray("events")
                require(events.length() <= 8)
                for (index in 0 until events.length()) {
                    val event = events.getJSONObject(index)
                    val seq = event.getInt("seq")
                    require(seq == after + 1)
                    val plain = cipher.open(event.getString("data"))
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
            if (error is kotlinx.coroutines.TimeoutCancellationException) finish("The call did not start in time.")
            else throw error
        } catch (_: Exception) {
            finish("The call ended or the private call service is unavailable.")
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
