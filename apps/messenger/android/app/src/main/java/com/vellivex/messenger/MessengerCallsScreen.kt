package com.vellivex.messenger

import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.material3.FilterChip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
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
    val activity = LocalActivity.current as? MainActivity ?: return
    var visible by remember(owner) { mutableStateOf(false) }
    IconButton(onClick = { visible = true }) { Icon(Icons.Outlined.Call, "Calls") }
    if (visible) MessengerCallsScreen(owner, state, open = { visible = false; open(it) },
        newGroup = { visible = false; newGroup() }, direct = { visible = false; direct(it) },
        follow = { visible = false; activity.callGesture.link = it }, close = { visible = false })
}

@Composable
private fun rememberCallServices(owner: String, online: Boolean, refresh: Int): CallServices? {
    if (!online) return null
    val app = LocalContext.current.applicationContext
    var services by remember(owner, refresh) { mutableStateOf<CallServices?>(null) }
    LaunchedEffect(owner, refresh) {
        services = withContext(Dispatchers.IO) { MessengerGroupCallTransport(app, owner).options() }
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
    var discover by remember { mutableStateOf(settings.discoverNetworks) }
    var warning by remember { mutableStateOf<String?>(null) }
    var pasting by remember { mutableStateOf(false) }
    var paste by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var inviteTo by remember { mutableStateOf<String?>(null) }
    val online = state.connection == MessengerConnection.Synced
    var refresh by remember(owner) { mutableStateOf(0) }
    val web = remember(refresh) { runCatching { conferenceWebViewSupported() }.getOrDefault(false) }
    val services = rememberCallServices(owner, online, refresh)
    val checkingRelay = online && (relayOnly || refresh > 0)
    val relay = checkCallRelay(owner, checkingRelay, refresh)
    var sharing by remember(owner) { mutableStateOf<MessengerRoom?>(null) }
    val shortcuts = recents.recent(owner)
    val rooms = remember(state.rooms, shortcuts) {
        state.rooms.filter { it.permitsCallLink() }.sortedWith(compareByDescending<MessengerRoom> { it.hasConferenceCall }
            .thenBy { shortcuts.indexOf(it.id).takeIf { i -> i >= 0 } ?: 99 }.thenBy { it.title.lowercase() })
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 18.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Calls", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                    TextButton(onClick = close) { Text("Messages") }
                }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Always relay private calls", Modifier.weight(1f))
                            Switch(checked = relayOnly, onCheckedChange = { next ->
                                val saved = settings.setRelayOnly(next)
                                relayOnly = settings.relayOnly
                                discover = settings.discoverNetworks
                                warning = if (saved) null else "Could not save this preference. Relay only is active for this session. Check it again after restarting."
                            }, modifier = Modifier.semantics { contentDescription = "Always relay private calls" })
                        }
                        Text("Hide your IP address from the other phones on future direct and three-person calls. The relay sees it. Calls stop if the relay is unavailable. Larger conferences already use a conference server.",
                            style = MaterialTheme.typography.bodySmall)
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
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(when {
                                !online -> "Offline"
                                services == null -> "Checking group calls…"
                                services == CallServices.Both && web -> "Group service offers up to $CONFERENCE_LIMIT callers."
                                services == CallServices.Both -> CallOption.Unsupported.description
                                services == CallServices.Three -> "Three-person calls only for groups."
                                else -> "Could not check group calling."
                            }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(enabled = online && services != null && (!checkingRelay || relay != null),
                                onClick = { refresh++ }) { Text("Check call services") }
                        }
                        if (checkingRelay) Text(relayCheckText(relay), style = MaterialTheme.typography.bodySmall)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Remember calls while open", Modifier.weight(1f))
                            Switch(checked = recents.enabled(owner), onCheckedChange = { recents.setEnabled(owner, it) },
                                modifier = Modifier.semantics { contentDescription = "Remember calls while open" })
                        }
                        Text("Keep up to eight conversation shortcuts in memory until Messenger closes, locks or goes into the background. Switch this off to clear them.",
                            style = MaterialTheme.typography.bodySmall)
                        Row {
                            TextButton(onClick = newGroup) { Text("New call group") }
                            TextButton(onClick = { pasting = !pasting; paste = ""; warning = null }) { Text("Open call link") }
                        }
                        if (pasting) {
                            OutlinedTextField(value = paste, onValueChange = { paste = it.take(180) }, singleLine = true,
                                label = { Text("Paste a Vellivex call link") }, modifier = Modifier.fillMaxWidth())
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                Button(enabled = !reading, onClick = {
                                    val link = MessengerCallLink.parse(paste.trim())
                                    if (link == null) warning = "Check the call link." else follow(link)
                                }) { Text("Review link") }
                                TextButton(enabled = !reading, onClick = { paste = ""; warning = null; scanning = true }) {
                                    Text(if (reading) "Reading…" else "Scan call QR code")
                                }
                            }
                        }
                        warning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        HorizontalDivider()
                        Text("Verified conversations", style = MaterialTheme.typography.titleMedium)
                        Text("Choose a link expiry of 15 minutes to 24 hours. Only existing verified members can use a link. Opening it keeps your microphone and camera off.",
                            style = MaterialTheme.typography.bodySmall)
                        if (rooms.isEmpty()) Text("Verify a contact in Messages to make your first call.")
                    }
                    items(rooms, key = { it.id }) { room ->
                        Column {
                            Text(room.title, style = MaterialTheme.typography.titleMedium)
                            if (room.hasConferenceCall) Text("Call in progress", color = MaterialTheme.colorScheme.primary)
                            else if (room.id in shortcuts) Text("Recent", color = MaterialTheme.colorScheme.primary)
                            val option = callOption(room, online, services, web, relayOnly, relay)
                            Text(if (room.isGroup) "${room.members.size} people" else room.peerId.orEmpty(),
                                style = MaterialTheme.typography.bodySmall)
                            if (option != CallOption.Private) Text(option.description, style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                val peer = room.peerId
                                if (room.isGroup || peer == null) {
                                    TextButton(onClick = { open(room.id) }) { Text(if (option.mayShare) "Call options" else "Open chat") }
                                } else {
                                    for (video in listOf(false, true)) TextButton(
                                        enabled = option.mayShare,
                                        onClick = { direct(newMessengerCallInvite(room.id, owner, peer, video)) }
                                    ) { Text(if (video) "Video" else "Voice") }
                                }
                                TextButton(onClick = { sharing = room }, enabled = option.mayShare) { Text("Share call link") }
                            }
                            if (room.isGroup && room.canInvite) TextButton(onClick = { inviteTo = room.id }) {
                                Text("Invite members first")
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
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
                                    try { readContactQr(bitmap)?.let { MessengerCallLink.parse(it) } }
                                    finally { bitmap.recycle() }
                                } catch (_: IllegalArgumentException) { null }
                                catch (_: java.io.IOException) { null }
                            }
                        } finally { frame.bytes.fill(0); reading = false }
                        if (link == null) warning = "Could not read a Vellivex call code." else follow(link)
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
            Text("Only verified members can use this link. Its lifetime starts now. Changing the duration creates a fresh link and leaves earlier links valid until they expire.")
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
    DisposableEffect(owner) { onDispose { calls.recents.clear() } }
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
    val services = rememberCallServices(owner, inspect && room?.isGroup == true, retry)
    val web = remember(retry) { runCatching { conferenceWebViewSupported() }.getOrDefault(false) }
    val relayOnly = app.alertPreferences.relayOnly
    val privateCall = room != null && (!room.isGroup || room.members.size == 3 && !room.hasConferenceCall)
    val offered = checkCallRelay(owner, inspect && privateCall && relayOnly, retry)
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
                    looking -> Text("Checking your verified conversations…")
                    room == null -> Text("No matching verified conversation. Check your group membership or ask for a new link.")
                    else -> {
                        Text(room.title, style = MaterialTheme.typography.titleMedium)
                        if (room.isGroup) Text("${room.members.size} members") else Text(room.peerId.orEmpty())
                        if (option != null) Text(option.description)
                        if (option == CallOption.NoService || option == CallOption.NoConference ||
                            option == CallOption.RelayUnavailable) TextButton(onClick = { retry++ }) { Text("Check again") }
                        Text("The link alone cannot verify who shared it or start a call.")
                    }
                }
            }
        },
        confirmButton = {
            if (inspect && option?.mayShare == true) {
                if (room.isGroup) Button(onClick = { use(null) }) { Text("Open call options") }
                else Row {
                    TextButton(onClick = { use(false) }) { Text("Voice call") }
                    TextButton(onClick = { use(true) }) { Text("Video call") }
                }
            }
        },
        dismissButton = { TextButton(onClick = ::close) { Text("Cancel") } })
}
