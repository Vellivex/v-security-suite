package com.vellivex.messenger

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Keep the legacy public ID QR flow. A contact code for comparing keys, a call QR,
// or an unrelated website must never be interpreted as a contact invitation.
internal fun readContactInvitation(value: String?): String? {
    if (value == null || value.length > 448) return null
    return ContactInvite.parse(value)?.url() ?: vellivexInvitationContact(value)
}

// The parent immediately dispatches these links to GroupRequestDialog,
// never to contact lookup or automatic creation. Call QRs stay in Calls.
internal fun readConversationInvitation(value: String?): String? {
    val input = value ?: return null
    return parseGroupLink(input)?.takeIf { it.callExpires == null }?.url() ?: readContactInvitation(input)
}

@Composable
internal fun StartContactDialog(account: String, repository: MatrixRepository, contact: String, external: Boolean,
    edit: (String) -> Unit, newGroup: () -> Unit, create: (String) -> Unit, close: () -> Unit) {
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        ContactLookupDialog(contact, external, edit, newGroup, create, close,
            lookup = { repository.lookUpContact(account, it) },
            confirm = { expected ->
                val result = repository.confirmContact(expected)
                if (result is DirectoryResult.Ready && expected.existingRoom != null &&
                    (repository.state.value.userId != account || !repository.openRoom(result.value)))
                    DirectoryResult.Failed(DirectoryProblem.Changed)
                else result
            })
    }
}

@Composable
internal fun ContactLookupDialog(contact: String, external: Boolean, edit: (String) -> Unit,
    newGroup: () -> Unit, create: (String) -> Unit, close: () -> Unit,
    lookup: suspend (ContactLookup) -> DirectoryResult<ReviewedContact>,
    confirm: suspend (ReviewedContact) -> DirectoryResult<String>) {
    val scope = rememberCoroutineScope()
    val query = remember(contact) { ContactLookup.parse(contact) }
    val direct = remember(contact) { matrixUserId(contact) }
    var reviewed by remember(contact) { mutableStateOf<ReviewedContact?>(null) }
    var error by remember(contact) { mutableStateOf<String?>(null) }
    var scanning by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    val secure = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (query != null || reviewed != null || scanning) close()
    }
    if (scanning) {
        Dialog(onDismissRequest = { scanning = false }, properties = secure) {
            Surface(shape = MaterialTheme.shapes.large) {
                MessengerCamera(onCapture = { frame ->
                    if (!scanning || working) frame.bytes.fill(0) else {
                        scanning = false
                        working = true
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            val value = try {
                                withContext(Dispatchers.Default) {
                                    try {
                                        val bitmap = editorBitmap(frame.bytes)
                                        try { readConversationInvitation(readContactQr(bitmap, 448)) }
                                        finally { bitmap.recycle() }
                                    } catch (_: RuntimeException) { null }
                                    catch (_: java.io.IOException) { null }
                                }
                            } finally { frame.bytes.fill(0); working = false }
                            if (value == null) error = "Couldn’t read a Vellivex invitation. Ask for their ID or invite link QR code."
                            else edit(value)
                        }
                    }
                }, scanOnly = true, cancel = { scanning = false })
            }
        }
        return
    }
    val result = reviewed
    var identityChecked by remember(result) { mutableStateOf(false) }
    val maySubmit = result == null || result.existingRoom != null || identityChecked
    AlertDialog(onDismissRequest = { if (!working) close() }, properties = secure,
        title = { Text(if (result == null) "Start a conversation" else "Check the contact ID", fontWeight = FontWeight.Bold) },
        text = {
            key(result) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (result != null) {
                        Surface(Modifier.fillMaxWidth(), color = VxPanel, contentColor = VxWhite, shape = MaterialTheme.shapes.medium) {
                            Column(Modifier.fillMaxWidth().vxContours().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                VxAvatar(result.peer, result.peer, 42.dp)
                                Text(result.query.username?.let { "@$it" } ?: "Invite link", color = VxBlue, fontWeight = FontWeight.SemiBold)
                                Text(result.peer, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        Text("Confirm this exact ID with the person over a trusted channel. A username or link alone cannot verify who owns an account.")
                        Text(if (result.existingRoom == null)
                            "Sending an invitation reveals your ID to this person. After they accept, use Verify contact before messaging."
                            else "You already have a conversation for this ID. Opening it leaves any pending invitation for you to review.",
                            style = MaterialTheme.typography.bodySmall)
                        if (result.existingRoom == null) Row(Modifier.fillMaxWidth()
                            .toggleable(identityChecked, enabled = !working, role = Role.Checkbox, onValueChange = { identityChecked = it })
                            .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Checkbox(checked = identityChecked, onCheckedChange = null)
                            Text("I checked this contact ID", style = MaterialTheme.typography.bodyMedium)
                        }
                        TextButton(enabled = !working, onClick = { reviewed = null; error = null }) { Text("Back") }
                    } else if (query?.link != null) {
                        Text("Revocable invite link", fontWeight = FontWeight.SemiBold, color = VxBlue)
                        Text(query.link.origin, style = MaterialTheme.typography.bodyMedium)
                        Text("Look up this link on your signed-in service to see the full contact ID. No invitation is sent during lookup.")
                        if (!external) TextButton(enabled = !working, onClick = { edit("") }) { Text("Choose another contact") }
                    } else {
                        if (!external) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                            .background(VxPanel).clickable(role = Role.Button, enabled = !working, onClick = newGroup).padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            VxAvatar("", "", 42.dp, group = true)
                            Text("New group", Modifier.weight(1f), fontWeight = FontWeight.SemiBold, color = VxWhite)
                            Icon(Icons.Outlined.Add, null, tint = VxBlue)
                        }
                        Text(if (external) "Check the contact ID from this invitation, then tap Continue."
                            else "Enter an exact username, full contact ID or invitation link.", color = VxMuted)
                        OutlinedTextField(contact, { if (it.length <= 512) edit(it) }, enabled = !working,
                            label = { Text("Contact ID or link") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                        if (query?.username != null) Text("Look up @${query.username} on this service. You’ll see their ID before deciding whether to invite them.",
                            style = MaterialTheme.typography.bodySmall)
                        else if (contact.isNotBlank() && direct == null)
                            Text("Check the username or paste the complete invitation.", style = MaterialTheme.typography.bodySmall)
                        if (!external) OutlinedButton(enabled = !working, onClick = { error = null; scanning = true },
                            modifier = Modifier.fillMaxWidth()) { Text("Scan invitation QR code") }
                    }
                }
            }
        }, confirmButton = {
            Button(enabled = !working && maySubmit && (query != null || direct != null), onClick = {
                if (!working && maySubmit) {
                    if (query == null && direct != null) create(direct)
                    else if (query != null) {
                        working = true
                        error = null
                        scope.launch {
                            try {
                                if (result == null) {
                                    when (val response = lookup(query)) {
                                        is DirectoryResult.Ready -> reviewed = response.value
                                        is DirectoryResult.Failed -> error = response.reason.explanation
                                    }
                                } else {
                                    when (val response = confirm(result)) {
                                        is DirectoryResult.Ready -> close()
                                        is DirectoryResult.Failed -> { reviewed = null; error = response.reason.explanation }
                                    }
                                }
                            } finally { working = false }
                        }
                    }
                }
            }) {
                Text(when {
                    working -> "Checking…"
                    result?.existingRoom != null -> "Open conversation"
                    result != null -> "Send invitation"
                    query != null -> "Look up"
                    else -> "Continue"
                })
            }
        }, dismissButton = { TextButton(enabled = !working, onClick = close) { Text("Cancel") } })
}
