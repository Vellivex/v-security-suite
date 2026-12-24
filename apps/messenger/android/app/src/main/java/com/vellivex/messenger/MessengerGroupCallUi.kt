package com.vellivex.messenger

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

private data class GroupCallRequest(val room: MessengerRoom, val video: Boolean, val invitation: MessengerGroupCallEvent? = null)
private data class GroupCallConsent(
    val request: GroupCallRequest,
    val allowStun: Boolean,
    val relayOnly: Boolean,
    val startMuted: Boolean,
    val publishCamera: Boolean,
    val voice: MessengerVoiceEffect,
    val maskOnStart: Boolean,
)

@Composable
private fun GroupCallChoice(label: String, selected: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(selected, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = selected, onCheckedChange = null, modifier = Modifier.padding(end = 10.dp))
        Text(label)
    }
}

@Composable
internal fun MessengerGroupCallControls(state: MessengerState, repository: MatrixRepository, foreground: Boolean,
    onStatus: (String) -> Unit, start: (Boolean) -> Unit) {
    val room = state.selectedRoom ?: return
    val self = state.userId ?: return
    if (!state.canSend || !room.isGroup || room.members.size != 3 ||
        room.members.any { !it.verified || it.membership != MessengerMembership.Joined || it.membershipEvent == null }) return
    var conference by remember(room.id, self) { mutableStateOf(false) }
    if (conference) {
        TextButton(onClick = { conference = false }) { Text("Back to three-person calls") }
        MessengerConferenceControls(state, repository, foreground, onStatus)
        return
    }
    var retry by remember(room.id, self) { mutableStateOf(0) }
    val services = rememberCallServices(self, foreground, retry, callCheckRoute(self)) ?: return
    if (!services.trio) TextButton(onClick = { retry++ }) { Text("Group calls unavailable · Retry") }
    else CallModes(group = true, start = start)
    if (services == CallServices.Both) {
        val web = remember { runCatching { conferenceWebViewSupported() }.getOrDefault(false) }
        if (room.mayReviewSeparateConference(services, web))
            TextButton(onClick = { conference = true }) { Text("Use a conference instead") }
    } else if (services == CallServices.Unconfirmed) {
        TextButton(onClick = { retry++ }) { Text("Check conference again") }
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
    val preferencesRevision by app.alertPreferences.alertRevision.collectAsStateWithLifecycle(initialValue = -1L)
    val relayOnly = remember(preferencesRevision) { app.alertPreferences.relayOnly }
    var pending by remember(self) { mutableStateOf<GroupCallConsent?>(null) }
    var confirmed by remember(self) { mutableStateOf<GroupCallConsent?>(null) }
    var active by remember(self) { mutableStateOf<GroupCallConsent?>(null) }
    fun unlocked() = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        context.getSystemService(PowerManager::class.java)?.isInteractive == true
    fun permissions(video: Boolean) = if (video) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        else arrayOf(Manifest.permission.RECORD_AUDIO)
    fun granted(consent: GroupCallConsent) = permissions(consent.publishCamera).all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val consent = pending
        pending = null
        if (consent != null && granted(consent)) confirmed = consent
        else if (consent?.publishCamera == true) onStatus("Allow microphone and camera access or choose Join without my camera.")
        else onStatus("Allow microphone access to join.")
    }
    LaunchedEffect(confirmed, foreground) {
        val consent = confirmed ?: return@LaunchedEffect
        if (!foreground || !unlocked()) return@LaunchedEffect
        val request = consent.request
        val invitation = request.invitation
        if (groupVoiceEffect(context,self,request.video) != consent.voice) {
            confirmed = null
            onStatus(GROUP_VOICE_UNAVAILABLE)
            return@LaunchedEffect
        }
        if (consent.publishCamera && groupMaskOnStart(context,self) != consent.maskOnStart) {
            confirmed = null
            onStatus(GROUP_MASK_UNAVAILABLE)
            return@LaunchedEffect
        }
        if (!calls.claimGroupCall()) {
            confirmed = null
            onStatus("End your current call before joining another.")
            return@LaunchedEffect
        }
        var admitted = false
        try {
            val verified = if (invitation != null) repository.openGroupCallInvitation(invitation)
                else repository.checkedGroupCallRoom(request.room.id)?.takeIf { state.selectedRoomId == it.id }
            if (verified == null || !unlocked() || !granted(consent)) onStatus("This group call is no longer available.")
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
    val muted = remember(incomingRoom?.id, preferencesRevision) { incomingRoom?.let { !app.alertPreferences.callsAllowedNow() || app.alertPreferences.isMuted(self, it.id) } ?: true }
    MessengerIncomingRingtone(event?.call?.id?.takeIf { foreground && !muted })
    if (request != null && foreground && active == null && confirmed == null && pending == null && !calls.groupCallActive && calls.current == null) {
        val invite = request.invitation
        val mode = if (request.video) "video" else "voice"
        val voice = remember(self, request.video, request.room.id, invite?.call?.id) {
            groupVoiceEffect(context,self,request.video)
        }
        val mask = remember(self, request.video, request.room.id, invite?.call?.id) {
            if (request.video) groupMaskOnStart(context,self) else false
        }
        var discover by remember(invite?.call?.id, request.room.id, request.video, relayOnly) { mutableStateOf(app.alertPreferences.discoverNetworks) }
        var startMuted by remember(invite?.call?.id, request.room.id, request.video) { mutableStateOf(false) }
        var withoutCamera by remember(invite?.call?.id, request.room.id, request.video) { mutableStateOf(false) }
        var retry by remember(invite?.call?.id, request.room.id) { mutableStateOf(0) }
        val offered = checkCallRelay(self, relayOnly, retry)
        fun dismiss() {
            if (invite != null) scope.launch { repository.declineGroupCall(invite.call.id) }
            clearOutgoing()
        }
        AlertDialog(onDismissRequest = ::dismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(if (invite != null) "Incoming group $mode call" else "Start group $mode call?") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    VxAvatar(request.room.title, request.room.id, 44.dp, group = true)
                    Text(request.room.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                }
                if (invite != null) Text("Calling from ${invite.sender}")
                Text(request.room.members.filter { it.userId != self }.joinToString("\n") { it.userId })
                Text("The call starts once all three people accept. The screen stays on. Locking your phone or leaving Messenger ends the call.")
                if (voice == null) Text(GROUP_VOICE_UNAVAILABLE)
                else Text("Microphone voice · " + voice.name)
                GroupCallChoice("Start muted", startMuted) { startMuted = it }
                if (request.video) GroupCallChoice("Join without my camera", withoutCamera) { withoutCamera = it }
                if (!withoutCamera && mask == null) Text(GROUP_MASK_UNAVAILABLE)
                if (!withoutCamera && mask == true) Text("Your whole picture starts blurred. Choose a fixed or moving mask during the call. Check your preview as you move.")
                Text(buildString {
                    append(if (startMuted) "Your microphone starts muted." else "Your microphone turns on.")
                    if (request.video) append(if (withoutCamera)
                        " You can watch others. Your camera stays off for this call." else " Your camera turns on.")
                }, style = MaterialTheme.typography.bodySmall)
                if (relayOnly) CallRelayNotice(offered) { retry++ } else {
                    Text("Each phone can see the other phones’ network addresses.")
                    GroupCallChoice("Help connect across networks", discover) { discover = it }
                    if (discover) Text("Cloudflare sees your IP address for discovery. If needed and available, the Messenger relay can see your IP address and forward encrypted call traffic.")
                }
            } }, confirmButton = { Button(enabled = voice != null && (withoutCamera || mask != null) &&
                (!relayOnly || offered == true), onClick = {
                if (voice != null && (withoutCamera || mask != null) && foreground && unlocked()) {
                    clearOutgoing()
                    val consent = GroupCallConsent(request, discover, relayOnly, startMuted, request.video && !withoutCamera,
                        voice, !withoutCamera && mask == true)
                    if (granted(consent)) confirmed = consent
                    else { pending = consent; launcher.launch(permissions(consent.publishCamera)) }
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
    val application = LocalContext.current.applicationContext as MessengerApplication
    val recents = application.calls.recents
    val reduceVideo = remember(consent) { consent.publishCamera && application.alertPreferences.reduceCallVideo }
    val video = consent.request.video
    var stage by remember(consent) { mutableStateOf("Checking the three members’ devices…") }
    var completed by remember(consent) { mutableStateOf(false) }
    var connectedAt by remember(consent) { mutableStateOf<Long?>(null) }
    var connected by remember(consent) { mutableStateOf(false) }
    var started by remember(consent) { mutableStateOf(false) }
    var muted by remember(consent) { mutableStateOf(consent.startMuted) }
    var camera by remember(consent) { mutableStateOf(consent.publishCamera) }
    val peers = remember(room, self) { room.members.map { it.userId }.filter { it != self }.sorted() }
    fun finish(reason: String) {
        if (!completed) {
            completed = true
            onFinish(reason)
        }
    }
    val browser = remember(consent) { MessengerGroupCallWebView(consent.publishCamera, { connection ->
        if (connection == "connected" && connectedAt == null) {
            connectedAt = android.os.SystemClock.elapsedRealtime()
            recents.connected(self, room.id)
        }
        started = true
        connected = connection == "connected"
        stage = if (connected) "Connected to both members" else "Connecting the three phones…"
    }, { finish(if (consent.relayOnly) "The group call ended. Check relay audio on all three phones. Direct calling stayed off."
        else "The group call ended. Check the phone permissions and try the same Wi-Fi network.") }, reduceVideo,
        protectionFailed = { finish(CALL_FRAME_FAILURE) }, voice = consent.voice,
        voiceAllowed = { groupVoiceEffect(application,self,video) == consent.voice },
        voiceFailed = { finish("Voice processing stopped. The group call ended to protect your microphone.") },
        maskOnStart = consent.maskOnStart,
        maskAllowed = { !consent.publishCamera || groupMaskOnStart(application,self) == consent.maskOnStart },
        maskFailed = { finish("The camera mask stopped. The group call ended to protect your video.") }) }
    DisposableEffect(browser) { onDispose { browser.close() } }
    LifecycleResumeEffect(browser) { onPauseOrDispose { browser.close(); finish("Group call ended.") } }
    LaunchedEffect(browser) {
        try {
            lifecycle.withResumed {}
            runMessengerGroupCall(self, room.id, consent.request.invitation, video, consent.allowStun,
                repository, relay, browser, consent.relayOnly, consent.startMuted) {
                stage = when (it) {
                    0 -> "Waiting for all three phones to join…"
                    3 -> "Connecting the three phones…"
                    else -> "Checking devices · $it of 3 ready"
                }
            }
        } catch (_: MissingGroupRelay) {
            finish("The private relay is unavailable. Direct calling stayed disabled.")
        } catch (_: TimeoutCancellationException) {
            finish("The group call timed out.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            finish("Couldn’t continue the encrypted group call. Check all three phones are online with the latest Messenger update.")
        }
    }
    fun hangUp() {
        browser.close()
        finish("Group call ended.")
    }
    if (video) {
        val context = LocalContext.current
        val output = remember(browser) { CallAudioSelection() }
        DisposableEffect(browser) {
            onDispose {
                if (android.os.Build.VERSION.SDK_INT >= 31)
                    output.clear(context.getSystemService(android.media.AudioManager::class.java))
            }
        }
        val focus = remember(browser) { GroupFocus() }
        val focused = focus.pinned ?: if (focus.follow) browser.speaker else -1
        LaunchedEffect(browser, started, focused) {
            if (started) browser.command("focus", JSONObject().put("value", focused))
        }
        VideoStage(overlay = browser.overlay, attach = browser::create, title = room.title,
            status = if (consent.relayOnly) "$stage · Relay only" else stage, connectedAt = connectedAt,
            connected = connected, end = ::hangUp,
            notice = {
                if (started && !consent.publishCamera) VideoNotice("Your camera is off for this call.")
                if (started) CallFeedback(browser.events, peers)
            },
            details = {
                GroupCallPeople(peers, browser, focus)
                if (android.os.Build.VERSION.SDK_INT >= 31) CallAudioOutput(output) { !completed }
                CallReactionButtons(browser.events, peers) { browser.command("gesture", JSONObject().put("value", it)) }
            },
        ) {
            if (started) {
                CallAction(if (muted) "Unmute" else "Mute", CallSymbol.Mic, Modifier.weight(1f),
                    stacked = true, solid = muted) {
                    muted = !muted
                    browser.command("mute", JSONObject().put("value", muted))
                }
                if (consent.publishCamera) CallAction(if (camera) "Camera off" else "Camera on",
                    CallSymbol.Video, Modifier.weight(1f), tint = CallColors.sky, stacked = true, solid = !camera) {
                    camera = !camera
                    browser.command("camera", JSONObject().put("value", camera))
                }
                if (camera && consent.maskOnStart) CallAction("Mask", CallSymbol.Video, Modifier.weight(1f),
                    tint = CallColors.white, stacked = true) { browser.command("editMask") }
                else if (camera) CallAction("Flip", CallSymbol.Flip, Modifier.weight(1f),
                    tint = CallColors.white, stacked = true) { browser.command("switchCamera") }
            }
        }
        return
    }
    CallStage(
        title = "Group voice call", video = false, connectedAt = connectedAt, onDismiss = ::hangUp,
        controls = {
            if (started) Row(Modifier.fillMaxWidth()) {
                CallAction(if (muted) "Unmute" else "Mute", CallSymbol.Mic, Modifier.weight(1f),
                    stacked = true, solid = muted) {
                    muted = !muted
                    browser.command("mute", JSONObject().put("value", muted))
                }
            }
            EndCallAction(::hangUp)
        },
    ) {
        Text(room.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center)
        Text(if (consent.relayOnly) "$stage · Relay only" else stage,
            modifier = Modifier.background(CallColors.blue.copy(alpha = .1f), RoundedCornerShape(20.dp))
                .padding(horizontal = 16.dp, vertical = 7.dp),
            style = MaterialTheme.typography.bodyMedium, color = CallColors.blue,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        AndroidView(factory = browser::create,
            modifier = Modifier.fillMaxWidth().height(2.dp))
        val rosterShape = RoundedCornerShape(24.dp)
        Column(Modifier.fillMaxWidth().background(CallColors.panel, rosterShape)
            .border(1.dp, CallColors.sky.copy(alpha = .14f), rosterShape).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            GroupCallPeople(peers, browser, null)
        }
        if (started && android.os.Build.VERSION.SDK_INT >= 31) CallAudioOutput { !completed }
        if (started) CallGestures(browser.events, peers) {
            browser.command("gesture", JSONObject().put("value", it))
        }
    }
}

private class GroupFocus {
    var pinned by mutableStateOf<Int?>(null)
    var follow by mutableStateOf(false)
}

/** Seat indices follow the verified roster, regardless of the order in which streams arrive. */
@Composable
private fun GroupCallPeople(peers: List<String>, browser: MessengerGroupCallWebView, focus: GroupFocus?) {
    val speaking = browser.speaker
    for ((index, user) in peers.withIndex()) {
        val active = speaking == index
        val seat = RoundedCornerShape(17.dp)
        Row(Modifier.fillMaxWidth()
            .background(CallColors.blue.copy(alpha = if (active) .12f else 0f), seat)
            .border(1.dp, CallColors.blue.copy(alpha = if (active) .25f else 0f), seat)
            .padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            VxAvatar(user, user, 40.dp)
            Column(Modifier.weight(1f)) {
                Text(user, style = MaterialTheme.typography.bodyMedium, color = CallColors.white,
                    fontWeight = FontWeight.SemiBold)
                // Reserve the line so a change of speaker cannot move the call controls under a tap.
                Text(if (active) "Speaking" else "", color = CallColors.blue,
                    style = MaterialTheme.typography.labelMedium)
            }
            if (focus != null) {
                val action = if (focus.pinned == index) "Unpin" else "Pin"
                TextButton(
                    onClick = { focus.pinned = if (focus.pinned == index) null else index },
                    modifier = Modifier.semantics { contentDescription = "$action $user" },
                ) { Text(action) }
            }
        }
    }
    if (focus != null) {
        GroupCallChoice("Follow speaker", focus.follow && focus.pinned == null) {
            focus.pinned = null
            focus.follow = it
        }
    }
}
