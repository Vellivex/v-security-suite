package com.vellivex.messenger

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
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
    CallModes(group = false) { video -> start(newMessengerCallInvite(room.id, self, peer, video)) }
}

internal object CallColors {
    val night = VxInk
    val panel = VxPanel
    val raised = VxRaised
    val white = VxWhite
    val muted = VxMuted
    val blue = VxBlue
    val sky = VxSky
    val coral = VxCoral
}

internal enum class CallSymbol { Phone, HangUp, Video, Mic, Flip, Group, Link, Lock }

@Composable
internal fun CallIcon(symbol: CallSymbol, tint: Color, size: Dp = 21.dp) {
    val modifier = Modifier.size(size)
    when (symbol) {
        CallSymbol.Phone, CallSymbol.HangUp -> Icon(Icons.Outlined.Call, null,
            modifier.rotate(if (symbol == CallSymbol.HangUp) 135f else 0f), tint)
        CallSymbol.Lock -> Icon(Icons.Outlined.Lock, null, modifier, tint)
        else -> Canvas(modifier) {
            val unit = this.size.minDimension / 24f
            val stroke = Stroke(1.9f * unit, cap = StrokeCap.Round)
            fun point(x: Int, y: Int) = Offset(x * unit, y * unit)
            fun line(x: Int, y: Int, a: Int, b: Int) =
                drawLine(tint, point(x, y), point(a, b), stroke.width, StrokeCap.Round)
            fun rect(x: Int, y: Int, w: Int, h: Int, r: Int) =
                drawRoundRect(tint, point(x, y), Size(w * unit, h * unit), CornerRadius(r * unit), style = stroke)
            when (symbol) {
                CallSymbol.Video -> {
                    rect(2, 5, 14, 14, 3)
                    drawPath(Path().apply {
                        moveTo(16 * unit, 10 * unit)
                        lineTo(22 * unit, 6 * unit)
                        lineTo(22 * unit, 18 * unit)
                        lineTo(16 * unit, 14 * unit)
                    }, tint, style = stroke)
                }
                CallSymbol.Mic -> {
                    rect(9, 2, 6, 12, 3)
                    drawArc(tint, 0f, 180f, false, point(5, 4), Size(14 * unit, 14 * unit), style = stroke)
                    line(12, 18, 12, 22)
                }
                CallSymbol.Flip -> {
                    drawArc(tint, 202f, 138f, false, point(3, 3), Size(18 * unit, 18 * unit), style = stroke)
                    drawArc(tint, 22f, 138f, false, point(3, 3), Size(18 * unit, 18 * unit), style = stroke)
                    line(21, 4, 21, 9)
                    line(16, 9, 21, 9)
                    line(3, 15, 3, 20)
                    line(3, 15, 8, 15)
                }
                CallSymbol.Group -> {
                    drawCircle(tint, 4 * unit, point(9, 7), style = stroke)
                    drawArc(tint, 180f, 180f, false, point(2, 14), Size(14 * unit, 12 * unit), style = stroke)
                    line(19, 7, 19, 13)
                    line(16, 10, 22, 10)
                }
                CallSymbol.Link -> {
                    drawArc(tint, 90f, 180f, false, point(2, 7), Size(10 * unit, 10 * unit), style = stroke)
                    drawArc(tint, -90f, 180f, false, point(12, 7), Size(10 * unit, 10 * unit), style = stroke)
                    line(7, 7, 9, 7)
                    line(7, 17, 9, 17)
                    line(15, 7, 17, 7)
                    line(15, 17, 17, 17)
                    line(8, 12, 16, 12)
                }
                else -> Unit
            }
        }
    }
}

@Composable
internal fun CallAction(
    label: String, symbol: CallSymbol, modifier: Modifier = Modifier,
    tint: Color = CallColors.blue, enabled: Boolean = true, solid: Boolean = false,
    stacked: Boolean = false, onClick: () -> Unit,
) {
    val foreground = when {
        !enabled -> VxDisabled
        solid -> CallColors.night
        else -> tint
    }
    Surface(
        onClick = onClick, enabled = enabled, modifier = modifier.heightIn(min = 48.dp).semantics { role = Role.Button },
        color = when {
            !enabled -> CallColors.raised
            solid -> tint
            else -> tint.copy(alpha = .105f)
        },
        contentColor = foreground, shape = if (stacked) RoundedCornerShape(20.dp) else CircleShape,
        border = if (enabled && !solid) BorderStroke(1.dp, tint.copy(alpha = .18f)) else null,
    ) {
        if (stacked) {
            Column(Modifier.padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
                CallIcon(symbol, foreground, 23.dp)
                Text(label, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            }
        } else {
            Row(Modifier.padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                CallIcon(symbol, foreground, if (label.length > 13) 18.dp else 20.dp)
                Text(label, fontSize = if (solid) 15.sp else if (label.length > 13) 12.sp else 14.sp,
                    lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
internal fun CallModes(group: Boolean, start: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Brush.horizontalGradient(
        listOf(CallColors.raised, CallColors.panel, CallColors.panel)))
        .padding(start = 14.dp, end = 14.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CallAction(if (group) "Group voice call" else "Voice call", CallSymbol.Phone, Modifier.weight(1f)) { start(false) }
        CallAction(if (group) "Group video call" else "Video call", CallSymbol.Video, Modifier.weight(1f),
            tint = CallColors.sky) { start(true) }
    }
}

// A genuine notification tap survives rotation and App Lock, without persisting anything to disk.
internal class MessengerCallAnswerGesture : ViewModel() {
    var id by mutableStateOf<String?>(null)
    var link by mutableStateOf<MessengerCallLink?>(null)
}

// Android may still report a locked screen for a few frames after resuming.
// Only wait for an existing Answer gesture. Never dismiss the keyguard here.
internal suspend fun awaitAnswerScreen(current: () -> Boolean, unlocked: () -> Boolean,
    pause: suspend (Long) -> Unit = { delay(it) }): Boolean {
    repeat(20) {
        if (!current()) return false
        if (unlocked()) return true
        pause(100L)
    }
    return current() && unlocked()
}

// Bind the capture decision to this exact invitation, including while Android
// owns the permission prompt. A video invitation remains a video invitation on
// the wire even when this phone chooses only to receive the caller's picture.
internal class AcceptedCall(val invite: MessengerCallInvite, allowStun: Boolean,
    val withoutCamera: Boolean = false, val media: CallMediaChoice? = null, val mediaBaseline: CallMediaChoice? = null,
    requireRelay: Boolean = false) {
    init {
        require(!withoutCamera || invite.video)
        require((media == null) == (mediaBaseline == null))
        require(media?.blur != true || invite.video && !withoutCamera)
    }

    // Permission results must retain the privacy policy the user accepted,
    // even if a later preference read would permit a direct connection.
    val route = DirectCallRoute.choose(allowStun, requireRelay)
    val allowStun get() = route.allowStun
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
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateAsState()
    val calls = (context.applicationContext as MessengerApplication).calls
    val active = calls.current
    LaunchedEffect(calls.result, foreground) {
        val result = calls.result ?: return@LaunchedEffect
        if (foreground) { calls.result = null; onStatus(result) }
    }
    val incoming by repository.incomingCall.collectAsStateWithLifecycle()
    val incomingReview = if (!restricted && active == null) incoming?.let {
        rememberPreCall(self, it.video, it.callId)
    } else null
    val outgoingReview = if (!restricted && active == null) outgoing?.let {
        rememberPreCall(self, it.video, it.callId)
    } else null
    val settings = (context.applicationContext as MessengerApplication).alertPreferences
    val preferencesRevision by settings.alertRevision.collectAsStateWithLifecycle(initialValue = -1L)
    val alwaysRelay = remember(preferencesRevision) { settings.relayOnly }
    // A preview permission prompt may temporarily hide the consent dialog.
    var incomingDiscovery by remember(self, incoming?.callId, alwaysRelay) { mutableStateOf(settings.discoverNetworks) }
    var outgoingDiscovery by remember(self, outgoing?.callId, alwaysRelay) { mutableStateOf(settings.discoverNetworks) }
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
        if (app.screenGuard.blocked || app.emergency.phase().blocksMessenger || !deviceUnlocked()) return false
        if (!restricted) return true
        return invite.callee == self && repository.incomingCall.value == invite &&
            settings.enabled.value && settings.callsAllowedNow() && !settings.isMuted(self, invite.roomId) &&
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
    // A tap with permissions granted must claim the call on this very UI turn.
    // Waiting for another composition loses the answer if Home or screen-off
    // disposes this host before the next frame. No capture starts here.
    fun claim(request: AcceptedCall) {
        val invite = request.invite
        if (!foreground || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            !permitted(invite) || !hasPermission(request)) {
            onStatus("Couldn't answer. Check call permissions and try again.")
        } else if (request.media != null && !reviewedCallMediaAllowed(context, self, invite.video,
                request.wantsCamera, request.media, checkNotNull(request.mediaBaseline))) {
            onStatus("Your voice or camera settings changed. Check them before calling.")
        } else if (calls.current != null || calls.groupCallActive) {
            if (invite.callee == self && calls.current?.invite != invite) {
                scope.launch { repository.declineIncomingCall(invite.callId) }
            }
            clearOutgoing()
            onStatus("Another call is already in progress.")
        } else if (!callPreviewGate.stopForCall()) {
            onStatus("The local preview is stopping. Try again in a moment.")
        } else if (!invite.isCurrent(invite.roomId, invite.caller, invite.callee) ||
            (invite.callee == self && !repository.consumeIncomingCall(invite.callId))) {
            onStatus("This call has ended.")
        } else {
            clearOutgoing()
            calls.start(request, self)
        }
    }
    fun begin(invite: MessengerCallInvite, allowStun: Boolean, withoutCamera: Boolean = false,
        review: PreCallReview? = null, requireRelay: Boolean = false) {
        if (!foreground || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !permitted(invite) ||
            calls.groupCallActive || calls.current != null || accepted != null || waitingPermission != null) return
        val camera = invite.video && !withoutCamera
        if (review != null && (review.editing || !review.allowed(context, camera))) {
            onStatus("Check your voice and camera settings before calling.")
            return
        }
        val request = AcceptedCall(invite, allowStun, withoutCamera, review?.media?.forCamera(camera), review?.baseline,
            requireRelay = requireRelay || alwaysRelay || settings.relayOnly || calls.privacy.requiresRelay(invite))
        if (hasPermission(request)) claim(request) else {
            waitingPermission = request
            permission.launch(request.permissions())
        }
    }
    suspend fun answerScreen(invite: MessengerCallInvite) = awaitAnswerScreen(current = {
        lifecycle.currentState == Lifecycle.State.RESUMED && repository.state.value.userId == self &&
            repository.incomingCall.value == invite && invite.isCurrent(invite.roomId, invite.caller, self)
    }, unlocked = ::deviceUnlocked)

    // onResume can precede the lifecycle's RESUMED event. Keep the gesture through
    // that transition and repeat the live permission and identity checks at claim.
    LaunchedEffect(accepted, foreground, lifecycleState) {
        val request = accepted ?: return@LaunchedEffect
        if (!foreground || lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        if (request.invite.callee == self) {
            if (!answerScreen(request.invite)) {
                if (lifecycle.currentState == Lifecycle.State.RESUMED) accepted = null
                return@LaunchedEffect
            }
        } else if (!deviceUnlocked()) return@LaunchedEffect
        withContext(Dispatchers.Main.immediate) {
            claim(request)
            accepted = null
        }
    }
    LaunchedEffect(answerCallId, incoming?.callId, foreground, lifecycleState) {
        val id = answerCallId ?: return@LaunchedEffect
        if (!foreground || lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        val invite = repository.incomingCall.value
        if (invite?.callId != id || invite.callee != self) {
            clearAnswer()
            return@LaunchedEffect
        }
        val ready = answerScreen(invite)
        withContext(Dispatchers.Main.immediate) {
            if (lifecycle.currentState != Lifecycle.State.RESUMED || repository.incomingCall.value != invite) return@withContext
            clearAnswer()
            // A notification must not answer over a running local preview or bypass
            // a call-only choice the recipient has already reviewed.
            if (ready && incomingReview?.editing != true && incomingReview?.previewBusy != true &&
                outgoingReview?.editing != true && outgoingReview?.previewBusy != true) {
                if (incomingReview?.media != incomingReview?.baseline)
                    begin(invite, incomingDiscovery, review = incomingReview)
                else begin(invite, incomingDiscovery)
            }
        }
    }
    LaunchedEffect(calls.groupCallActive, incoming?.callId) {
        val other = incoming ?: return@LaunchedEffect
        if (calls.groupCallActive) repository.declineIncomingCall(other.callId)
    }

    val ring = incoming?.takeIf { it.callee == self && !calls.groupCallActive && active == null &&
        accepted == null && waitingPermission == null && (!restricted || (settings.enabled.value &&
        settings.callsAllowedNow() && !settings.isMuted(self, it.roomId) && repository.state.value.permitsIncomingAnswer(it))) }
    val muted = remember(ring?.roomId, preferencesRevision) {
        !settings.callsAllowedNow() || ring?.let { settings.isMuted(self, it.roomId) } != false
    }
    MessengerIncomingRingtone(ring?.callId?.takeIf { foreground && !muted && !restricted && incomingReview?.editing != true })
    if (ring != null && foreground) {
        val callerName = rooms.firstOrNull { it.id == ring.roomId && it.peerId == ring.caller }?.title
        val privacy = calls.privacy.forInvite(ring, alwaysRelay)
        MessengerIncomingCallDialog(ring, callerName, incomingDiscovery, privacy,
            alwaysRelay, restricted, incomingReview,
            onDiscovery = { incomingDiscovery = it }, message = permissionMessage,
            answer = { begin(ring, incomingDiscovery, review = incomingReview, requireRelay = privacy.selected) },
            answerWithoutCamera = {
                begin(ring, incomingDiscovery, withoutCamera = true, review = incomingReview, requireRelay = privacy.selected)
            }, decline = {
                scope.launch { repository.declineIncomingCall(ring.callId) }
            })
    } else if (!restricted && outgoing != null && outgoingReview != null && foreground && !calls.groupCallActive &&
        active == null && accepted == null && waitingPermission == null) {
        var retry by remember(outgoing.callId) { mutableStateOf(0) }
        val privacy = calls.privacy.forInvite(outgoing, alwaysRelay)
        val route = privacy.route(outgoingDiscovery, alwaysRelay)
        val relay = checkCallRelay(self, route.relayOnly, retry)
        AlertDialog(onDismissRequest = clearOutgoing,
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(if (outgoing.video) "Start video call?" else "Start voice call?") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    VxAvatar(outgoing.callee, outgoing.roomId, 44.dp)
                    Text("Call ${outgoing.callee}?", fontWeight = FontWeight.SemiBold)
                }
                CallMediaSetup(outgoingReview, outgoing.video)
                CallPrivacyControl(privacy, alwaysRelay)
                if (route.relayOnly) CallRelayAvailability(relay) { retry++ }
                Text(if (outgoing.video) "Calling turns on your microphone and camera." else "Calling turns on your microphone.")
                if (!route.relayOnly) CallNetworkDiscovery(outgoingDiscovery) { outgoingDiscovery = it }
            } },
            confirmButton = { Button(enabled = route.canStart(relay) &&
                outgoingReview.ready(outgoing.video) && !outgoingReview.editing, onClick = {
                clearOutgoing()
                // The local preview does not consume the remote ringing interval.
                begin(newMessengerCallInvite(outgoing.roomId,self,outgoing.callee,outgoing.video),
                    outgoingDiscovery, review = outgoingReview, requireRelay = route.relayOnly || privacy.selected)
            }) { Text("Call") } },
            dismissButton = { TextButton(onClick = clearOutgoing) { Text("Cancel") } })
    }

    if (active != null && active.self == self && foreground &&
        (!restricted || (active.invite.callee == self && deviceUnlocked()))) MessengerCallDialog(active, restricted)
}

// A settings result belongs only to this foreground visit and network.
// Never pass a network handle to the renderer or keep one in preferences.
@Composable
internal fun callCheckRoute(owner: String): Any? {
    val app = LocalContext.current.applicationContext as MessengerApplication
    var revision by remember(owner, app) { mutableStateOf<Any?>(null) }
    LifecycleResumeEffect(owner, app) {
        var active = true
        var network = app.calls.defaultNetwork()
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(current: Network) {
                if (active && current != network) {
                    network = current
                    revision = Any()
                }
            }
            override fun onLost(previous: Network) {
                if (active && previous == network) {
                    network = null
                    revision = Any()
                }
            }
        }
        revision = Any()
        // Clients without Android route callbacks can still recheck manually.
        val watching = runCatching {
            manager?.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        }.isSuccess
        onPauseOrDispose {
            active = false
            revision = null
            if (watching) runCatching { manager?.unregisterNetworkCallback(callback) }
        }
    }
    return revision
}

// Only keep a boolean in the open dialog. The call must still fetch and enforce its own configuration.
@Composable
internal fun checkCallRelay(self: String, enabled: Boolean, retry: Int): Boolean? =
    if (enabled) checkCallRelay(self, true, retry, callCheckRoute(self)) else null

@Composable
internal fun checkCallRelay(self: String, enabled: Boolean, retry: Int, route: Any?): Boolean? {
    if (!enabled || route == null) return null
    val app = LocalContext.current.applicationContext
    var offered by remember(self, retry, route) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(self, retry, route) {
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
    CallRelayAvailability(offered, retry)
}

@Composable
internal fun CallRelayAvailability(offered: Boolean?, retry: () -> Unit) {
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
    Text(callTimeLabel(start, now), color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun CallPrivacyControl(privacy: DirectCallPrivacy, alwaysRelay: Boolean, locked: Boolean = false) {
    // Never downgrade a previously displayed relay requirement when the
    // protected preference changes while this call is waiting for an answer.
    SideEffect {
        if (alwaysRelay) privacy.select(true, alwaysRelay = true, locked = locked)
    }
    val required = alwaysRelay || privacy.selected
    val canChange = !alwaysRelay && !(locked && required)
    val shape = RoundedCornerShape(16.dp)
    val accent = if (required) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
        .background(accent.copy(alpha = .06f), shape)
        .border(1.dp, accent.copy(alpha = .18f), shape)
        .clip(shape)
        .testTag("direct_call_privacy")
        .toggleable(required, enabled = canChange, role = Role.Checkbox,
            onValueChange = { privacy.select(it, alwaysRelay, locked) })
        .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (canChange) Checkbox(checked = required, onCheckedChange = null)
        else Icon(Icons.Outlined.Lock, contentDescription = null, tint = accent)
        Column(Modifier.weight(1f)) {
            Text(if (alwaysRelay && !locked) "Relay only · Set in Calls" else "Use relay for this call",
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = accent)
            Text(if (required) "The relay sees your IP instead of your contact. No direct fallback."
                else "A direct call can show your IP address to this contact.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun CallNetworkDiscovery(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = enabled, onCheckedChange = null, modifier = Modifier.padding(end = 10.dp))
        Text("Help connect across networks")
    }
    if (!enabled) Text("On different networks? Select this on both phones for this call. To include notification answers, turn it on in Calls.",
        style = MaterialTheme.typography.bodySmall)
    if (enabled) Text("Cloudflare sees your IP address for connection discovery. If needed and available, the Messenger relay can see your IP address and forward encrypted call traffic.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun MessengerIncomingCallDialog(invite: MessengerCallInvite, callerName: String?, discover: Boolean,
    privacy: DirectCallPrivacy, alwaysRelay: Boolean,
    restricted: Boolean, review: PreCallReview?, onDiscovery: (Boolean) -> Unit,
    message: String?, answer: () -> Unit, answerWithoutCamera: () -> Unit, decline: () -> Unit) {
    var retry by remember(invite.callId) { mutableStateOf(0) }
    val route = privacy.route(discover, alwaysRelay)
    val relay = checkCallRelay(invite.callee, route.relayOnly, retry)
    val canAnswer = route.canStart(relay) && review?.editing != true
    CallStage(
        title = if (invite.video) "Incoming video call" else "Incoming voice call",
        video = invite.video, onDismiss = decline, modifier = Modifier.testTag("incoming_call"),
        controls = {
            if (invite.video) CallAction("Answer without camera", CallSymbol.Phone,
                Modifier.fillMaxWidth().testTag("incoming_call_audio_answer"), tint = CallColors.sky,
                enabled = canAnswer && review?.ready(false) != false, onClick = answerWithoutCamera)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CallAction("Decline", CallSymbol.HangUp, Modifier.weight(1f).heightIn(min = 56.dp)
                    .testTag("incoming_call_decline"), tint = CallColors.coral, solid = true, onClick = decline)
                CallAction("Answer", if (invite.video) CallSymbol.Video else CallSymbol.Phone,
                    Modifier.weight(1f).heightIn(min = 56.dp).testTag("incoming_call_answer"),
                    enabled = canAnswer && review?.ready(invite.video) != false, solid = true, onClick = answer)
            }
        },
    ) {
        if (restricted) {
            CallPortrait(null, null, compactCard = true)
            Text("Encrypted call · Chats stay locked", fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        } else {
            val display = callerName?.takeIf { it.isNotBlank() } ?: invite.caller
            CallPortrait(display, invite.roomId, compactCard = true)
            Text(display, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            if (display != invite.caller) Text(invite.caller, color = CallColors.muted,
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
        val disclosureShape = RoundedCornerShape(22.dp)
        Column(Modifier.fillMaxWidth().background(CallColors.panel, disclosureShape)
            .border(1.dp, CallColors.sky.copy(alpha = .14f), disclosureShape).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!restricted && review != null) CallMediaSetup(review, invite.video)
            CallPrivacyControl(privacy, alwaysRelay, locked = restricted)
            if (route.relayOnly) CallRelayAvailability(relay) { retry++ }
            Text(if (invite.video) "Answer turns on your microphone and camera. You can also see the caller while keeping your camera off for this call."
                else "Answering turns on your microphone.", style = MaterialTheme.typography.bodyMedium)
            if (!route.relayOnly) CallNetworkDiscovery(discover, onDiscovery)
            message?.let { Text(it, color = CallColors.coral) }
        }
    }
}

@Composable
private fun CallPortrait(name: String?, seed: String?, compactCard: Boolean = false) {
    val height = LocalConfiguration.current.screenHeightDp
    if (height < 510) return
    val compact = compactCard || height < 670
    Box(Modifier.size(if (compact) 84.dp else 132.dp)
        .background(Brush.radialGradient(listOf(CallColors.sky.copy(alpha = .28f),
            CallColors.blue.copy(alpha = .04f))), CircleShape), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val diameter = size.minDimension
            val rim = Stroke(1.dp.toPx(), cap = StrokeCap.Round)
            drawCircle(CallColors.blue.copy(alpha = .24f), diameter * .408f, style = rim)
            drawCircle(CallColors.sky.copy(alpha = .12f), diameter * .49f, style = rim)
            val inset = diameter * .012f
            val arcSize = Size(diameter - 2 * inset, diameter - 2 * inset)
            for (angle in listOf(-36f, 144f)) {
                drawArc(CallColors.blue.copy(alpha = .7f), angle, 72f, false,
                    Offset(inset, inset), arcSize, style = Stroke(diameter * .021f, cap = StrokeCap.Round))
            }
        }
        if (name != null && seed != null) VxAvatar(name, seed, if (compact) 56.dp else 86.dp)
        else CallIcon(CallSymbol.Lock, CallColors.blue, if (compact) 30.dp else 46.dp)
    }
}

/** Keep the primary controls in reach even if a disclosure or the video needs to scroll. */
@Composable
internal fun CallStage(
    title: String, video: Boolean, onDismiss: () -> Unit,
    modifier: Modifier = Modifier, connectedAt: Long? = null,
    controls: @Composable ColumnScope.() -> Unit, content: @Composable ColumnScope.() -> Unit,
) {
    val accent = if (video) CallColors.sky else CallColors.blue
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(
        dismissOnClickOutside = false, usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(modifier.fillMaxSize(), color = CallColors.night, contentColor = CallColors.white) {
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                listOf(CallColors.panel, accent.copy(alpha = .125f), CallColors.night, CallColors.night)
            )).safeDrawingPadding(), contentAlignment = Alignment.Center) {
                Column(Modifier.widthIn(max = 560.dp).fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(34.dp).background(accent.copy(alpha = .12f), CircleShape),
                            contentAlignment = Alignment.Center) {
                            CallIcon(if (video) CallSymbol.Video else CallSymbol.Phone, accent, 19.dp)
                        }
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                            color = CallColors.white, fontWeight = FontWeight.SemiBold)
                        connectedAt?.let { start ->
                            Box(Modifier.background(CallColors.night.copy(alpha = .64f), CircleShape)
                                .padding(horizontal = 12.dp, vertical = 4.dp)) { CallTimer(start) }
                        }
                    }
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically), content = content)
                    controls()
                }
            }
        }
    }
}

@Composable
internal fun EndCallAction(onClick: () -> Unit) {
    CallAction("End call", CallSymbol.HangUp, Modifier.fillMaxWidth().heightIn(min = 54.dp),
        tint = CallColors.coral, solid = true, onClick = onClick)
}

@Composable
private fun CallConnection(stage: DirectCallStage, relayOnly: Boolean) {
    val connected = stage == DirectCallStage.Connected
    val accent = when (stage) {
        DirectCallStage.Connected -> CallColors.blue
        DirectCallStage.Reconnecting, DirectCallStage.Retrying, DirectCallStage.RetryingSetup,
        DirectCallStage.ServiceInterrupted, DirectCallStage.PlaybackPaused -> Color(0xFFFFCD89)
        else -> CallColors.sky
    }
    val shape = RoundedCornerShape(20.dp)
    val width = if (connected) Modifier else Modifier.widthIn(max = 380.dp).fillMaxWidth()
    Column(width.testTag("call_connection").semantics { liveRegion = LiveRegionMode.Polite }
        .background(accent.copy(alpha = .09f), shape).border(1.dp, accent.copy(alpha = .18f), shape)
        .padding(horizontal = 16.dp, vertical = if (connected) 7.dp else 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            if (connected) Icon(Icons.Outlined.CheckCircle, null, Modifier.size(18.dp), accent)
            else CallIcon(if (relayOnly) CallSymbol.Lock else CallSymbol.Phone, accent, 18.dp)
            Text(if (relayOnly) "${stage.title} · Relay only" else stage.title, color = accent,
                fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        }
        if (stage.step > 0) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            repeat(3) { step ->
                val color = when {
                    step + 1 < stage.step -> CallColors.blue
                    step + 1 == stage.step -> accent
                    else -> CallColors.raised
                }
                Box(Modifier.weight(1f).height(3.dp).background(color, CircleShape))
            }
        }
        stage.detail?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = CallColors.white, textAlign = TextAlign.Center)
        }
        if (stage == DirectCallStage.CheckingLocal && !relayOnly) {
            Text("If this fails, try Help connect across networks on both phones for the next call.",
                style = MaterialTheme.typography.bodySmall, color = CallColors.muted, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun InCallVoice(call: MessengerActiveCall) {
    if (!call.connected || (!call.voiceAvailable && call.voice == MessengerVoiceEffect.Original)) return
    var choosing by remember(call) { mutableStateOf(false) }
    TextButton(onClick = { choosing = true },enabled = !call.changingVoice) {
        Text(if (call.changingVoice) "Changing voice…" else "Voice · " + call.voice.name, color = CallColors.sky)
    }
    if (choosing) AlertDialog(onDismissRequest = { choosing = false },title = { Text("Voice for this call") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Original shares your unaltered voice. Effects can still be recognisable.")
            for (effect in MessengerVoiceEffect.entries) TextButton(onClick = {
                choosing = false
                call.changeVoice(effect)
            }, enabled = effect == MessengerVoiceEffect.Original || call.voiceAvailable) {
                Text(effect.name + if (effect == call.voice) " · selected" else "")
            }
        } },confirmButton = { TextButton(onClick = { choosing = false }) { Text("Close") } })
}

@Composable
private fun MessengerCallDialog(call: MessengerActiveCall, restricted: Boolean) {
    if (call.invite.video) {
        val stage = call.stage
        val who = if (restricted) "Chats stay locked" else call.peer
        val status = if (call.relayOnly) "${stage.title} · Relay only" else stage.title
        VideoStage(overlay = call.browser.overlay, attach = call.browser::attach, title = who, status = status,
            connectedAt = call.connectedAt, connected = stage == DirectCallStage.Connected, end = call::end,
            notice = {
                stage.detail?.let { VideoNotice(it) }
                if (stage == DirectCallStage.PlaybackPaused) {
                    VideoNotice(if (call.muted) "Your microphone is muted." else "Your microphone is still on.")
                    Button(onClick = call::resumeAudio) { Text("Resume audio") }
                }
                if (call.withoutCamera) VideoNotice("Your camera stays off for this call.")
                call.cameraMessage?.let { VideoNotice(it) }
                if (call.connected && !restricted) CallFeedback(call.browser.events, listOf(call.peer))
            },
            details = {
                if (android.os.Build.VERSION.SDK_INT >= 31) CallAudioOutput(call.output) { call.connected }
                if (!restricted) InCallVoice(call)
                if (!restricted && call.connected && call.camera && call.voiceAvailable) {
                    var confirm by remember(call) { mutableStateOf(false) }
                    TextButton(onClick = { call.editCameraMask(true) }) {
                        Text(if (call.cameraMasked) "Edit camera mask" else "Hide part of my video", color=CallColors.sky)
                    }
                    if (call.cameraMasked) TextButton(onClick={ confirm=true }) { Text("Remove camera mask") }
                    if (confirm) AlertDialog(onDismissRequest={ confirm=false },
                        title={ Text("Share your camera without a mask?") },
                        text={ Text("Your whole camera view will be visible to the other person.") },
                        confirmButton={ TextButton(onClick={ confirm=false; call.editCameraMask(false) }) { Text("Share unmasked") } },
                        dismissButton={ TextButton(onClick={ confirm=false }) { Text("Cancel") } })
                }
                if (!restricted) CallReactionButtons(call.browser.events, listOf(call.peer), call.browser::gesture)
                if (!call.withoutCamera) Text("Drag your preview to move it. Tap its minus to minimise it. Your camera stays on.")
            },
        ) {
            // During a network interruption allow capture to stop, but never restart it.
            if (call.connectedAt != null) {
                CallAction(if (call.muted) "Unmute" else "Mute", CallSymbol.Mic, Modifier.weight(1f),
                    enabled = call.connected || !call.muted, solid = call.muted, stacked = true, onClick = call::toggleMute)
                if (!call.withoutCamera) CallAction(
                    if (call.camera) "Camera off" else "Camera on", CallSymbol.Video, Modifier.weight(1f),
                    tint = CallColors.sky, enabled = call.connected || call.camera, solid = !call.camera,
                    stacked = true, onClick = call::toggleCamera)
                if (call.connected && call.camera) CallAction("Flip", CallSymbol.Flip,
                    Modifier.weight(1f), tint = CallColors.white, stacked = true, onClick = call::switchCamera)
            }
        }
        return
    }
    CallStage(
        title = "Voice call", video = false, onDismiss = call::end, connectedAt = call.connectedAt,
        controls = {
            if (call.connectedAt != null) CallAction(if (call.muted) "Unmute" else "Mute", CallSymbol.Mic,
                Modifier.fillMaxWidth(), enabled = call.connected || !call.muted, solid = call.muted,
                stacked = true, onClick = call::toggleMute)
            EndCallAction(call::end)
        },
    ) {
        if (restricted) CallPortrait(null, null) else CallPortrait(call.peer, call.invite.roomId)
        Text(if (restricted) "Chats stay locked" else call.peer, style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        CallConnection(call.stage, call.relayOnly)
        if (!restricted) InCallVoice(call)
        if (call.stage == DirectCallStage.PlaybackPaused) {
            Text(if (call.muted) "Your microphone is muted." else "Your microphone is still on.",
                color = CallColors.white, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = call::resumeAudio) { Text("Resume audio") }
        }
        AndroidView(factory = { call.browser.attach(it) }, onRelease = { it.removeAllViews() },
            modifier = Modifier.fillMaxWidth().height(1.dp))
        if (call.connected && android.os.Build.VERSION.SDK_INT >= 31) CallAudioOutput(call.output) { call.connected }
        if (call.connected && !restricted) CallGestures(call.browser.events, listOf(call.peer), call.browser::gesture)
    }
}
