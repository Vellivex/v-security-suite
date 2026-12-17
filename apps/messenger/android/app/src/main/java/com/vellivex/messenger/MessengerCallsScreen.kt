package com.vellivex.messenger

import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.horizontalScroll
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
import kotlinx.coroutines.Dispatchers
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
private fun MessengerCallsScreen(owner: String, state: MessengerState, open: (String) -> Unit,
    newGroup: () -> Unit, direct: (MessengerCallInvite) -> Unit, follow: (MessengerCallLink) -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as MessengerApplication
    val settings = app.alertPreferences
    val recents = app.calls.recents
    var relayOnly by remember { mutableStateOf(settings.relayOnly) }
    var warning by remember { mutableStateOf<String?>(null) }
    var pasting by remember { mutableStateOf(false) }
    var paste by remember { mutableStateOf("") }
    var inviteTo by remember { mutableStateOf<String?>(null) }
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
                                warning = if (saved) null else "Could not save this preference. Relay only is active for this session. Check it again after restarting."
                            }, modifier = Modifier.semantics { contentDescription = "Always relay private calls" })
                        }
                        Text("Hide your IP address from the other phones on future direct and three-person calls. The relay sees it. Calls stop if the relay is unavailable. Larger conferences already use a conference server.",
                            style = MaterialTheme.typography.bodySmall)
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
                            Button(onClick = {
                                val link = MessengerCallLink.parse(paste.trim())
                                if (link == null) warning = "Check the call link." else follow(link)
                            }) { Text("Review link") }
                        }
                        warning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        HorizontalDivider()
                        Text("Verified conversations", style = MaterialTheme.typography.titleMedium)
                        Text("Call links work for 24 hours with existing verified members. They never add contacts or turn on your microphone.",
                            style = MaterialTheme.typography.bodySmall)
                        if (rooms.isEmpty()) Text("Verify a contact in Messages to make your first call.")
                    }
                    items(rooms, key = { it.id }) { room ->
                        Column {
                            Text(room.title, style = MaterialTheme.typography.titleMedium)
                            if (room.hasConferenceCall) Text("Call in progress", color = MaterialTheme.colorScheme.primary)
                            else if (room.id in shortcuts) Text("Recent", color = MaterialTheme.colorScheme.primary)
                            Text(if (room.isGroup) "${room.members.size} people · up to 20 on a call" else room.peerId.orEmpty(),
                                style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                val peer = room.peerId
                                if (room.isGroup || peer == null) {
                                    TextButton(onClick = { open(room.id) }) { Text("Call options") }
                                } else {
                                    for (video in listOf(false, true)) TextButton(
                                        enabled = state.connection == MessengerConnection.Synced,
                                        onClick = { direct(newMessengerCallInvite(room.id, owner, peer, video)) }
                                    ) { Text(if (video) "Video" else "Voice") }
                                }
                                TextButton(onClick = {
                                    val current = app.repository.state.value
                                    val allowed = current.rooms.singleOrNull { it.id == room.id && it.permitsCallLink() }
                                    if (current.userId != owner || current.recovery != MessengerRecovery.Ready ||
                                        current.connection != MessengerConnection.Synced || allowed != room) {
                                        warning = "Reconnect and check this conversation first."
                                    } else try {
                                        val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                                            .putExtra(Intent.EXTRA_TEXT, MessengerCallLink.create(room))
                                        context.startActivity(Intent.createChooser(share, "Share private call link"))
                                    } catch (_: RuntimeException) { warning = "Could not open the share menu." }
                                }, enabled = state.connection == MessengerConnection.Synced) { Text("Share call link") }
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
    val inviting = rooms.singleOrNull { it.id == inviteTo && it.canInvite }
    if (inviting != null) GroupLinkDialog(inviting, state, app.repository) { inviteTo = null }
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    expired -> Text("This call link has expired. Ask for a new link.")
                    !online -> Text("Connect to Messenger to check the call link.")
                    looking -> Text("Checking your verified conversations…")
                    room == null -> Text("No matching verified conversation. Check your group membership or ask for a new link.")
                    else -> {
                        Text(room.title, style = MaterialTheme.typography.titleMedium)
                        Text(if (room.isGroup) "Review the group and choose voice or video in the chat." else room.peerId.orEmpty())
                        Text("The link alone cannot verify who shared it or start a call.")
                    }
                }
            }
        },
        confirmButton = {
            if (!expired && online && room != null && !looking) {
                if (room.isGroup) Button(onClick = { use(null) }) { Text("Open call options") }
                else Row {
                    TextButton(onClick = { use(false) }) { Text("Voice call") }
                    TextButton(onClick = { use(true) }) { Text("Video call") }
                }
            }
        },
        dismissButton = { TextButton(onClick = ::close) { Text("Cancel") } })
}
