package com.vellivex.messenger

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private data class GroupCallRequest(val video: Boolean, val invitation: MessengerGroupCallEvent? = null)
private data class GroupCallConsent(val request: GroupCallRequest, val allowStun: Boolean)

@Composable
internal fun MessengerGroupCallControls(state: MessengerState, repository: MatrixRepository) {
    val room = state.selectedRoom ?: return
    val self = state.userId ?: return
    if (!state.canSend || !room.isGroup || room.members.size != 3 ||
        room.members.any { !it.verified || it.membership != MessengerMembership.Joined || it.membershipEvent == null }) return
    val context = LocalContext.current
    val relay = remember(self) { MessengerGroupCallTransport(context.applicationContext, self) }
    var available by remember(room.id, self) { mutableStateOf(false) }
    LaunchedEffect(room.id, relay) { available = withContext(Dispatchers.IO) { relay.available() } }
    if (!available) return

    var proposed by remember(room.id, self) { mutableStateOf<GroupCallRequest?>(null) }
    var pending by remember(room.id, self) { mutableStateOf<GroupCallConsent?>(null) }
    var active by remember(room.id, self) { mutableStateOf<GroupCallConsent?>(null) }
    var status by remember(room.id, self) { mutableStateOf<String?>(null) }
    var dismissed by remember(room.id, self) { mutableStateOf<List<String>>(emptyList()) }
    fun dismiss(id: String) { dismissed = (dismissed + id).takeLast(16) }
    val incoming = state.messages.asReversed().firstNotNullOfOrNull { message ->
        message.groupCallEvent?.takeIf { event -> !message.own && event.isInvitation && event.sender != self &&
            event.call.id !in dismissed && event.call.current() && event.call.binding.matches(room) }
    }
    LaunchedEffect(incoming?.call?.id) {
        if (incoming != null) {
            delay((incoming.call.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
            dismiss(incoming.call.id)
        }
    }
    fun permissions(video: Boolean) = if (video) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        else arrayOf(Manifest.permission.RECORD_AUDIO)
    fun granted(request: GroupCallRequest) = permissions(request.video).all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    fun activate(consent: GroupCallConsent) {
        val invite = consent.request.invitation
        if (invite != null && (!invite.call.current() || !invite.call.binding.matches(room))) {
            status = "This group call invitation expired."
        } else {
            if (invite != null) dismiss(invite.call.id)
            active = consent
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val consent = pending
        pending = null
        if (consent != null && granted(consent.request)) activate(consent)
        else status = "Allow microphone access to join. Video calls also need camera access."
    }
    Column {
        if (incoming != null && active == null) {
            Text("${incoming.sender} invited you to a group ${if (incoming.call.video) "video" else "voice"} call.")
            Row {
                TextButton(onClick = {
                    (context.applicationContext as MessengerApplication).alertPreferences.silenceCall(self, room.id, incoming.call.expiresAt)
                    status = null
                    proposed = GroupCallRequest(incoming.call.video, incoming)
                }) { Text("Answer") }
                TextButton(onClick = {
                    (context.applicationContext as MessengerApplication).alertPreferences.silenceCall(self, room.id, incoming.call.expiresAt)
                    dismiss(incoming.call.id)
                    CoroutineScope(Dispatchers.IO).launch { runCatching { relay.end(incoming.call.id) } }
                }) { Text("Decline") }
            }
        } else if (active == null) {
            Row {
                TextButton(onClick = { status = null; proposed = GroupCallRequest(false) }) { Text("Group voice call") }
                TextButton(onClick = { status = null; proposed = GroupCallRequest(true) }) { Text("Group video call") }
            }
        }
        status?.let { Text(it) }
    }
    proposed?.let { request ->
        var allowStun by remember(request) { mutableStateOf(false) }
        val mode = if (request.video) "video" else "voice"
        val verb = if (request.invitation == null) "Start" else "Answer"
        AlertDialog(onDismissRequest = { proposed = null }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("$verb group $mode call?") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(room.members.filter { it.userId != self }.joinToString("\n") { it.userId })
                Text("${if (request.video) "Your microphone and camera turn on" else "Your microphone turns on"} once all three people accept. Keep the group chat open. Each phone can see the other phones’ network addresses.")
                Row(Modifier.fillMaxWidth().toggleable(allowStun, role = Role.Checkbox) { allowStun = it },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = allowStun, onCheckedChange = null)
                    Text("Help connect across networks")
                }
                Text("If you turn this on, Cloudflare sees this phone’s public IP address. Calls usually work on the same Wi-Fi. Some mobile networks require a media relay and cannot connect.")
            } }, confirmButton = { TextButton(onClick = {
                proposed = null
                val consent = GroupCallConsent(request, allowStun)
                if (granted(request)) activate(consent) else {
                    pending = consent
                    launcher.launch(permissions(request.video))
                }
            }) { Text("$verb call") } },
            dismissButton = { TextButton(onClick = { proposed = null }) { Text("Cancel") } })
    }
    active?.let { consent -> GroupCallDialog(room, self, consent, repository, relay) { result ->
        active = null
        status = result
    } }
}

@Composable
private fun GroupCallDialog(room: MessengerRoom, self: String, consent: GroupCallConsent,
    repository: MatrixRepository, relay: MessengerGroupCallTransport, onFinish: (String) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val video = consent.request.video
    var stage by remember(consent) { mutableStateOf("Checking the three verified members…") }
    var completed by remember(consent) { mutableStateOf(false) }
    var started by remember(consent) { mutableStateOf(false) }
    var muted by remember(consent) { mutableStateOf(false) }
    var camera by remember(consent) { mutableStateOf(video) }
    fun finish(reason: String) {
        if (!completed) {
            completed = true
            onFinish(reason)
        }
    }
    val browser = remember(consent) { MessengerGroupCallWebView(video, { connection ->
        started = true
        stage = if (connection == "connected") "Connected to both members" else "Connecting the three phones…"
    }, { finish("The group call ended. Check the phone permissions and try the same Wi-Fi network.") }) }
    DisposableEffect(browser) { onDispose { browser.close() } }
    LifecycleResumeEffect(browser) { onPauseOrDispose { browser.close(); finish("Group call ended.") } }
    LaunchedEffect(browser) {
        try {
            lifecycle.withResumed {}
            runMessengerGroupCall(self, room.id, consent.request.invitation, video, consent.allowStun, repository, relay, browser) {
                stage = if (it < 3) "Waiting for answers · $it of 3 verified" else "Connecting the three phones…"
            }
        } catch (_: TimeoutCancellationException) {
            finish("The group call timed out.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            finish("The group call ended or a verified member is unavailable.")
        }
    }
    AlertDialog(onDismissRequest = { browser.close(); finish("Group call ended.") },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (video) "Group video call" else "Group voice call") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(room.members.filter { it.userId != self }.joinToString("\n") { it.userId })
            Text(stage)
            AndroidView(factory = browser::create, modifier = Modifier.fillMaxWidth().height(if (video) 205.dp else 2.dp))
            if (started) Row {
                TextButton(onClick = { muted = !muted; browser.command("mute", JSONObject().put("value", muted)) }) {
                    Text(if (muted) "Unmute" else "Mute")
                }
                if (video) TextButton(onClick = { camera = !camera; browser.command("camera", JSONObject().put("value", camera)) }) {
                    Text(if (camera) "Camera off" else "Camera on")
                }
            }
        } }, confirmButton = { TextButton(onClick = { browser.close(); finish("Group call ended.") }) { Text("End call") } })
}
