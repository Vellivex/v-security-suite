package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ACCOUNT_BLOCK_NOTICE = "The messaging server and devices signed in to this account can read the blocked contact or group ID. These lists are not end-to-end encrypted. Account blocks survive sign-out. Other phones apply changes after syncing. Older apps may still show messages."

private data class BlockEdit(val id: String, val group: Boolean, val accountWide: Boolean, val move: Boolean = false)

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
    var accountWide by remember(account, room.id, person) { mutableStateOf(false) }
    var linked by remember(account, room.id, target.eventId) { mutableStateOf(false) }
    var clearThrough by remember(account, room.id, target.eventId) { mutableStateOf<LinkedClear?>(null) }
    var pending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val expired = target.eventId != null && message == null
    val action = choice
    val enabled = !state.busy && !pending
    val changed = linked && action == SafetyChoice.Clear &&
        (clearThrough == null || clearThrough != LinkedClear.selected(room.id, state.messages))
    fun perform() {
        if (!enabled || expired || changed || action == null) return
        val clear = clearThrough.takeIf { action == SafetyChoice.Clear && linked }
        pending = true
        scope.launch {
            val success = when (action) {
                SafetyChoice.Block -> person != null && repo.changeBlock(account, person, group = false, block = true, accountWide = accountWide)
                SafetyChoice.Group -> repo.changeBlock(account, room.id, group = true, block = true, accountWide = accountWide)
                SafetyChoice.Hide, SafetyChoice.Clear, SafetyChoice.Retract ->
                    repo.removeMessage(account, room.id, target.eventId, action == SafetyChoice.Retract,
                        linked = (action == SafetyChoice.Hide || action == SafetyChoice.Clear) && linked, clear = clear)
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
                        if (state.messages.isNotEmpty()) TextButton(onClick = {
                            clearThrough = LinkedClear.selected(room.id, state.messages)
                            choice = SafetyChoice.Clear
                        }) { Text("Clear chat") }
                        if (room.isGroup) TextButton(onClick = { choice = SafetyChoice.Group }) { Text("Block group") }
                    }
                    if (person != null && message?.own != true) {
                        TextButton(onClick = { choice = SafetyChoice.Block }) { Text("Block contact") }
                    }
                    if (message?.own != true) TextButton(onClick = { choice = SafetyChoice.Report }) { Text("Report abuse") }
                }
                SafetyChoice.Block, SafetyChoice.Group -> {
                    Text(if (action == SafetyChoice.Block)
                        "Hide messages, calls and invitations from $person? Shared groups pause while this person is a member."
                    else "Hide this group, including messages, calls and invitations? You will remain a member.")
                    Text("Messages already queued may still be delivered.")
                    androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(accountWide, onCheckedChange = { accountWide = it }, enabled = enabled)
                        Text("Block across my devices")
                    }
                    Text(if (accountWide) ACCOUNT_BLOCK_NOTICE + " If sync fails, this phone will still block them until sign-out."
                        else "This phone only. The block ends when you unblock or sign out.")
                }
                SafetyChoice.Hide, SafetyChoice.Clear -> {
                    if ((action == SafetyChoice.Hide && message?.mayHideOnLinkedDevices() == true) ||
                        (action == SafetyChoice.Clear && clearThrough != null)) {
                        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Checkbox(checked = linked, onCheckedChange = { linked = it }, enabled = enabled)
                            Text(if (action == SafetyChoice.Clear) "Also clear on my linked devices" else "Also hide on my linked devices")
                        }
                    }
                    when {
                        changed -> Text("The chat changed. Cancel and reopen Clear chat to check the latest message.",
                            color = MaterialTheme.colorScheme.error)
                        action == SafetyChoice.Clear && linked -> {
                            val date = DateFormat.getDateTimeInstance().format(Date(checkNotNull(clearThrough).through))
                            Text("Hide this chat’s history through $date on this phone and request the same on your linked devices? Later messages stay visible. Other participants keep their copies.")
                            Text("Messenger sends the chat ID, last message ID and cutoff time through encrypted Note to Self, setting it up if needed. Older devices and devices offline for a long time can miss the request.")
                        }
                        action == SafetyChoice.Clear -> Text("Hide this chat’s history through the latest visible message on this phone?")
                        linked -> Text("Hide this message here and send its chat and message IDs through encrypted Note to Self? " +
                            "This sets up private notes if needed. Other participants keep their copy. " +
                            "Compatible devices hide the message when they sync the request. Offline or older devices can miss it.")
                        else -> Text("Hide this message on this phone only?")
                    }
                    Text("Copies may remain in encrypted storage, on other devices and in backups. Signing in again after sign-out may restore them.")
                }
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
                Button(enabled = enabled && !changed && (action != SafetyChoice.Report || reason != null), onClick = { perform() }) {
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
    ResetChatSharing(account, repo)
    if (DIRECTORY_PIN.isNotBlank() && BuildConfig.PRODUCTION_SERVER_URL == SEALED_ORIGIN &&
        Regex("@vx_[0-9a-f]{32}:messenger[.]vellivex[.]com").matches(account)) {
        AccountKeyWithdrawal(account, repo)
    }
    OldGroupSettings(account, repo)
    if (open) SafetySettingsDialog(account, repo) { open = false }
}

@Composable
private fun ResetChatSharing(account: String, repo: MatrixRepository) {
    val app = LocalContext.current.applicationContext as? MessengerApplication ?: return
    if (account.isBlank() || app.repository !== repo) return
    val scope = rememberCoroutineScope()
    var open by remember(account, repo) { mutableStateOf(false) }
    var working by remember(account, repo) { mutableStateOf(false) }
    var result by remember(account, repo) { mutableStateOf<String?>(null) }
    OutlinedButton(enabled = !working, onClick = { result = null; open = true }) {
        Text("Stop sharing chat activity")
    }
    if (!open) return
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { open = false }
    AlertDialog(
        onDismissRequest = { if (!working) open = false },
        title = { Text(if (result == null) "Turn sharing off in every chat?" else "Chat activity") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(result ?: "On this phone, turn off typing indicators, read receipts and optional delivery confirmations " +
                    "for messages and files in all chats and groups. You can turn each option back on in individual chats.")
                if (result == null) Text("This leaves other devices, updates already sent or in progress and ordinary server routing unchanged.")
            }
        },
        confirmButton = {
            if (result == null) Button(enabled = !working, onClick = {
                if (!working) {
                    working = true
                    scope.launch {
                        try {
                            val saved = withContext(Dispatchers.IO) {
                                app.alertPreferences.resetChatSharing { isActive && repo.state.value.userId == account }
                            }
                            result = if (saved) "Optional chat activity sharing is off for all chats on this phone."
                            else "Couldn’t confirm the change. Try again before restarting. Saved options may still apply."
                        } finally { working = false }
                    }
                }
            }) { Text(if (working) "Turning off…" else "Turn off") }
        },
        dismissButton = { TextButton(enabled = !working, onClick = { open = false }) {
            Text(if (result == null) "Cancel" else "Done")
        } })
}

@Composable
private fun AccountKeyWithdrawal(account: String, repo: MatrixRepository) {
    val scope = rememberCoroutineScope()
    var open by remember(account, repo) { mutableStateOf(false) }
    var working by remember(account, repo) { mutableStateOf(false) }
    var result by remember(account, repo) { mutableStateOf<String?>(null) }
    OutlinedButton(onClick = { result = null; open = true }, enabled = !working) {
        Text("Revoke published key")
    }
    if (!open) return
    AlertDialog(
        onDismissRequest = { if (!working) open = false },
        title = { Text(if (result == null) "Revoke your key listing?" else "Public key log") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(account)
                Text(result ?: "If your key is listed, this adds a permanent public revocation. " +
                    "All previous hashes stay public. Sealed texts with every contact pause until you publish again. " +
                    "Mailboxes remain open. This does not change your encryption key.")
            }
        },
        confirmButton = {
            if (result == null) Button(enabled = !working, onClick = {
                if (!working) {
                    working = true
                    scope.launch {
                        try {
                            result = when (repo.withdrawPublishedKey(account)) {
                                KeyLogWithdrawal.Inactive -> "This log shows no active listing for your account."
                                KeyLogWithdrawal.Revoked -> "The signed log confirms revocation. Previous hashes stay public."
                                KeyLogWithdrawal.Conflict -> "This log shows no active listing. Signed histories still disagree. " +
                                    "Sealed texts remain paused. Keep this phone signed in for review."
                                null -> repo.state.value.error ?: "Could not confirm revocation. Check again."
                            }
                        } finally { working = false }
                    }
                }
            }) { Text(if (working) "Checking…" else "Publish revocation") }
        },
        dismissButton = {
            TextButton(enabled = !working, onClick = { open = false }) {
                Text(if (result == null) "Cancel" else "Done")
            }
        })
}

@Composable
private fun SafetySettingsDialog(account: String, repo: MatrixRepository, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val sync by repo.blockSync.collectAsState()
    val policy = remember(account, sync.revision) { repo.safetyPolicy(account) }
    var devices by remember { mutableStateOf<List<SafetyDevice>?>(null) }
    var target by remember { mutableStateOf<SafetyDevice?>(null) }
    var email by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var challenge by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var edit by remember { mutableStateOf<BlockEdit?>(null) }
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
    val change = edit
    AlertDialog(onDismissRequest = { if (!busy) close() },
        title = { Text(when {
            item != null -> "Sign out a device"
            change?.move == true -> "Move block to account?"
            change != null -> "Unblock?"
            else -> "Blocks and devices"
        }) },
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
                        if (!secureSecretField("Eight-digit email code", code, { code = it }, !busy, 8, numeric = true)) {
                            OutlinedTextField(code, { value -> if (value.length <= 8 && value.all { it in '0'..'9' }) code = value },
                                singleLine = true, enabled = !busy, label = { Text("Eight-digit email code") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false),
                                visualTransformation = PasswordVisualTransformation())
                        }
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
                change != null -> {
                    Text(change.id)
                    Text(when {
                        change.move -> "Replace the phone-only block with an account block? Unblocking from another phone will then unblock it here too."
                        change.accountWide -> "Remove the account block on all your devices? Messages and invitations may reappear. Separate phone-only blocks stay in place."
                        else -> "Remove the block on this phone? Messages and invitations may reappear. Any account block stays in place."
                    })
                    if (change.accountWide) Text(ACCOUNT_BLOCK_NOTICE)
                    Button(enabled = !busy, onClick = { runAction {
                        val done = repo.changeBlock(account, change.id, change.group, change.move, change.accountWide)
                        if (done) edit = null
                        done
                    } }) { Text(if (change.move) "Move to account" else "Unblock") }
                }
                else -> {
                    Text("Blocked across devices", style = MaterialTheme.typography.titleMedium)
                    Text(if (sync.current) "Saved to your account. The server can read these IDs."
                        else "Showing the last saved list. Reconnect and refresh to check for changes.")
                    val global = policy?.accountBlocks
                    val accountEntries = global?.let { p -> p.users.map { it to false } + p.rooms.map { it to true } }.orEmpty()
                    if (accountEntries.isEmpty()) Text("No saved account blocks.")
                    for ((id, group) in accountEntries) {
                        Text((if (group) "Group " else "") + id)
                        TextButton(onClick = { edit = BlockEdit(id, group, true) }, enabled = !busy) {
                            Text("Unblock on account")
                        }
                    }
                    OutlinedButton(enabled = !busy, onClick = { runAction { repo.refreshBlocks(account) } }) {
                        Text("Refresh account blocks")
                    }
                    HorizontalDivider()
                    Text("Blocked on this phone", style = MaterialTheme.typography.titleMedium)
                    Text("Phone-only blocks end when you sign out.")
                    val entries = policy?.let { p -> p.phoneUsers.map { it to false } + p.phoneGroups.map { it to true } }.orEmpty()
                    if (entries.isEmpty()) Text("No phone-only blocks.")
                    for ((id, group) in entries) {
                        Text((if (group) "Group " else "") + id)
                        if ((id to group) !in accountEntries) {
                            TextButton(onClick = { edit = BlockEdit(id, group, true, move = true) }, enabled = !busy) {
                                Text("Move to account")
                            }
                        }
                        TextButton(onClick = { edit = BlockEdit(id, group, false) }, enabled = !busy) { Text("Unblock on phone") }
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
            if (item != null || change != null) TextButton(enabled = !busy, onClick = {
                edit = null
                target = null
                challenge = null
                email = ""
                code = ""
                notice = null
            }) { Text("Back") }
        })
}
