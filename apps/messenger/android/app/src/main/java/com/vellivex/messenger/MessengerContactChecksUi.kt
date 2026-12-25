package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

@Composable
internal fun ContactChecksDialog(state: MessengerState, owner: String, open: (MessengerRoom) -> Unit, close: () -> Unit) {
    if (!state.canReviewContacts(owner)) return
    val app = LocalContext.current.applicationContext as? MessengerApplication
    val contacts = remember(state.rooms, owner) { state.contactChecks(owner) }
    val pending = remember(contacts) { contacts.filter { it.contactReviewStatus().needsReview } }
    var reviewOnly by remember(owner) { mutableStateOf(false) }
    val visible = if (reviewOnly) pending else contacts
    AlertDialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        containerColor = VxPanel, title = { Text("Contact checks", color = VxWhite) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().testTag("contact-review-rows"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    val warnings = pending.count { it.contactWarning() }
                    if (contacts.isNotEmpty()) Text(when (pending.size) {
                        0 -> "No outstanding checks on this phone"
                        1 -> "1 chat needs review"
                        else -> "${pending.size} chats need review"
                    }, color = if (warnings > 0) VxCoral else VxWhite, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (warnings > 0) Text(if (warnings == 1) "Sending paused in 1 chat" else "Sending paused in $warnings chats",
                        color = VxCoral, style = MaterialTheme.typography.bodyMedium)
                    if (state.connection != MessengerConnection.Synced)
                        Text("Waiting for sync · These checks use keys already on this phone.", color = VxCoral)
                    Text("Open a chat to check its contact. Compare codes in person or through a separate channel you trust.",
                        color = VxMuted, style = MaterialTheme.typography.bodySmall)
                    if (reviewOnly || (pending.isNotEmpty() && pending.size < contacts.size)) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = !reviewOnly, onClick = { reviewOnly = false },
                                label = { Text("All (${contacts.size})") })
                            FilterChip(selected = reviewOnly, onClick = { reviewOnly = true },
                                label = { Text("Needs review (${pending.size})") })
                        }
                    }
                }
                if (app != null && app.repository.state.value.userId == owner) item {
                    VerifiedOnlySetting(app, owner, state.busy)
                }
                if (contacts.isEmpty()) item { Text("No direct chats to review.", color = VxWhite) }
                items(visible, key = { it.id }) { room ->
                    val status = room.contactReviewStatus()
                    Surface(onClick = { open(room) }, enabled = !state.busy, shape = MaterialTheme.shapes.medium,
                        color = VxRaised, contentColor = VxWhite) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(room.contactReviewLabel(), fontWeight = FontWeight.SemiBold,
                                color = when {
                                    room.contactWarning() -> VxCoral
                                    !status.needsReview -> VxBlue
                                    else -> VxWhite
                                })
                            Text(room.peerId.orEmpty(), color = VxWhite)
                            Text(status.guidance, color = VxMuted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                item {
                    Text("This phone watches keys in encrypted direct chats during sync. It can miss changes hidden by the server. Archived chats are hidden here.",
                        color = VxMuted, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close", color = VxBlue) } })
}

@Composable
private fun VerifiedOnlySetting(app: MessengerApplication, owner: String, busy: Boolean) {
    val scope = rememberCoroutineScope()
    val revision by app.alertPreferences.revision.collectAsState()
    val strict = remember(owner, revision) { app.alertPreferences.verifiedOnly }
    val maximum = remember(owner, revision) { VGuardMaximum.selected(app) }
    var confirmOff by remember(owner, strict) { mutableStateOf(false) }
    var failed by remember(owner) { mutableStateOf(false) }
    fun save(value: Boolean) {
        confirmOff = false
        failed = false
        scope.launch { failed = !app.repository.setVerifiedOnly(owner, value) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(selected = maximum || strict, enabled = !busy && !maximum, onClick = {
            if (strict) confirmOff = true else save(true)
        }, label = { Text("Require verified contacts") })
        Text(if (maximum) "Maximum Protection requires Verify contact in the chat menu. Saving a comparison alone cannot allow messages or calls. Your usual setting applies again when you leave Maximum Protection."
            else if (strict) "On for this sign-in. Use Verify contact, or open Contact security code in the chat menu. Compare all four lines through a trusted channel or scan the other phone in person. Save the match on each phone."
            else "Off. This phone can accept first keys automatically. Switch on to pause unverified chats, including existing ones, until you verify together or save a matching pair of codes.",
            color = VxMuted, style = MaterialTheme.typography.bodySmall)
        if (confirmOff && !maximum) {
            Text("Allow automatic first keys again? Queued messages may resume.", color = VxCoral)
            TextButton(enabled = !busy, onClick = { save(false) }) { Text("Allow first keys") }
            TextButton(onClick = { confirmOff = false }) { Text("Keep verification required") }
        }
        if (failed) Text("Could not confirm this change. Check the setting before sending.", color = VxCoral)
    }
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
    val unconfirmed = selected.count { it.firstContact }
    var checkedRecipients by remember(owner) { mutableStateOf<List<MessengerRoom>?>(null) }
    var sending by remember(owner) { mutableStateOf(false) }
    var sent by remember(owner) { mutableStateOf(0) }
    var finished by remember(owner) { mutableStateOf(false) }
    var worker by remember(owner) { mutableStateOf<Job?>(null) }
    fun stop() { active.set(false); worker?.cancel(); close() }
    LifecycleResumeEffect(owner) {
        active.set(true)
        onPauseOrDispose {
            active.set(false)
            checkedRecipients = null
            worker?.cancel()
        }
    }
    val choices = remember(state.rooms, owner, state.connection) {
        state.contactChecks(owner).filter { state.matchesPrivateCopy(owner, it) }.distinctBy { it.peerId }
    }
    val valid = state.privateListReady(owner, selected) && privateCopyTextAllowed(message)
    LaunchedEffect(review, valid, selected) { checkedRecipients = null }
    val confirmed = !review || selected.privateCopyAcknowledged(checkedRecipients)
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
                        if (unconfirmed > 0 && valid) {
                            Text(if (unconfirmed == 1) "1 contact still needs verification." else "$unconfirmed contacts still need verification.",
                                color = VxCoral, fontWeight = FontWeight.SemiBold)
                            Text("For sensitive messages, verify each person in their direct chat first.", color = VxMuted)
                        }
                        if (!valid) Text("A contact or connection changed. Go back and check the list.", color = VxCoral)
                    }
                    items(selected, key = { it.id }) { room ->
                        Column {
                            Text(room.peerId.orEmpty(), color = VxWhite)
                            if (room.firstContact) Text(room.contactReviewLabel(), color = VxCoral,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (unconfirmed > 0 && valid) item {
                        FilterChip(selected = checkedRecipients == selected, onClick = {
                            checkedRecipients = if (checkedRecipients == selected) null else selected.toList()
                        }, label = { Text("Include the unverified contacts above") })
                    }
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
                                if (room.firstContact) Text(room.contactReviewLabel(), color = VxCoral,
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            if (!finished && !sending) TextButton(enabled = valid && confirmed && !state.busy, onClick = {
                if (!review) {
                    checkedRecipients = null
                    review = true
                }
                else if (!sending && selected.privateCopyAcknowledged(checkedRecipients) && active.get() &&
                    repository.state.value.privateListReady(owner, selected)) {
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
