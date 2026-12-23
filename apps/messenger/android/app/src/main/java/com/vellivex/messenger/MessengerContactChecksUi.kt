package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.OutlinedTextField
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

@Composable
internal fun ContactChecksDialog(state: MessengerState, owner: String, open: (MessengerRoom) -> Unit, close: () -> Unit) {
    if (!state.canReviewContacts(owner)) return
    val contacts = remember(state.rooms, owner) { state.contactChecks(owner) }
    AlertDialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        containerColor = VxPanel, title = { Text("Contact checks", color = VxWhite) },
        text = {
            LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    val warnings = contacts.count { it.contactWarning() }
                    Text(when (warnings) {
                        0 -> "No local warnings in these chats"
                        1 -> "1 chat needs attention"
                        else -> "$warnings chats need attention"
                    }, color = if (warnings > 0) VxCoral else VxWhite, fontWeight = FontWeight.SemiBold)
                    Text("This phone checks both account keys in encrypted direct chats during sync, even when chats are closed. Archived chats are hidden here.",
                        color = VxMuted, style = MaterialTheme.typography.bodyMedium)
                    Text("Local checks can miss changes hidden by the server. Compare codes in person or through another trusted channel to confirm who you’re talking to.",
                        color = VxMuted, style = MaterialTheme.typography.bodySmall)
                    if (state.connection != MessengerConnection.Synced)
                        Text("Waiting for sync · These checks use keys already on this phone.", color = VxCoral)
                }
                if (contacts.isEmpty()) item { Text("No direct chats to review.", color = VxWhite) }
                items(contacts, key = { it.id }) { room ->
                    Surface(onClick = { open(room) }, enabled = !state.busy, shape = MaterialTheme.shapes.medium,
                        color = VxRaised, contentColor = VxWhite) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(room.contactCheckLabel(), fontWeight = FontWeight.SemiBold,
                                color = when {
                                    room.contactWarning() -> VxCoral
                                    room.peerVerified -> VxBlue
                                    else -> VxWhite
                                })
                            Text(room.peerId.orEmpty(), color = VxWhite)
                            if (room.contactWarning()) {
                                val help = if (room.contactComparison == ContactComparison.Unavailable)
                                    "Open this chat when connected to retry."
                                else "Compare and save the contact security code before sending."
                                Text(help, color = VxMuted, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close", color = VxBlue) } })
}

// Selection, text and progress are deliberately ephemeral, including when App Lock takes over.
@Composable
internal fun PrivateListDialog(state: MessengerState, owner: String, repository: MatrixRepository, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val active = remember(owner) { AtomicBoolean(false) }
    var selected by remember(owner) { mutableStateOf(emptyList<MessengerRoom>()) }
    var message by remember(owner) { mutableStateOf("") }
    var expiry by remember(owner) { mutableStateOf(ChatExpiry.Day) }
    var review by remember(owner) { mutableStateOf(false) }
    var sending by remember(owner) { mutableStateOf(false) }
    var sent by remember(owner) { mutableStateOf(0) }
    var finished by remember(owner) { mutableStateOf(false) }
    var worker by remember(owner) { mutableStateOf<Job?>(null) }
    fun stop() { active.set(false); worker?.cancel(); close() }
    LifecycleResumeEffect(owner) {
        active.set(true)
        onPauseOrDispose { active.set(false); worker?.cancel() }
    }
    val choices = remember(state.rooms, owner, state.connection) {
        state.contactChecks(owner).filter { state.matchesPrivateCopy(owner, it) }.distinctBy { it.peerId }
    }
    val valid = state.privateListReady(owner, selected) && privateCopyTextAllowed(message)
    AlertDialog(onDismissRequest = { if (!sending) stop() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        containerColor = VxPanel, title = { Text(if (review) "Review private copies" else "Private list", color = VxWhite) },
        text = {
            LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (finished || sending) {
                    item {
                        Text(if (sending) "Sending · $sent of ${selected.size}" else "Sent $sent of ${selected.size}", color = VxWhite)
                        if (finished && sent < selected.size) {
                            Text("Stopped at ${selected[sent].peerId}. Check that chat before retrying. A copy may have reached it. Later contacts were skipped.", color = VxCoral)
                        }
                    }
                } else if (review) {
                    item {
                        Text(message, color = VxWhite)
                        Text("Each copy lasts up to ${expiry.label}. Shorter chat timers still apply. Recipients can save copies.", color = VxMuted)
                        Text("Each reply goes to your direct chat. Keep this screen open. Sending a long list can take several minutes. The service can see the individual connections and timing. For manually saved codes, it will also receive a fresh key check.", color = VxMuted)
                        if (!valid) Text("A contact or connection changed. Go back and check the list.", color = VxCoral)
                    }
                    items(selected, key = { it.id }) { Text(it.peerId.orEmpty(), color = VxWhite) }
                } else {
                    item {
                        Text("Send one text in separate encrypted chats. Only this phone holds the list. It disappears when you leave.", color = VxMuted)
                        OutlinedTextField(value = message, onValueChange = { if (it.length <= 4096) message = it },
                            label = { Text("Message") }, maxLines = 5, modifier = Modifier.fillMaxWidth())
                        if (message.isNotBlank() && !privateCopyTextAllowed(message))
                            Text("Use plain text up to 4,096 bytes.", color = VxCoral)
                        TextButton(onClick = {
                            expiry = when (expiry) {
                                ChatExpiry.Day -> ChatExpiry.Week
                                ChatExpiry.Week -> ChatExpiry.Hour
                                else -> ChatExpiry.Day
                            }
                        }) { Text("Maximum time · ${expiry.label}") }
                        Text("Choose 2 to ${GROUP_MAX_MEMBERS - 1} contacts · ${selected.size} selected", color = VxWhite)
                        if (selected.isNotEmpty()) TextButton(onClick = { selected = emptyList() }) { Text("Clear selection") }
                        if (selected.any { !state.matchesPrivateCopy(owner, it) })
                            Text("A contact changed. Clear the selection and check the contact again.", color = VxCoral)
                        if (choices.size < 2) Text("Open two direct chats and wait for their keys to be checked.", color = VxMuted)
                    }
                    items(choices, key = { it.id }) { room ->
                        val chosen = selected.any { it.id == room.id }
                        Surface(onClick = {
                            selected = if (chosen) selected.filterNot { it.id == room.id } else selected + room
                        }, enabled = chosen || selected.size < GROUP_MAX_MEMBERS - 1, shape = MaterialTheme.shapes.medium,
                            color = VxRaised, contentColor = VxWhite) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Text((if (chosen) "✓  " else "") + room.title, color = if (chosen) VxBlue else VxWhite)
                                Text(room.peerId.orEmpty(), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            if (!finished && !sending) TextButton(enabled = valid && !state.busy, onClick = {
                if (!review) review = true
                else if (!sending && active.get() && repository.state.value.privateListReady(owner, selected)) {
                    val recipients = selected.toList()
                    val body = message
                    val maxAge = expiry
                    sending = true
                    worker = scope.launch {
                        for (recipient in recipients) {
                            if (!active.get() || !repository.state.value.matchesPrivateCopy(owner, recipient) ||
                                !repository.sendPrivateCopy(owner, recipient, body, maxAge) { active.get() }) break
                            sent++
                        }
                        message = ""
                        finished = true
                        sending = false
                    }
                }
            }) { Text(if (review) "Send ${selected.size} copies" else "Review") }
            else TextButton(onClick = { stop() }) { Text(if (sending) "Stop sending" else "Done") }
        }, dismissButton = {
            if (!sending && !finished) TextButton(onClick = { if (review) review = false else stop() }) {
                Text(if (review) "Back" else "Cancel")
            }
        })
}
