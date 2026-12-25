package com.vellivex.messenger

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
internal fun ContactDirectoryEntry(owner: String, repository: MatrixRepository) {
    var show by remember(owner) { mutableStateOf(false) }
    OutlinedButton(onClick = { show = true }, modifier = Modifier.fillMaxWidth()) {
        Text("Username and invite link", fontWeight = FontWeight.SemiBold)
    }
    if (show) CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        ContactSettingsDialog(owner, request = { repository.contactSettings(owner, it) }) { show = false }
    }
}

@Composable
internal fun ContactSettingsDialog(owner: String, request: suspend (ContactChange?) -> DirectoryResult<ContactSettings>,
    close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var current by remember(owner) { mutableStateOf<ContactSettings?>(null) }
    var input by remember(owner) { mutableStateOf("") }
    var pending by remember(owner) { mutableStateOf<ContactChange?>(null) }
    var working by remember(owner) { mutableStateOf(true) }
    var error by remember(owner) { mutableStateOf<String?>(null) }
    var notice by remember(owner) { mutableStateOf<String?>(null) }
    suspend fun update(change: ContactChange?) {
        working = true
        pending = null
        error = null
        notice = null
        when (val result = request(change)) {
            is DirectoryResult.Ready -> {
                current = result.value
                input = result.value.username.orEmpty()
                notice = when (change?.edit) {
                    ContactEdit.SetName -> "Username saved."
                    ContactEdit.RemoveName -> "Username removed."
                    ContactEdit.Revoke -> "Previous link disabled."
                    ContactEdit.Reset -> "Your new link is ready."
                    null -> null
                }
            }
            is DirectoryResult.Failed -> {
                error = result.reason.explanation
                // An interrupted write can have succeeded. Discard any old QR and read the server again.
                if (result.reason !in setOf(DirectoryProblem.Taken, DirectoryProblem.Invalid, DirectoryProblem.Busy))
                    current = null
            }
        }
        working = false
    }
    LaunchedEffect(owner) { update(null) }
    // A token is displayed only here. No preference, saved instance or app clipboard stores it.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { close() }
    val prior = current
    val action = pending
    val secure = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    if (action != null && prior === action.before) {
        val title = when (action.edit) {
            ContactEdit.SetName -> "Use @${action.name}?"
            ContactEdit.RemoveName -> "Remove your username?"
            ContactEdit.Reset -> if (prior.linkActive) "Replace your invite link?" else "Create an invite link?"
            ContactEdit.Revoke -> "Disable your invite link?"
        }
        AlertDialog(onDismissRequest = { pending = null }, properties = secure, title = { Text(title) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(when (action.edit) {
                    ContactEdit.SetName -> "The service stores this name. People who know it can look up your full ID. Your previous name stops working and stays reserved."
                    ContactEdit.RemoveName -> "This name will stop finding you and stay reserved. Your invite link stays as it is."
                    ContactEdit.Reset -> "Anyone with the link on this messaging service can look up your ID until you replace or disable it. Any previous link stops working."
                    ContactEdit.Revoke -> "The link and its QR code will stop finding you. Your username stays as it is."
                })
                Text("Your full ID stays the same. This leaves existing conversations and invitations in place.",
                    style = MaterialTheme.typography.bodySmall)
            } }, confirmButton = {
                Button(enabled = !working, onClick = { if (!working && pending === action) scope.launch(start = CoroutineStart.UNDISPATCHED) { update(action) } }) {
                    Text(when (action.edit) {
                        ContactEdit.SetName -> "Save username"
                        ContactEdit.RemoveName -> "Remove username"
                        ContactEdit.Reset -> if (prior.linkActive) "Replace link" else "Create link"
                        ContactEdit.Revoke -> "Disable link"
                    })
                }
            }, dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } })
        return
    }
    AlertDialog(onDismissRequest = { if (!working) close() }, properties = secure,
        title = { Text("Username and invite link") }, text = {
            key(prior, working) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    notice?.let { Text(it, color = VxBlue, fontWeight = FontWeight.SemiBold) }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (working) Text(if (prior == null) "Checking this service…" else "Updating…")
                    else if (prior != null) {
                        prior.created?.let { invite ->
                            val bitmap = remember(invite) { renderContactCode(invite.url()).asImageBitmap() }
                            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Image(bitmap, "Revocable invitation QR code", Modifier.size(210.dp), filterQuality = FilterQuality.None)
                                Button(onClick = {
                                    val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                                        .putExtra(Intent.EXTRA_TEXT, invite.url())
                                    try { context.startActivity(Intent.createChooser(share, "Share your invite link")) }
                                    catch (_: android.content.ActivityNotFoundException) { error = "Couldn’t open the Android share menu." }
                                }) { Text("Share invite link") }
                                Text("Share it now. Leaving this screen or changing settings hides the code. You can replace the link later.",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Surface(Modifier.fillMaxWidth(), color = VxPanel, contentColor = VxWhite, shape = MaterialTheme.shapes.medium) {
                            Column(Modifier.vxContours().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    VxAvatar(prior.username ?: owner, owner, 34.dp)
                                    Text(prior.username?.let { "@$it" } ?: "No username", fontWeight = FontWeight.SemiBold)
                                }
                                Text("Optional. People on this service can find your ID using the exact username. Your email stays private.",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        val name = contactUsername(input)
                        OutlinedTextField(input, { if (it.length <= 64) { input = it; error = null; notice = null } },
                            label = { Text("Username") }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                            isError = input.isNotBlank() && name == null)
                        Text("Use 3–32 English letters, digits or underscores. Start with a letter. The vx_ prefix is reserved. Capitalisation is ignored. Up to 10 new names per day.",
                            style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = {
                            input = suggestedContactName()
                            notice = "Suggested on this phone. Availability is checked when you save. Your account ID stays the same."
                            error = null
                        }) { Text("Suggest a username") }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = name != null && name != prior.username,
                                onClick = { if (name != null) pending = ContactChange(ContactEdit.SetName, prior, name) }) {
                                Text("Save username")
                            }
                            if (prior.username != null) TextButton(onClick = { pending = ContactChange(ContactEdit.RemoveName, prior) }) {
                                Text("Remove username", color = VxCoral)
                            }
                        }
                        Surface(Modifier.fillMaxWidth(), color = VxPanel, contentColor = VxWhite, shape = MaterialTheme.shapes.medium) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    androidx.compose.material3.Icon(Icons.Outlined.Share, null, Modifier.size(20.dp), tint = VxBlue)
                                    Text(if (prior.linkActive) "Invite link active" else "Invite link off", fontWeight = FontWeight.SemiBold)
                                }
                                Text("Works with or without a username. Anyone with the link can look up your ID on this service. Disabling it cannot erase an ID someone has already seen.",
                                    style = MaterialTheme.typography.bodySmall)
                                OutlinedButton(onClick = { pending = ContactChange(ContactEdit.Reset, prior) }) {
                                    Text(if (prior.linkActive) "Replace link" else "Create link")
                                }
                                if (prior.linkActive) TextButton(onClick = { pending = ContactChange(ContactEdit.Revoke, prior) }) {
                                    Text("Disable link", color = VxCoral)
                                }
                            }
                        }
                        Text("Your original ID invitation and QR code keep working independently.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = close) { Text("Close") } },
        dismissButton = { if (!working) TextButton(onClick = { if (!working) scope.launch(start = CoroutineStart.UNDISPATCHED) { update(null) } }) { Text("Refresh") } })
}
