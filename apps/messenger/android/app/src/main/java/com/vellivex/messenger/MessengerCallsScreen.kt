package com.vellivex.messenger

import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Optional, bounded shortcuts in RAM. No times, participants, media details or call log on disk. */
internal class MessengerCallRecents {
    private var owner by mutableStateOf<String?>(null)
    private var ids by mutableStateOf(emptyList<String>())

    fun enabled(account: String) = owner == account
    fun setEnabled(account: String, enabled: Boolean) {
        owner = account.takeIf { enabled }
        ids = emptyList()
    }
    fun connected(account: String, room: String) {
        if (enabled(account)) ids = (listOf(room) + ids.filterNot { it == room }).take(8)
    }
    fun recent(account: String) = if (enabled(account)) ids else emptyList()
    fun clear() {
        owner = null
        ids = emptyList()
    }
}

@Composable
internal fun MessengerCallsButton(state: MessengerState, open: (String) -> Unit, newGroup: () -> Unit,
    direct: (MessengerCallInvite) -> Unit) {
    val owner = state.userId ?: return
    if (state.recovery != MessengerRecovery.Ready) return
    val activity = LocalActivity.current as? MainActivity
    var visible by remember(owner) { mutableStateOf(false) }
    VxDockButton("Calls", { visible = true }) { Icon(Icons.Outlined.Call, null) }
    if (visible && activity != null) MessengerCallsScreen(owner, state, open = { visible = false; open(it) },
        newGroup = { visible = false; newGroup() }, direct = { visible = false; direct(it) },
        follow = { visible = false; activity.callGesture.link = it }, close = { visible = false })
}

@Composable
internal fun rememberCallServices(owner: String, online: Boolean, refresh: Int, route: Any?): CallServices? {
    if (!online || route == null) return null
    val app = LocalContext.current.applicationContext as MessengerApplication
    var services by remember(owner, refresh, route) { mutableStateOf<CallServices?>(null) }
    LaunchedEffect(owner, refresh, route) {
        services = app.repository.callServices(owner)
    }
    return services
}

@Composable
private fun MessengerCallsScreen(owner: String, state: MessengerState, open: (String) -> Unit,
    newGroup: () -> Unit, direct: (MessengerCallInvite) -> Unit, follow: (MessengerCallLink) -> Unit, close: () -> Unit) {
    val app = LocalContext.current.applicationContext as MessengerApplication
    val settings = app.alertPreferences
    val recents = app.calls.recents
    var relayOnly by remember { mutableStateOf(settings.relayOnly) }
    var reduceVideo by remember(owner) { mutableStateOf(settings.reduceCallVideo) }
    var discover by remember { mutableStateOf(settings.discoverNetworks) }
    var warning by remember { mutableStateOf<String?>(null) }
    var pasting by remember { mutableStateOf(false) }
    var paste by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var inviteTo by remember { mutableStateOf<String?>(null) }
    var hosting by remember(owner) { mutableStateOf(false) }
    var request by remember(owner) { mutableStateOf<GroupLink?>(null) }
    fun reviewLink(value: String?, failure: String) {
        val existing = value?.let { MessengerCallLink.parse(it) }
        val invitation = value?.let(::parseGroupLink)?.takeIf { it.callExpires != null }
        when {
            existing != null -> follow(existing)
            invitation != null -> {
                paste = ""
                pasting = false
                warning = null
                request = invitation
            }
            else -> warning = failure
        }
    }
    val online = state.connection == MessengerConnection.Synced
    var refresh by remember(owner) { mutableStateOf(0) }
    val web = remember(refresh) { runCatching { conferenceWebViewSupported() }.getOrDefault(false) }
    val route = callCheckRoute(owner)
    val services = rememberCallServices(owner, online, refresh, route)
    val checkingRelay = online && (relayOnly || refresh > 0)
    val relay = checkCallRelay(owner, checkingRelay, refresh, route)
    var sharing by remember(owner) { mutableStateOf<MessengerRoom?>(null) }
    val shortcuts = recents.recent(owner)
    val rooms = remember(state.rooms, shortcuts) {
        state.rooms.filter { it.permitsCallLink() }.sortedWith(compareByDescending<MessengerRoom> { it.hasConferenceCall }
            .thenBy { shortcuts.indexOf(it.id).takeIf { i -> i >= 0 } ?: 99 }.thenBy { it.title.lowercase() })
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = SecureFlagPolicy.SecureOn)) {
        VxCallsContent(
            rooms = rooms, online = online, shortcuts = shortcuts, relayOnly = relayOnly,
            discover = discover, services = services, web = web, relay = relay,
            pasting = pasting, warning = warning, open = open, newGroup = newGroup, close = close,
            host = { hosting = true },
            toggleLink = { pasting = !pasting; paste = ""; warning = null },
            call = { room, peer, video -> direct(newMessengerCallInvite(room.id, owner, peer, video)) },
            share = { sharing = it }, invite = { inviteTo = it },
            preferences = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Always relay private calls", Modifier.weight(1f))
                    Switch(checked = relayOnly, onCheckedChange = { next ->
                        val saved = settings.setRelayOnly(next)
                        relayOnly = settings.relayOnly
                        discover = settings.discoverNetworks
                        warning = if (saved) null else "Could not save this preference. Relay only is active for this session. Check it again after restarting."
                    }, modifier = Modifier.semantics { contentDescription = "Always relay private calls" })
                }
                Text("Hide your IP address from other phones on direct and three-person calls, including notification answers. The relay sees your IP and has limited capacity. If unavailable, calls stop. Larger conferences use a conference server.",
                    style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
                if (!relayOnly) Text("For a single direct call, choose Use relay for this call before calling or answering.",
                    style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
                HorizontalDivider(color = CallColors.raised)
                if (!relayOnly) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Help connect across networks", Modifier.weight(1f))
                        Switch(checked = discover, onCheckedChange = { next ->
                            val saved = settings.setDiscoverNetworks(next)
                            discover = settings.discoverNetworks
                            warning = if (saved) null else "Could not save network help. Check this setting again after restarting."
                        }, modifier = Modifier.semantics { contentDescription = "Help connect across networks" })
                    }
                    Text("Use on Wi-Fi or mobile data, including when answering from notifications. Cloudflare sees your IP address for discovery. The other phones and any available relay can see it too. Turning on Always relay clears this choice.",
                        style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
                }
                Column {
                    Text(when {
                        !online -> "Offline"
                        services == null -> "Checking group calls…"
                        services == CallServices.Both && web -> "Open a private group to check availability for up to $CONFERENCE_LIMIT callers."
                        services == CallServices.Both -> CallOption.Unsupported.description
                        services == CallServices.Unconfirmed -> CallOption.Unconfirmed.description
                        services == CallServices.Three -> "Private group calling needs the updated conference service."
                        else -> "Could not check group calling."
                    }, style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
                    TextButton(enabled = online && services != null && (!checkingRelay || relay != null),
                        onClick = { refresh++ }) { Text("Check call services") }
                }
                if (checkingRelay) Text(relayCheckText(relay), style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
                RelayAudioCheckButton(owner, online)
                Text(callTrialNotice(conference = false),
                    style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
                HorizontalDivider(color = CallColors.raised)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Use less data for video", Modifier.weight(1f))
                    Switch(checked = reduceVideo, onCheckedChange = { next ->
                        val saved = settings.setReduceCallVideo(next)
                        reduceVideo = settings.reduceCallVideo
                        warning = if (saved) null else "Could not save video quality. Check this setting after restarting."
                    }, modifier = Modifier.semantics { contentDescription = "Use less data for video" })
                }
                Text("Request a smaller picture and fewer frames from your camera on future calls. Incoming video still uses data. Audio and relay preferences stay the same.",
                    style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
                HorizontalDivider(color = CallColors.raised)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Remember calls while open", Modifier.weight(1f))
                    Switch(checked = recents.enabled(owner), onCheckedChange = { recents.setEnabled(owner, it) },
                        modifier = Modifier.semantics { contentDescription = "Remember calls while open" })
                }
                Text("Keep up to eight conversation shortcuts in memory until Messenger closes, locks or goes into the background. Switch this off to clear them.",
                    style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
            },
            linkTools = {
                OutlinedTextField(value = paste, onValueChange = { paste = it.take(449) }, singleLine = true,
                    label = { Text("Paste a Vellivex call link") }, modifier = Modifier.fillMaxWidth())
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    Button(enabled = !reading, onClick = {
                        reviewLink(paste.trim(), "Check the call link.")
                    }) { Text("Review link") }
                    TextButton(enabled = !reading, onClick = { paste = ""; warning = null; scanning = true }) {
                        Text(if (reading) "Reading…" else "Scan call QR code")
                    }
                }
            },
        )
    }
    if (scanning) Dialog(onDismissRequest = { scanning = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = MaterialTheme.shapes.large) {
            MessengerCamera(onCapture = { frame ->
                if (!scanning || reading) frame.bytes.fill(0) else {
                    scanning = false
                    reading = true
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        val link = try {
                            withContext(Dispatchers.Default) {
                                try {
                                    val bitmap = editorBitmap(frame.bytes)
                                    try { readContactQr(bitmap, 448) }
                                    finally { bitmap.recycle() }
                                } catch (_: IllegalArgumentException) { null }
                                catch (_: java.io.IOException) { null }
                            }
                        } finally { frame.bytes.fill(0); reading = false }
                        reviewLink(link, "Could not read a Vellivex call code.")
                    }
                }
            }, scanOnly = true, cancel = { scanning = false })
        }
    }
    sharing?.let { selected ->
        val current = rooms.singleOrNull { it.id == selected.id }
        if (current == null || !callOption(current, online, services, web, relayOnly, relay).mayShare) {
            LaunchedEffect(selected) { sharing = null; warning = "Check this conversation and your connection first." }
        } else ShareCallLink(selected, current, owner) { sharing = null }
    }
    val inviting = rooms.singleOrNull { it.id == inviteTo && it.canInvite }
    if (inviting != null) GroupLinkDialog(inviting, state, app.repository) { inviteTo = null }
    if (hosting) HostCallRequestDialog(owner, state, app.repository, services, relayOnly, relay) { hosting = false }
    request?.let { GroupRequestDialog(it, state, app.repository, openDirect = null) { request = null } }
}

@Composable
internal fun VxCallsContent(
    rooms: List<MessengerRoom>, online: Boolean, shortcuts: List<String> = emptyList(),
    relayOnly: Boolean = false, discover: Boolean = false, services: CallServices? = null,
    web: Boolean = false, relay: Boolean? = null, pasting: Boolean = false, warning: String? = null,
    open: (String) -> Unit = {}, newGroup: () -> Unit = {}, close: () -> Unit = {},
    toggleLink: () -> Unit = {}, call: (MessengerRoom, String, Boolean) -> Unit = { _, _, _ -> },
    share: (MessengerRoom) -> Unit = {}, invite: (String) -> Unit = {},
    host: () -> Unit = {},
    preferences: @Composable ColumnScope.() -> Unit = {}, linkTools: @Composable ColumnScope.() -> Unit = {},
) {
    var expanded by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize(), color = CallColors.night, contentColor = CallColors.white) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Calls", Modifier.weight(1f), fontSize = 31.sp, lineHeight = 38.sp,
                    fontWeight = FontWeight.Bold, letterSpacing = (-.8).sp)
                TextButton(onClick = close) { Text("Messages", color = CallColors.blue) }
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        DirectoryAction("New call group", CallSymbol.Group, CallColors.blue, Modifier.weight(1f), newGroup)
                        DirectoryAction("Open call link", CallSymbol.Link, CallColors.sky, Modifier.weight(1f), toggleLink)
                    }
                }
                if (pasting) item {
                    Column(Modifier.fillMaxWidth().background(CallColors.panel, RoundedCornerShape(20.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Open an encrypted conversation or review a request to join a new call group. Your microphone and camera stay off.",
                            style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
                        linkTools()
                    }
                }
                item {
                    Surface(onClick = host, color = CallColors.panel, shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.background(Brush.horizontalGradient(listOf(CallColors.blue.copy(alpha = .13f),
                            Color.Transparent))).padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(Modifier.size(40.dp).background(CallColors.raised, CircleShape),
                                contentAlignment = Alignment.Center) { CallIcon(CallSymbol.Lock, CallColors.blue) }
                            Column(Modifier.weight(1f)) {
                                Text("Host a three-person call", fontWeight = FontWeight.SemiBold, color = CallColors.white)
                                Text("15-minute request link · You approve who joins", color = CallColors.muted,
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.rotate(-90f), tint = CallColors.blue)
                        }
                    }
                }
                item {
                    Column(Modifier.fillMaxWidth().background(CallColors.panel, RoundedCornerShape(20.dp))) {
                        Surface(onClick = { expanded = !expanded }, color = Color.Transparent, shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.fillMaxWidth().semantics {
                                stateDescription = if (expanded) "Expanded" else "Collapsed"
                            }) {
                            Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.Settings, null, tint = CallColors.muted)
                                Column(Modifier.weight(1f)) {
                                    Text("Call settings", color = CallColors.white, fontWeight = FontWeight.SemiBold)
                                    Text(when {
                                        !online -> "Offline"
                                        relayOnly && relay == false -> "Relay unavailable"
                                        relayOnly -> "Relay only"
                                        discover -> "Network help on"
                                        else -> "Direct calls · Network help off"
                                    }, style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
                                }
                                Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.rotate(if (expanded) 180f else 0f),
                                    tint = CallColors.muted)
                            }
                        }
                        if (expanded) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp), content = preferences)
                    }
                    warning?.let { Text(it, Modifier.padding(top = 8.dp), color = CallColors.coral) }
                }
                item {
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Encrypted conversations", Modifier.weight(1f), fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.titleMedium)
                        Text(rooms.size.toString(), Modifier.background(CallColors.raised, CircleShape)
                            .padding(horizontal = 10.dp, vertical = 3.dp), style = MaterialTheme.typography.labelMedium,
                            color = CallColors.muted)
                    }
                }
                if (rooms.isEmpty()) item {
                    Column(Modifier.fillMaxWidth().background(CallColors.panel, RoundedCornerShape(22.dp)).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        CallIcon(CallSymbol.Lock, CallColors.blue, 32.dp)
                        Text("Open a conversation in Messages to make your first call.", color = CallColors.muted)
                        Button(onClick = close) { Text("Go to Messages") }
                    }
                }
                items(rooms, key = { it.id }) { room ->
                    val option = callOption(room, online, services, web, relayOnly, relay)
                    Column(Modifier.fillMaxWidth().background(CallColors.panel, RoundedCornerShape(22.dp)).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            VxAvatar(room.title, room.id, 46.dp, group = room.isGroup)
                            Column(Modifier.weight(1f)) {
                                Text(room.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text(if (room.isGroup) "${room.members.size} people" else room.peerId.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
                                if (room.hasConferenceCall || room.id in shortcuts)
                                    Text(if (room.hasConferenceCall) "Call in progress" else "Recent",
                                        style = MaterialTheme.typography.labelMedium, color = CallColors.blue)
                            }
                        }
                        if (option != CallOption.Private) Text(option.description, style = MaterialTheme.typography.bodySmall,
                            color = if (option.mayShare) CallColors.muted else CallColors.coral)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val peer = room.peerId
                            if (room.isGroup || peer == null) {
                                CallAction(if (option.mayShare) "Call options" else "Open chat", CallSymbol.Phone,
                                    Modifier.weight(1f)) { open(room.id) }
                            } else {
                                CallAction("Voice", CallSymbol.Phone, Modifier.weight(1f), enabled = option.mayShare) {
                                    call(room, peer, false)
                                }
                                CallAction("Video", CallSymbol.Video, Modifier.weight(1f), tint = CallColors.sky,
                                    enabled = option.mayShare) { call(room, peer, true) }
                            }
                            Surface(onClick = { share(room) }, enabled = option.mayShare,
                                color = CallColors.raised, shape = CircleShape,
                                modifier = Modifier.size(48.dp).semantics { contentDescription = "Share call link" }) {
                                Box(contentAlignment = Alignment.Center) {
                                    CallIcon(CallSymbol.Link, if (option.mayShare) CallColors.white else VxDisabled)
                                }
                            }
                        }
                        if (room.isGroup && room.canInvite) TextButton(onClick = { invite(room.id) }) {
                            Text("Invite members first")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DirectoryAction(label: String, symbol: CallSymbol, color: Color, modifier: Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = modifier, shape = RoundedCornerShape(22.dp), color = CallColors.panel) {
        Column(Modifier.background(Brush.linearGradient(listOf(color.copy(alpha = .20f), color.copy(alpha = .03f))))
            .padding(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Box(Modifier.size(40.dp).background(color, CircleShape), contentAlignment = Alignment.Center) {
                    CallIcon(symbol, CallColors.night, 24.dp)
                }
                Canvas(Modifier.size(54.dp, 26.dp)) {
                    val levels = listOf(.18f, .38f, .64f, .32f, .78f, 1f, .52f, .74f, .38f, .56f, .28f, .12f)
                    levels.forEachIndexed { i, level ->
                        val x = size.width * (i + .5f) / levels.size
                        val h = size.height * level * .45f
                        drawLine(color.copy(alpha = .55f), Offset(x, center.y - h), Offset(x, center.y + h),
                            2.4.dp.toPx(), cap = StrokeCap.Round)
                    }
                }
            }
            Text(label, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge, color = CallColors.white)
        }
    }
}

@Composable
private fun ShareCallLink(selected: MessengerRoom, current: MessengerRoom, owner: String, close: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as MessengerApplication
    var duration by remember(selected) { mutableStateOf(CallLinkDuration.Short) }
    var showCode by remember(selected, duration) { mutableStateOf(false) }
    var warning by remember(selected, duration) { mutableStateOf<String?>(null) }
    // Freeze group membership when the chooser opens. Never silently retarget a displayed code.
    val url = remember(selected, duration) { runCatching { MessengerCallLink.create(selected, duration = duration) }.getOrNull() }
    val link = remember(url) { url?.let { MessengerCallLink.parse(it) } }
    var expired by remember(link) { mutableStateOf(false) }
    LaunchedEffect(link) {
        if (link != null) delay((link.expiry - System.currentTimeMillis()).coerceIn(0L, duration.millis))
        expired = true
    }
    val usable = !expired && link?.resolve(listOf(current)) != null && selected.peerId == current.peerId
    AlertDialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Private call link") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(current.title, style = MaterialTheme.typography.titleMedium)
            Text("Only members of this conversation can use this link. Choose a link expiry of 15 minutes to 24 hours. Its lifetime starts now. Changing the duration creates a fresh link and leaves earlier links valid until they expire.")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (choice in CallLinkDuration.entries) FilterChip(selected = duration == choice,
                    onClick = { duration = choice }, label = { Text(choice.caption) })
            }
            if (!usable) Text("Link expired or membership changed. Close and check the chat.")
            else {
                TextButton(onClick = { showCode = !showCode }) { Text(if (showCode) "Hide QR code" else "Show QR code") }
                if (showCode && url != null) {
                    Text("On the other phone, choose Calls, Open call link, then Scan call QR code.")
                    val code = remember(url) { runCatching { renderContactCode(url).asImageBitmap() }.getOrNull() }
                    if (code != null) Image(code, "Private call QR code", Modifier.fillMaxWidth().height(190.dp))
                    else Text("Cannot display the code. Share the link instead.")
                }
            }
            warning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { Button(enabled = usable, onClick = {
            val state = app.repository.state.value
            if (state.userId != owner || state.recovery != MessengerRecovery.Ready ||
                state.connection != MessengerConnection.Synced || link?.resolve(state.rooms) != current || url == null) {
                warning = "Check the conversation and make a fresh link."
            } else try {
                val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
                context.startActivity(Intent.createChooser(share, "Share private call link"))
                close()
            } catch (_: RuntimeException) { warning = "Could not open the share menu." }
        }) { Text("Share") } },
        dismissButton = { TextButton(onClick = close) { Text("Close") } })
}

@Composable
internal fun MessengerCallLinkHost(state: MessengerState, available: Boolean, open: (String) -> Unit,
    direct: (MessengerCallInvite) -> Unit) {
    val activity = LocalActivity.current as? MainActivity ?: return
    val app = activity.application as MessengerApplication
    val owner = state.userId ?: return
    val calls = app.calls
    DisposableEffect(owner) { onDispose { calls.recents.clear(); calls.relayRoutes.clear() } }
    val gesture = activity.callGesture
    val link = gesture.link ?: return
    if (!available || calls.current != null || calls.groupCallActive) return
    var found by remember(link, owner) { mutableStateOf<String?>(null) }
    var looking by remember(link, owner) { mutableStateOf(true) }
    var expired by remember(link) { mutableStateOf(!link.current(System.currentTimeMillis())) }
    LaunchedEffect(link) {
        delay((link.expiry - System.currentTimeMillis()).coerceIn(0, CALL_LINK_LIFETIME + 60_000))
        expired = true
    }
    LaunchedEffect(link, state.rooms, owner) {
        found = withContext(Dispatchers.Default) { link.resolve(state.rooms)?.id }
        looking = false
    }
    val room = state.rooms.singleOrNull { it.id == found && it.permitsCallLink() }
    val online = state.connection == MessengerConnection.Synced
    var retry by remember(link) { mutableStateOf(0) }
    val inspect = room != null && online && !expired && !looking
    val route = callCheckRoute(owner)
    val services = rememberCallServices(owner, inspect && room?.isGroup == true, retry, route)
    val web = remember(retry) { runCatching { conferenceWebViewSupported() }.getOrDefault(false) }
    val relayOnly = app.alertPreferences.relayOnly
    val privateCall = room != null && (!room.isGroup || room.members.size == 3 && !room.hasConferenceCall)
    val offered = checkCallRelay(owner, inspect && privateCall && relayOnly, retry, route)
    val option = room?.let { callOption(it, online, services, web, relayOnly, offered) }
    fun close() { gesture.link = null }
    fun use(video: Boolean?) {
        val current = app.repository.state.value
        val target = room ?: return
        if (current.userId != owner || current.recovery != MessengerRecovery.Ready || current.connection != MessengerConnection.Synced ||
            current.rooms.none { it == target } || link.resolve(listOf(target)) == null) {
            close()
            return
        }
        close()
        if (video == null) open(target.id)
        else target.peerId?.let { direct(newMessengerCallInvite(target.id, owner, it, video)) }
    }
    AlertDialog(onDismissRequest = ::close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Private call link") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    expired -> Text("This call link has expired. Ask for a new link.")
                    !online -> Text("Connect to Messenger to check the call link.")
                    looking -> Text("Checking your encrypted conversations…")
                    room == null -> Text("No matching encrypted conversation. Check your group membership or ask for a new link.")
                    else -> {
                        Text(room.title, style = MaterialTheme.typography.titleMedium)
                        if (room.isGroup) Text("${room.members.size} members") else Text(room.peerId.orEmpty())
                        if (option != null) Text(option.description)
                        if (option == CallOption.NoService || option == CallOption.NoConference || option == CallOption.Unconfirmed ||
                            option == CallOption.RelayUnavailable || option == CallOption.ReviewConference) TextButton(onClick = { retry++ }) { Text("Check again") }
                        Text("The link alone cannot verify who shared it or start a call.")
                    }
                }
            }
        },
        confirmButton = {
            if (inspect && option == CallOption.ReviewConference) {
                Button(onClick = { use(null) }) { Text("Open group chat") }
            } else if (inspect && option?.mayShare == true) {
                if (room.isGroup) Button(onClick = { use(null) }) { Text("Open call options") }
                else Row {
                    TextButton(onClick = { use(false) }) { Text("Voice call") }
                    TextButton(onClick = { use(true) }) { Text("Video call") }
                }
            }
        },
        dismissButton = { TextButton(onClick = ::close) { Text("Cancel") } })
}
