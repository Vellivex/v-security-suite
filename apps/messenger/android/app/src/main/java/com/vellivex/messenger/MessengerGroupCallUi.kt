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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

private data class GroupCallRequest(val room: MessengerRoom, val video: Boolean, val invitation: MessengerGroupCallEvent? = null)
private data class GroupCallConsent(val request: GroupCallRequest, val allowStun: Boolean, val relayOnly: Boolean)

@Composable
internal fun MessengerGroupCallControls(state: MessengerState, start: (Boolean) -> Unit) {
    val room = state.selectedRoom ?: return
    val self = state.userId ?: return
    if (!state.canSend || !room.isGroup || room.members.size != 3 ||
        room.members.any { !it.verified || it.membership != MessengerMembership.Joined || it.membershipEvent == null }) return
    val context = LocalContext.current
    val relay = remember(self) { MessengerGroupCallTransport(context.applicationContext, self) }
    var retry by remember(room.id, self) { mutableStateOf(0) }
    var available by remember(room.id, self, retry) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(room.id, relay, retry) { available = withContext(Dispatchers.IO) { relay.available() } }
    if (available == false) TextButton(onClick = { retry++ }) { Text("Group calls unavailable · Retry") }
    if (available == true) Row {
        TextButton(onClick = { start(false) }) { Text("Group voice call") }
        TextButton(onClick = { start(true) }) { Text("Group video call") }
    }
}

@Composable
internal fun MessengerGroupCallHost(state: MessengerState, repository: MatrixRepository, foreground: Boolean,
    outgoing: Pair<String, Boolean>?, clearOutgoing: () -> Unit, onStatus: (String) -> Unit) {
    val self = state.userId ?: return
    val context = LocalContext.current
    val app = context.applicationContext as MessengerApplication
    val calls = app.calls
    val scope = rememberCoroutineScope()
    val relay = remember(self) { MessengerGroupCallTransport(app, self) }
    val incoming by repository.incomingGroupCall.collectAsStateWithLifecycle()
    val direct by repository.incomingCall.collectAsStateWithLifecycle()
    val preferencesRevision by app.alertPreferences.revision.collectAsStateWithLifecycle()
    val relayOnly = remember(preferencesRevision) { app.alertPreferences.relayOnly }
    var pending by remember(self) { mutableStateOf<GroupCallConsent?>(null) }
    var confirmed by remember(self) { mutableStateOf<GroupCallConsent?>(null) }
    var active by remember(self) { mutableStateOf<GroupCallConsent?>(null) }
    fun unlocked() = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        context.getSystemService(PowerManager::class.java)?.isInteractive == true
    fun permissions(video: Boolean) = if (video) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        else arrayOf(Manifest.permission.RECORD_AUDIO)
    fun granted(request: GroupCallRequest) = permissions(request.video).all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val consent = pending
        pending = null
        if (consent != null && granted(consent.request)) confirmed = consent
        else onStatus("Allow microphone access to join. Video calls also need camera access.")
    }
    LaunchedEffect(confirmed, foreground) {
        val consent = confirmed ?: return@LaunchedEffect
        if (!foreground || !unlocked()) return@LaunchedEffect
        val request = consent.request
        val invitation = request.invitation
        if (!calls.claimGroupCall()) {
            confirmed = null
            onStatus("End your current call before joining another.")
            return@LaunchedEffect
        }
        var admitted = false
        try {
            val verified = if (invitation != null) repository.openGroupCallInvitation(invitation)
                else repository.checkedGroupCallRoom(request.room.id)?.takeIf { state.selectedRoomId == it.id }
            if (verified == null || !unlocked()) onStatus("This verified group call is no longer available.")
            else {
                active = consent.copy(request = request.copy(room = verified), relayOnly = consent.relayOnly || app.alertPreferences.relayOnly)
                admitted = true
            }
        } finally {
            if (!admitted) calls.releaseGroupCall()
            confirmed = null
        }
    }

    LaunchedEffect(calls.current, active, incoming?.call?.id) {
        val invite = incoming ?: return@LaunchedEffect
        if (calls.current != null || active != null) repository.declineGroupCall(invite.call.id)
    }

    val event = incoming?.takeIf { direct == null && calls.current == null && active == null &&
        confirmed == null && pending == null && it.sender != self }
    val incomingRoom = event?.let { invite -> state.rooms.firstOrNull(invite.call.binding::matches) }
    val request = if (event != null && incomingRoom != null) GroupCallRequest(incomingRoom, event.call.video, event)
        else outgoing?.let { (roomId, video) -> state.selectedRoom?.takeIf { it.id == roomId }?.let { GroupCallRequest(it, video) } }
    val muted = remember(incomingRoom?.id, preferencesRevision) { incomingRoom?.let { app.alertPreferences.isMuted(self, it.id) } ?: true }
    MessengerIncomingRingtone(event?.call?.id?.takeIf { foreground && !muted })
    if (request != null && foreground && active == null && confirmed == null && pending == null && !calls.groupCallActive && calls.current == null) {
        val invite = request.invitation
        val mode = if (request.video) "video" else "voice"
        var discover by remember(invite?.call?.id, request.room.id, request.video) { mutableStateOf(false) }
        var retry by remember(invite?.call?.id, request.room.id) { mutableStateOf(0) }
        val offered = checkCallRelay(self, relayOnly, retry)
        fun dismiss() {
            if (invite != null) scope.launch { repository.declineGroupCall(invite.call.id) }
            clearOutgoing()
        }
        AlertDialog(onDismissRequest = ::dismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(if (invite != null) "Incoming group $mode call" else "Start group $mode call?") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(request.room.title, style = MaterialTheme.typography.titleLarge)
                if (invite != null) Text("Calling from ${invite.sender}")
                Text(request.room.members.filter { it.userId != self }.joinToString("\n") { it.userId })
                Text("${if (request.video) "Your microphone and camera turn on" else "Your microphone turns on"} once all three people accept. Keep the group chat open.")
                if (relayOnly) CallRelayNotice(offered) { retry++ } else {
                    Text("Each phone can see the other phones’ network addresses.")
                    Row(Modifier.fillMaxWidth().toggleable(discover, role = Role.Checkbox) { discover = it },
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = discover, onCheckedChange = null)
                        Text("Help connect across networks")
                    }
                    if (discover) Text("Cloudflare sees your IP address for discovery. If needed and available, the Messenger relay can see your IP address and forward encrypted call traffic.")
                }
            } }, confirmButton = { Button(enabled = !relayOnly || offered == true, onClick = {
                if (foreground && unlocked()) {
                    clearOutgoing()
                    val consent = GroupCallConsent(request, discover, relayOnly)
                    if (granted(request)) confirmed = consent else { pending = consent; launcher.launch(permissions(request.video)) }
                }
            }) { Text(if (invite != null) "Join" else "Start call") } },
            dismissButton = { OutlinedButton(onClick = ::dismiss) { Text(if (invite != null) "Decline" else "Cancel") } })
    }
    active?.let { consent ->
        DisposableEffect(consent) { onDispose { calls.releaseGroupCall() } }
        GroupCallDialog(consent.request.room, self, consent, repository, relay) { result ->
            active = null
            onStatus(result)
        }
    }
}

@Composable
private fun GroupCallDialog(room: MessengerRoom, self: String, consent: GroupCallConsent,
    repository: MatrixRepository, relay: MessengerGroupCallTransport, onFinish: (String) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val recents = (LocalContext.current.applicationContext as MessengerApplication).calls.recents
    val video = consent.request.video
    var stage by remember(consent) { mutableStateOf("Checking the three verified members…") }
    var completed by remember(consent) { mutableStateOf(false) }
    var connectedAt by remember(consent) { mutableStateOf<Long?>(null) }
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
        if (connection == "connected" && connectedAt == null) {
            connectedAt = android.os.SystemClock.elapsedRealtime()
            recents.connected(self, room.id)
        }
        started = true
        stage = if (connection == "connected") "Connected to both members" else "Connecting the three phones…"
    }, { finish("The group call ended. Check the phone permissions and try the same Wi-Fi network.") }) }
    DisposableEffect(browser) { onDispose { browser.close() } }
    LifecycleResumeEffect(browser) { onPauseOrDispose { browser.close(); finish("Group call ended.") } }
    LaunchedEffect(browser) {
        try {
            lifecycle.withResumed {}
            runMessengerGroupCall(self, room.id, consent.request.invitation, video, consent.allowStun, repository, relay, browser, consent.relayOnly) {
                stage = if (it < 3) "Waiting for answers · $it of 3 verified" else "Connecting the three phones…"
            }
        } catch (_: MissingGroupRelay) {
            finish("The private relay is unavailable. Direct calling stayed disabled.")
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
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(room.members.filter { it.userId != self }.joinToString("\n") { it.userId })
            Text(if (consent.relayOnly) "$stage · Relay only" else stage)
            AndroidView(factory = browser::create, modifier = Modifier.fillMaxWidth().height(if (video) 205.dp else 2.dp))
            if (started) Row {
                TextButton(onClick = { muted = !muted; browser.command("mute", JSONObject().put("value", muted)) }) {
                    Text(if (muted) "Unmute" else "Mute")
                }
                if (video) TextButton(onClick = { camera = !camera; browser.command("camera", JSONObject().put("value", camera)) }) {
                    Text(if (camera) "Camera off" else "Camera on")
                }
                if (camera) TextButton(onClick = { browser.command("switchCamera") }) { Text("Flip") }
            }
            connectedAt?.let { CallTimer(it) }
            if (started && android.os.Build.VERSION.SDK_INT >= 31) CallAudioOutput { !completed }
            if (started) CallGestures(browser.events, room.members.map { it.userId }.filter { it != self }.sorted()) {
                browser.command("gesture", JSONObject().put("value", it))
            }
        } }, confirmButton = { TextButton(onClick = { browser.close(); finish("Group call ended.") }) { Text("End call") } })
}
