package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

internal data class SafetyTarget(val eventId: String? = null)
private enum class SafetyChoice(val label: String) {
    Block("Block contact"), Group("Block group"), Hide("Delete for me"), Retract("Delete for everyone"),
    Clear("Clear chat"), Report("Report abuse"), Sent("Report submitted")
}

@Composable
internal fun MessengerSafetyDialog(repo: MatrixRepository, state: MessengerState, room: MessengerRoom,
    target: SafetyTarget, close: () -> Unit) {
    val account = state.userId ?: return
    val message = target.eventId?.let { id -> state.messages.firstOrNull { it.id == id } }
    val person = message?.takeUnless { it.own }?.sender ?: room.peerId ?:
        room.members.singleOrNull { room.membership == MessengerMembership.Invited && it.userId != account }?.userId
    val scope = rememberCoroutineScope()
    var choice by remember { mutableStateOf<SafetyChoice?>(null) }
    var reason by remember { mutableStateOf<SafetyReport?>(null) }
    var pending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val expired = target.eventId != null && message == null
    val action = choice
    val enabled = !state.busy && !pending
    fun perform() {
        if (!enabled || expired || action == null) return
        pending = true
        scope.launch {
            val success = when (action) {
                SafetyChoice.Block -> person != null && repo.changeBlock(account, person, group = false, block = true)
                SafetyChoice.Group -> repo.changeBlock(account, room.id, group = true, block = true)
                SafetyChoice.Hide, SafetyChoice.Clear, SafetyChoice.Retract ->
                    repo.removeMessage(account, room.id, target.eventId, action == SafetyChoice.Retract)
                SafetyChoice.Report -> reason?.let { repo.reportSafety(account, room.id, target.eventId, it) } == true
                SafetyChoice.Sent -> true
            }
            pending = false
            failed = !success
            if (success) {
                if (action == SafetyChoice.Report) choice = SafetyChoice.Sent else close()
            }
        }
    }
    AlertDialog(onDismissRequest = { if (!pending) close() },
        title = { Text(action?.label ?: if (target.eventId == null) "Chat safety" else "Message safety") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (expired && !pending && action != SafetyChoice.Sent) Text("This message is no longer available.")
            else when (action) {
                null -> {
                    Text(room.title)
                    if (message != null) {
                        TextButton(onClick = { choice = SafetyChoice.Hide }) { Text("Delete for me") }
                        if (message.canRequestRetraction(System.currentTimeMillis())) {
                            TextButton(onClick = { choice = SafetyChoice.Retract }) { Text("Delete for everyone") }
                        }
                    } else {
                        if (state.messages.isNotEmpty()) TextButton(onClick = { choice = SafetyChoice.Clear }) { Text("Clear chat") }
                        if (room.isGroup) TextButton(onClick = { choice = SafetyChoice.Group }) { Text("Block group") }
                    }
                    if (person != null && message?.own != true) {
                        TextButton(onClick = { choice = SafetyChoice.Block }) { Text("Block contact") }
                    }
                    if (message?.own != true) TextButton(onClick = { choice = SafetyChoice.Report }) { Text("Report abuse") }
                }
                SafetyChoice.Block -> Text("Block $person on this phone? Their messages, calls and invitations will be hidden. Shared groups will pause while they are a member. Messages you already queued may still reach them. The block lasts until you unblock them or sign out.")
                SafetyChoice.Group -> Text("Hide this group, including messages, calls and invitations, until you unblock it or sign out on this phone? You will remain a member. Messages you already queued may still reach the group.")
                SafetyChoice.Hide, SafetyChoice.Clear -> Text(
                    (if (action == SafetyChoice.Clear) "Hide this chat’s history through the latest visible message?" else "Hide this message on this phone?") +
                        " Copies may remain in encrypted storage, on other devices and in backups. Signing in again after sign-out may restore them.")
                SafetyChoice.Retract -> Text("Ask the server to remove this message from the conversation for everyone? Previously saved copies, uploads and backups may remain.")
                SafetyChoice.Report -> {
                    Text("Choose a reason. Your report shares your account, the conversation and any selected message ID with the server moderator. It does not include message text or attachments.")
                    for (option in SafetyReport.entries) TextButton(onClick = { reason = option }, enabled = enabled) {
                        Text((if (reason == option) "✓ " else "") + option.label)
                    }
                }
                SafetyChoice.Sent -> Text("The server accepted your report.")
            }
            if (pending && action == SafetyChoice.Retract) Text("Waiting for confirmation from the messaging service…")
            if (failed) Text(state.error ?: "Could not confirm this action. Check your connection.", color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = {
            if (action != null && action != SafetyChoice.Sent && !expired) {
                Button(enabled = enabled && (action != SafetyChoice.Report || reason != null), onClick = { perform() }) {
                    Text(if (pending) "Working…" else if (action == SafetyChoice.Report) "Send report" else action.label)
                }
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !pending) {
            Text(if (action == SafetyChoice.Sent) "Done" else "Cancel")
        } })
}

@Composable
internal fun MessengerSafetySettings(account: String, repo: MatrixRepository) {
    var open by remember(account) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) { Text("Blocked contacts and devices") }
    if (open) SafetySettingsDialog(account, repo) { open = false }
}

@Composable
private fun SafetySettingsDialog(account: String, repo: MatrixRepository, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var policy by remember { mutableStateOf(repo.safetyPolicy(account)) }
    var devices by remember { mutableStateOf<List<SafetyDevice>?>(null) }
    var target by remember { mutableStateOf<SafetyDevice?>(null) }
    var email by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var challenge by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var unblock by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { code = "" }
    fun runAction(action: suspend () -> Boolean) {
        if (busy) return
        busy = true
        notice = null
        scope.launch {
            try {
                if (!action()) notice = repo.state.value.error ?: "Could not confirm the change. Refresh and try again."
            } finally { code = ""; busy = false }
        }
    }
    val item = target
    val pendingUnblock = unblock
    AlertDialog(onDismissRequest = { if (!busy) close() },
        title = { Text(if (item != null) "Sign out a device" else if (pendingUnblock != null) "Unblock?" else "Blocks and devices") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                item != null -> {
                    Text("Sign out device ${item.id}? This stops further syncing. Copies already saved on that device may remain.")
                    if (challenge == null) {
                        OutlinedTextField(email, { email = it.take(254) }, enabled = !busy, singleLine = true, label = { Text("Account email") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false))
                        Button(enabled = !busy && isValidMessengerEmail(email.trim()), onClick = {
                            runAction { challenge = repo.requestSafetyRemoval(account, item.id, email); challenge != null }
                        }) { Text("Email me a sign-out code") }
                    } else {
                        OutlinedTextField(code, { value -> if (value.length <= 8 && value.all { it in '0'..'9' }) code = value },
                            singleLine = true, enabled = !busy, label = { Text("Eight-digit email code") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false),
                            visualTransformation = PasswordVisualTransformation())
                        Button(enabled = code.length == 8 && !busy, onClick = {
                            runAction {
                                val removed = repo.confirmSafetyRemoval(account, item.id, requireNotNull(challenge), code)
                                if (removed) {
                                    target = null
                                    devices = devices?.filterNot { it.id == item.id }
                                    challenge = null
                                    email = ""
                                    notice = "Device signed out."
                                }
                                removed
                            }
                        }) { Text("Confirm sign-out") }
                    }
                }
                pendingUnblock != null -> {
                    Text("Messages and invitations for ${pendingUnblock.first} may reappear.")
                    Button(enabled = !busy, onClick = { runAction {
                        val done = repo.changeBlock(account, pendingUnblock.first, pendingUnblock.second, false)
                        if (done) { policy = repo.safetyPolicy(account); unblock = null }
                        done
                    } }) { Text("Unblock") }
                }
                else -> {
                    Text("Blocked on this phone", style = MaterialTheme.typography.titleMedium)
                    val entries = policy?.let { p -> p.blocked.map { it to false } + p.blockedGroups.map { it to true } }.orEmpty()
                    if (entries.isEmpty()) Text("No blocked contacts or groups.")
                    for (entry in entries) {
                        Text((if (entry.second) "Group " else "") + entry.first)
                        TextButton(onClick = { unblock = entry }, enabled = !busy) { Text("Unblock") }
                    }
                    HorizontalDivider()
                    Text("Linked devices", style = MaterialTheme.typography.titleMedium)
                    Text("Check the device ID before signing out another phone.")
                    OutlinedButton(enabled = !busy, onClick = { runAction {
                        devices = repo.safetyDevices(account)
                        devices != null
                    } }) { Text(if (devices == null) "Show linked devices" else "Refresh devices") }
                    for (device in devices.orEmpty()) {
                        Text(if (device.current) "This phone" else device.name.ifBlank { "Linked device" })
                        Text(device.id)
                        device.lastSeen?.let { Text("Last seen ${DateFormat.getDateTimeInstance().format(Date(it))}") }
                        if (!device.current) TextButton(enabled = !busy, onClick = { target = device; notice = null }) {
                            Text("Sign out this device")
                        }
                    }
                }
            }
            if (busy) Text("Working…")
            notice?.let { Text(it) }
        } }, confirmButton = { TextButton(enabled = !busy, onClick = close) { Text("Done") } },
        dismissButton = {
            if (item != null || pendingUnblock != null) TextButton(enabled = !busy, onClick = {
                unblock = null
                target = null
                challenge = null
                email = ""
                code = ""
                notice = null
            }) { Text("Back") }
        })
}
