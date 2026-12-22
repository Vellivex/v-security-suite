package com.vellivex.messenger

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
internal fun HostCallRequestDialog(owner: String, state: MessengerState, repository: MatrixRepository,
    services: CallServices?, relayOnly: Boolean, relay: Boolean?, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val online = state.connection == MessengerConnection.Synced
    val contacts = remember(owner, state.rooms) {
        state.rooms.filter { it.callRequestBinding(owner) != null }.sortedBy { it.title.lowercase() }
    }
    var active by remember(owner) { mutableStateOf<GroupLinkStatus?>(null) }
    var choice by remember(owner) { mutableStateOf<MessengerRoom?>(null) }
    var search by remember(owner) { mutableStateOf("") }
    var waiting by remember(owner) { mutableStateOf(true) }
    var notice by remember(owner) { mutableStateOf("") }
    var showCode by remember(owner) { mutableStateOf(false) }
    val reason = when {
        !online -> "Reconnect to create or share a link."
        services == null || relayOnly && relay == null -> "Checking call services…"
        !services.trio -> "Check group call services in Call settings."
        relayOnly && relay != true -> "The call relay is unavailable. Check again in Call settings."
        else -> null
    }
    suspend fun update(action: GroupLinkAction, selected: MessengerRoom? = null) {
        waiting = true
        showCode = false
        val next = repository.callRequestStatus(owner, action, selected)
        if (next != null) active = next
        notice = when {
            next == null -> repository.state.value.error ?: "Could not check this call link."
            action == GroupLinkAction.Revoke -> "Link disabled. Pending requests can no longer be approved."
            else -> ""
        }
        waiting = false
    }
    LaunchedEffect(owner, online) { update(GroupLinkAction.Read) }
    val expiry = active?.expires ?: 0L
    LaunchedEffect(owner, expiry) {
        if (expiry == 0L) return@LaunchedEffect
        delay((expiry - System.currentTimeMillis()).coerceIn(0L, CALL_REQUEST_LIFETIME))
        if (expiry == active?.expires) {
            active = GroupLinkStatus()
            showCode = false
            notice = "The request link expired."
        }
    }
    val enabled = !waiting && !state.busy
    val selected = choice
    val booked = active
    val current = remember(contacts, booked?.companionBinding) {
        booked?.companionBinding?.let { binding -> contacts.singleOrNull { it.callRequestBinding(owner) == binding } }
    }
    val canShare = enabled && reason == null && current != null && booked != null &&
        booked.url.isNotEmpty() && booked.expires > System.currentTimeMillis()
    val picked = selected?.let { guest ->
        contacts.singleOrNull { it.id == guest.id && it.contactKeyRevision == guest.contactKeyRevision }
    }
    AlertDialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Host a three-person call") },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (booked == null) {
                if (waiting) Text("Checking for an active link…")
                else TextButton(onClick = { scope.launch { update(GroupLinkAction.Read) } }) { Text("Check link again") }
            } else if (expiry > 0L) {
                val ends = remember(expiry) { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(expiry)) }
                Text("One approval · Expires at $ends", color = CallColors.blue, fontWeight = FontWeight.SemiBold)
                if (current == null) {
                    Text("The selected conversation has changed. Check the contact before creating another link.")
                } else {
                    Text("Your first guest", style = MaterialTheme.typography.labelLarge)
                    HostGuest(current, false, true) {}
                    Text("Share the link with a different verified contact. It shows your ID and hides the first guest’s ID. Open the request in Messages on this phone to review both people.")
                    CallAction("Share request link", CallSymbol.Link, Modifier.fillMaxWidth(),
                        enabled = canShare, solid = true) {
                        waiting = true
                        scope.launch {
                            val latest = repository.callRequestStatus(owner, GroupLinkAction.Read)
                            if (latest != booked || parseGroupLink(booked.url)?.current() != true) {
                                notice = "The link or conversation changed. Reopen Calls to check."
                                showCode = false
                            } else try {
                                val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, booked.url)
                                context.startActivity(Intent.createChooser(intent, "Share call request link"))
                            } catch (_: RuntimeException) { notice = "Could not open the share menu." }
                            waiting = false
                        }
                    }
                    TextButton(enabled = canShare, onClick = { showCode = !showCode }) {
                        Text(if (showCode) "Hide QR code" else "Show QR code")
                    }
                    if (showCode && canShare) {
                        val qr = remember(booked.url) { runCatching { renderContactCode(booked.url).asImageBitmap() }.getOrNull() }
                        if (qr != null) {
                            Image(qr, "Call request QR code", Modifier.fillMaxWidth().height(210.dp))
                            Text("On the other phone, choose Calls, Open call link, then Scan call QR code.",
                                style = MaterialTheme.typography.bodySmall)
                        } else Text("Could not display the code. Share the link instead.")
                    }
                }
                Text("Disabling stops approvals. Invitations already sent remain valid.",
                    style = MaterialTheme.typography.bodySmall)
                TextButton(enabled = enabled, onClick = { scope.launch { update(GroupLinkAction.Revoke) } }) {
                    Text("Disable this link")
                }
            } else if (picked != null) {
                Text("First guest", style = MaterialTheme.typography.labelLarge)
                HostGuest(picked, enabled, true) { choice = null }
                TextButton(enabled = enabled, onClick = { choice = null }) { Text("Choose another contact") }
                Text("Send the link to a second verified contact. Once you approve their request, both people get an invitation to a new encrypted group. No earlier chat is shared.")
                Text("The link includes your ID and works for one approval on this phone. The server and members can see group membership. Everyone must join and verify before calling. The group stays until you leave.",
                    style = MaterialTheme.typography.bodySmall)
                CallAction("Create 15-minute link", CallSymbol.Link, Modifier.fillMaxWidth(),
                    enabled = enabled && reason == null, solid = true) {
                    scope.launch { update(GroupLinkAction.CreateOnce, picked) }
                }
            } else {
                Text("Choose your first guest, then share a request link with a second person. You review both IDs before anyone receives a group invitation.")
                if (selected != null) Text("The selected contact changed. Choose again.")
                val distinct = remember(contacts) { contacts.distinctBy { it.peerId } }
                if (distinct.size < 2) {
                    Text("Verify two different contacts in Messages before hosting a three-person call.")
                } else {
                    OutlinedTextField(value = search, onValueChange = { search = it.take(255) },
                        modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Search verified contacts") })
                    val results = remember(distinct, search) { distinct.filter { groupContactMatches(it, search) } }
                    if (results.isEmpty()) Text("No verified contact matches.")
                    results.take(12).forEach { guest ->
                        HostGuest(guest, enabled, false) { choice = guest }
                    }
                    if (results.size > 12) Text("Search to narrow down ${results.size} contacts.")
                }
            }
            if (reason != null) Text(reason, style = MaterialTheme.typography.bodySmall)
            if (notice.isNotEmpty()) Text(notice, style = MaterialTheme.typography.bodySmall)
        } },
        confirmButton = { TextButton(onClick = close) { Text("Close") } })
}

@Composable
private fun HostGuest(room: MessengerRoom, enabled: Boolean, selected: Boolean, choose: () -> Unit) {
    Surface(onClick = choose, enabled = enabled, shape = RoundedCornerShape(18.dp),
        color = if (selected) CallColors.blue.copy(alpha = .15f) else CallColors.raised,
        modifier = Modifier.fillMaxWidth().semantics {
            stateDescription = if (selected) "First guest" else "Verified contact"
        }) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            VxAvatar(room.title, room.id, 38.dp)
            Column(Modifier.weight(1f)) {
                Text(room.title, fontWeight = FontWeight.SemiBold, color = CallColors.white)
                Text(room.peerId.orEmpty(), style = MaterialTheme.typography.bodySmall, color = CallColors.muted)
            }
        }
    }
}
