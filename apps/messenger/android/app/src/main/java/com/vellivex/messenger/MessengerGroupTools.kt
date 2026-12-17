package com.vellivex.messenger

import android.content.Intent
import android.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.launch

@Composable
internal fun GroupSettingsDialog(room: MessengerRoom, state: MessengerState, repository: MatrixRepository, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var details by remember(room.id, state.userId) { mutableStateOf<GroupDetails?>(null) }
    var pending by remember(room.id, state.userId) { mutableStateOf<GroupChange?>(null) }
    var status by remember(room.id) { mutableStateOf("Checking group permissions…") }
    var labelEdit by remember(room.id) { mutableStateOf(false) }
    var memberLabel by remember(room.id) { mutableStateOf("") }
    var editing by remember(room.id) { mutableStateOf(false) }
    var renaming by remember(room.id) { mutableStateOf(false) }
    var newName by remember(room.id) { mutableStateOf("") }
    var description by remember(room.id) { mutableStateOf("") }
    var updating by remember { mutableStateOf(false) }
    var showLink by remember { mutableStateOf(false) }
    val blocked = state.userId?.let { repository.safetyPolicy(it) }?.blocked
    val paused = blocked == null || room.members.any { it.userId in blocked }
    LaunchedEffect(room.id, state.userId, room.members, room.title, paused) {
        pending = null
        details = null
        editing = false
        val current = repository.groupDetails(room.id)
        status = if (current == null) "Group settings are unavailable. Check sync and reopen the member list." else ""
        labelEdit = false
        renaming = false
        newName = current?.title.orEmpty()
        memberLabel = current?.members?.firstOrNull { it.userId == state.userId }?.label.orEmpty()
        description = current?.description.orEmpty()
        details = current
    }
    if (showLink) {
        GroupLinkDialog(room, state, repository) { showLink = false }
        return
    }
    val current = details?.takeIf { it.members == room.members }
    val change = pending?.takeIf { !paused || it.action == GroupEdit.Remove || it.action == GroupEdit.Demote }
    if (current != null && change != null) {
        val descriptionOfChange = when (change.action) {
            GroupEdit.Label -> "This replaces your display name in this group. Group members and the messaging server can see it. A change may interrupt a group call." +
                if (current.profile?.creator == current.actor) " You may need to enter the group name and description again." else ""
            GroupEdit.Promote -> "Make ${change.member} an admin? Admins can invite verified contacts, remove ordinary members and have Matrix moderation permissions."
            GroupEdit.Demote -> "Remove admin permissions from ${change.member}? They will stay in the group."
            GroupEdit.Remove -> "Remove ${change.member} from ${room.title}? They can keep earlier messages. They will need a new invitation to return."
            GroupEdit.AdminPosting -> "Allow only admins and the creator to post messages and reactions? This also restricts encrypted call invitations."
            GroupEdit.EveryonePosting -> "Allow all verified members to post messages again?"
            GroupEdit.Title, GroupEdit.Description -> when {
                current.unavailable -> "The old details are unavailable. Save this new name and clear the previous description for the group? Earlier copies may remain in members’ history."
                current.profile?.legacy == true -> "Move the name and description to encrypted group messages? Earlier names and descriptions may remain in the server’s history."
                else -> "Share the updated name and description with verified group members? Future verified joins also receive the latest details."
            }
        }
        AlertDialog(onDismissRequest = { if (!updating) pending = null },
            title = { Text("Confirm group change") },
            text = { Text(descriptionOfChange) },
            confirmButton = { TextButton(enabled = !state.busy && !updating, onClick = {
                updating = true
                scope.launch {
                    val ok = repository.editGroup(current, change)
                    updating = false
                    pending = null
                    details = null
                    status = if (ok) "Change accepted. Reopen group settings after sync to see the current details."
                        else "Could not apply this change. Check group permissions and reopen the member list."
                }
            }) { Text(if (updating) "Updating…" else "Confirm") } },
            dismissButton = { TextButton(onClick = { pending = null }, enabled = !updating) { Text("Cancel") } })
        return
    }
    AlertDialog(onDismissRequest = close, title = { Text("Group settings") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (status.isNotEmpty()) Text(status)
            if (current != null) {
                val actor = current.actor
                val roles = current.roles
                Text(room.title, fontWeight = FontWeight.Bold)
                if (paused) Text("Group updates are paused. Admins can still remove members and revoke admin permissions.")
                if (!paused && room.canReadHistory && current.description.isNotBlank()) Text(current.description)
                if (!paused && current.members.all { it.verified }) {
                    if (labelEdit) {
                        OutlinedTextField(memberLabel, { memberLabel = it.take(32) }, label = { Text("My group label") },
                            isError = !safeGroupLabel(memberLabel.trim()), modifier = Modifier.fillMaxWidth(), singleLine = true)
                        Text("Optional. Visible to the group and messaging server.", style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { pending = GroupChange(GroupEdit.Label, actor, memberLabel.trim()) },
                            enabled = safeGroupLabel(memberLabel.trim()) &&
                                memberLabel.trim() != current.members.single { it.userId == actor }.label.orEmpty()) {
                            Text(if (memberLabel.isBlank()) "Clear label" else "Save label")
                        }
                    } else TextButton(onClick = { labelEdit = true }) { Text("Edit my group label") }
                }
                val source = current.profile
                if (source?.legacy == true) Text("This older group has server-visible details. The creator can encrypt new updates.",
                    style = MaterialTheme.typography.bodySmall)
                if (!paused && source?.writable == true && roles.isOwner(actor) &&
                    (current.title.isNotBlank() || source.initial || current.unavailable)) {
                    if (current.unavailable) Text("Earlier details are unavailable. Wait for sync or enter a new name and clear the old description.",
                        style = MaterialTheme.typography.bodySmall)
                    if (renaming) {
                        val valid = normalizedGroupName(newName)?.takeIf(::validPrivateGroupName)
                        OutlinedTextField(newName, { newName = it.take(GROUP_MAX_NAME_LENGTH) }, label = { Text("Group name") },
                            isError = valid == null, modifier = Modifier.fillMaxWidth(), singleLine = true)
                        TextButton(onClick = { if (valid != null) pending = GroupChange(GroupEdit.Title, text = valid,
                            replaceUnavailable = current.unavailable) },
                            enabled = valid != null && (valid != current.title || source.legacy || source.initial)) {
                            Text(if (source.legacy) "Encrypt group details" else "Save name")
                        }
                    } else TextButton(onClick = { renaming = true }) {
                        Text(if (current.unavailable) "Replace unavailable details" else "Edit group name")
                    }
                    if (editing) {
                        OutlinedTextField(description, { description = it.take(240) }, label = { Text("Group description") },
                            isError = !safeGroupDescription(description), modifier = Modifier.fillMaxWidth(), singleLine = true)
                        TextButton(onClick = { pending = GroupChange(GroupEdit.Description, text = description.trim()) },
                            enabled = safeGroupDescription(description) && description.trim() != current.description) { Text("Save description") }
                    } else if (current.title.isNotBlank()) TextButton(onClick = { editing = true }) { Text("Edit description") }
                }
                Text(if (roles.restricted) "Posting is restricted" else "All verified members can post")
                val toggle = GroupChange(if (roles.restricted) GroupEdit.EveryonePosting else GroupEdit.AdminPosting)
                if (!paused && roles.allows(actor, toggle, current.members)) OutlinedButton(onClick = { pending = toggle }) {
                    Text(if (roles.restricted) "Allow everyone to post" else "Only admins can post")
                }
                if (roles.isAdmin(actor)) OutlinedButton(onClick = { showLink = true }) {
                    Text(if (paused) "Manage existing link" else "Group link and QR code")
                }
                HorizontalDivider()
                for (member in current.members) {
                    val id = member.userId
                    val label = if (member.membership == MessengerMembership.Invited) "Invited" else roles.role(id)
                    Text(id, fontWeight = FontWeight.Medium)
                    member.label?.let { Text("Member label · $it", style = MaterialTheme.typography.bodySmall) }
                    Text(if (id == actor) "You · $label" else label, style = MaterialTheme.typography.bodySmall)
                    for (action in listOf(GroupEdit.Promote, GroupEdit.Demote, GroupEdit.Remove)) {
                        if (paused && action == GroupEdit.Promote) continue
                        val candidate = GroupChange(action, id)
                        if (roles.allows(actor, candidate, current.members)) {
                            TextButton(onClick = { pending = candidate }, enabled = !state.busy) {
                                Text(when (action) {
                                    GroupEdit.Promote -> "Make admin"
                                    GroupEdit.Demote -> "Remove admin role"
                                    else -> if (member.membership == MessengerMembership.Invited) "Withdraw invitation" else "Remove member"
                                })
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Back to members") } })
}

@Composable
internal fun GroupLinkDialog(room: MessengerRoom, state: MessengerState, repository: MatrixRepository, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var link by remember(room.id, state.userId) { mutableStateOf("") }
    var notice by remember(room.id) { mutableStateOf("Loading…") }
    var ready by remember(room.id) { mutableStateOf(false) }
    suspend fun update(action: GroupLinkAction) {
        ready = false
        val next = repository.manageGroupLink(room.id, action)
        if (next != null) link = next
        notice = when {
            next == null -> "Could not update this link. Check your group permissions."
            link.isEmpty() -> "No active link on this phone."
            else -> "The link expires seven days after creation. Signing out or disabling it stops new approvals."
        }
        ready = true
    }
    LaunchedEffect(room.id, state.userId) { update(GroupLinkAction.Read) }
    AlertDialog(onDismissRequest = close, title = { Text("Group invitation link") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(room.title, fontWeight = FontWeight.Medium)
            Text("The link shares your ID. A verified contact can request an invitation in a private chat. Review each request on this phone.")
            if (link.isNotEmpty() && room.canInvite) {
                val qr = remember(link) {
                    val bits = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 480, 480)
                    createBitmap(bits.width, bits.height).also { bitmap ->
                        for (y in 0 until bits.height) for (x in 0 until bits.width)
                            bitmap[x, y] = if (bits[x, y]) Color.BLACK else Color.WHITE
                    }.asImageBitmap()
                }
                Image(qr, "Scan to request a group invitation", Modifier.size(220.dp))
                OutlinedButton(enabled = ready && room.canInvite && !state.busy, onClick = {
                    val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
                    context.startActivity(Intent.createChooser(share, "Share invitation link"))
                }) { Text("Share link") }
            }
            if (link.isNotEmpty()) {
                TextButton(enabled = ready && !state.busy, onClick = { scope.launch { update(GroupLinkAction.Revoke) } }) {
                    Text("Disable this link")
                }
            } else OutlinedButton(enabled = ready && room.canInvite && !state.busy,
                onClick = { scope.launch { update(GroupLinkAction.Create) } }) { Text("Create link") }
            Text(notice, style = MaterialTheme.typography.bodySmall)
            if (!room.canInvite) Text("Check membership, permissions and available space before sending more invitations.")
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Close") } })
}

@Composable
internal fun GroupRequestDialog(link: GroupLink, state: MessengerState, repository: MatrixRepository,
    openDirect: (String) -> Unit, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val direct = state.rooms.firstOrNull { !it.isGroup && it.encrypted && it.peerId == link.owner &&
        it.membership == MessengerMembership.Joined && it.peerVerified }
    var sent by remember(link.code, state.userId) { mutableStateOf(false) }
    var sending by remember(link.code, state.userId) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { if (!sending) close() }, title = { Text("Group invitation request") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(link.owner, fontWeight = FontWeight.Bold)
            Text(when {
                sent -> "Request sent. The admin can now send you a private group invitation."
                state.userId == link.owner -> "You created this link. Share it with a contact."
                direct == null -> "First open a direct conversation with this admin and verify each other. Reopen the link afterwards to request an invitation."
                else -> "Check the admin’s ID. Requesting an invitation sends them an encrypted message. You decide whether to join if they approve."
            })
        }
    }, confirmButton = {
        TextButton(enabled = !sending && !state.busy, onClick = {
            if (sent || state.userId == link.owner) close()
            else if (direct == null) openDirect(link.owner)
            else {
                sending = true
                scope.launch {
                    sent = repository.requestGroupInvite(link, direct.id)
                    sending = false
                }
            }
        }) { Text(when {
            sent || state.userId == link.owner -> "Done"
            direct == null -> "Open conversation"
            else -> "Request invitation"
        }) }
    }, dismissButton = { if (!sent) TextButton(onClick = close, enabled = !sending) { Text("Cancel") } })
}

@Composable
internal fun GroupRequestButton(message: MessengerMessage, state: MessengerState, repository: MatrixRepository) {
    val scope = rememberCoroutineScope()
    var review by remember(message.id) { mutableStateOf<GroupReview?>(null) }
    var notice by remember(message.id) { mutableStateOf("") }
    var waiting by remember(message.id) { mutableStateOf(false) }
    if (notice.isNotEmpty()) Text(notice) else TextButton(enabled = !waiting && !state.busy && state.canSend, onClick = {
        waiting = true
        scope.launch { review = repository.reviewGroupRequest(message.id); waiting = false }
    }) { Text("Review request") }
    val current = review ?: return
    fun decide(approve: Boolean) {
        waiting = true
        scope.launch {
            if (repository.decideGroupRequest(current, approve)) notice = if (approve) "Invitation sent." else "Request declined."
            review = null
            waiting = false
        }
    }
    AlertDialog(onDismissRequest = { if (!waiting) review = null }, title = { Text("Review group request") },
        text = { Text("Invite ${current.applicant} to ${current.title}? New encrypted names are shared after joining and verification. Accepting reserves a place until they respond.") },
        confirmButton = { TextButton(enabled = !waiting, onClick = { decide(true) }) { Text("Approve and invite") } },
        dismissButton = { TextButton(enabled = !waiting, onClick = { decide(false) }) { Text("Decline request") } })
}

@Composable
internal fun GroupMentionSuggestions(room: MessengerRoom, account: String?, draft: String, insert: (String) -> Unit) {
    val matches = remember(room.members, account, draft) { mentionSuggestions(draft, room, account) }
    if (matches.isNotEmpty()) {
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            items(matches.size) { index ->
                val item = matches[index]
                val replacement = draft.substringBeforeLast('@') + item + " "
                TextButton(enabled = replacement.encodeToByteArray().size <= 4096, onClick = { insert(replacement) }) { Text(item) }
            }
        }
    }
}
