package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private fun verifiedContacts(state: MessengerState): List<MessengerRoom> = state.rooms.filter { room ->
    !room.isGroup && room.encrypted && room.peerVerified && room.membership == MessengerMembership.Joined &&
        room.peerId != null && room.peerId != state.userId
}.distinctBy { it.peerId }.sortedBy { it.title.lowercase() }

internal fun groupContactMatches(room: MessengerRoom, search: String): Boolean {
    val term = search.trim()
    return term.isEmpty() || room.title.contains(term, ignoreCase = true) || room.peerId?.contains(term, ignoreCase = true) == true
}

@Composable
private fun GroupContactSearch(search: String, enabled: Boolean, change: (String) -> Unit) {
    OutlinedTextField(value = search, onValueChange = { change(it.take(256)) }, enabled = enabled,
        label = { Text("Search contacts") }, singleLine = true, modifier = Modifier.fillMaxWidth())
}

@Composable
internal fun NewGroupDialog(state: MessengerState, creating: Boolean, close: () -> Unit, create: (String, List<String>) -> Unit) {
    var name by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val contacts = remember(state.rooms, state.userId) { verifiedContacts(state) }
    val shown = remember(contacts, search) { contacts.filter { groupContactMatches(it, search) } }
    val invitees = contacts.mapNotNull { it.peerId }.filter { it in selected }
    val validName = normalizedGroupName(name)?.takeIf(::validPrivateGroupName)
    AlertDialog(onDismissRequest = { if (!creating) close() }, title = { Text("New group") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(value = name, onValueChange = { if (it.length <= GROUP_MAX_NAME_LENGTH) name = it },
                    enabled = !creating, singleLine = true, label = { Text("Group name") }, modifier = Modifier.fillMaxWidth(),
                    isError = name.isNotBlank() && validName == null)
                Text("The name and messages are encrypted. The server can see who belongs to the group. Invitations show a generic name until members join and verify each other.",
                    style = MaterialTheme.typography.bodySmall)
                if (contacts.size < 2) {
                    Text("Verify at least two contacts in direct conversations before creating a group.")
                } else {
                    Text("Choose 2–${GROUP_MAX_MEMBERS - 1} verified contacts · ${invitees.size} selected", fontWeight = FontWeight.Medium)
                }
                if (contacts.isNotEmpty()) GroupContactSearch(search, !creating) { search = it }
                if (search.isNotBlank() && shown.isEmpty()) Text("No matching verified contacts.")
                for (contact in shown) {
                    val id = requireNotNull(contact.peerId)
                    val checked = id in invitees
                    Row(Modifier.fillMaxWidth().toggleable(value = checked, enabled = !creating && (checked || invitees.size < GROUP_MAX_MEMBERS - 1),
                        role = Role.Checkbox, onValueChange = { selected = if (it) invitees.toSet() + id else invitees.toSet() - id })
                        .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Checkbox(checked = checked, onCheckedChange = null)
                        Column {
                            Text(contact.title, fontWeight = FontWeight.Medium)
                            Text(id, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (validName != null) create(validName, invitees) },
                enabled = !creating && !state.busy && validName != null && validGroupInvitees(state.userId, invitees)) {
                Text(if (creating) "Creating…" else "Create group")
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !creating) { Text("Cancel") } })
}

@Composable
internal fun GroupMembersDialog(room: MessengerRoom, state: MessengerState, close: () -> Unit,
    direct: (String) -> Unit, leave: () -> Unit, invite: (String, (Boolean) -> Unit) -> Unit,
    repository: MatrixRepository? = null) {
    val joined = room.membership == MessengerMembership.Joined
    var settings by remember(room.id, state.userId) { mutableStateOf(false) }
    if (settings && joined && repository != null) {
        GroupSettingsDialog(room, state, repository) { settings = false }
        return
    }
    val members = remember(room.members, state.userId) {
        room.members.sortedWith(compareBy({ it.membership != MessengerMembership.Joined }, { it.userId != state.userId }, { it.userId }))
    }
    val canAdd = joined && room.canInvite && members.size < GROUP_MAX_MEMBERS
    var adding by remember(room.id) { mutableStateOf(false) }
    var lastInvite by remember(room.id) { mutableStateOf<String?>(null) }
    if (adding && canAdd) {
        val candidates = remember(state.rooms, state.userId, members) {
            val existing = members.mapTo(mutableSetOf()) { it.userId }
            verifiedContacts(state).filter { requireNotNull(it.peerId) !in existing }
        }
        GroupInviteDialog(candidates, state.busy, cancel = { adding = false }, invite = { id, complete ->
            invite(id) { sent ->
                if (sent) { adding = false; lastInvite = id }
                complete(sent)
            }
        })
        return
    }
    AlertDialog(onDismissRequest = close, title = { Text("Group members") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!joined) Text("Check the inviter’s ID. You can see the full member list after you join.",
                    style = MaterialTheme.typography.bodySmall)
                if (room.title == PRIVATE_GROUP_NAME) Text("The name appears after members are verified and the creator’s device shares it.",
                    style = MaterialTheme.typography.bodySmall)
                if (joined && room.canReadHistory) {
                    Text("${members.size} of $GROUP_MAX_MEMBERS places used, including pending invitations.", style = MaterialTheme.typography.bodySmall)
                }
                if (canAdd) OutlinedButton(onClick = { lastInvite = null; adding = true }, enabled = !state.busy) { Text("Add member") }
                if (joined && repository != null) OutlinedButton(onClick = { settings = true }, enabled = !state.busy) {
                    Text("Group settings")
                }
                lastInvite?.let { Text("Invitation sent to $it.", style = MaterialTheme.typography.bodySmall) }
                for (member in members) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(member.userId, fontWeight = FontWeight.Medium)
                        member.label?.let { Text("Member label · $it", style = MaterialTheme.typography.bodySmall) }
                        val membership = if (member.membership == MessengerMembership.Invited) "Invited" else "Joined"
                        val status = when {
                            member.userId == state.userId -> "You"
                            member.verified -> "Verified"
                            else -> "Unverified"
                        }
                        Text("$membership · $status", style = MaterialTheme.typography.bodySmall)
                        if (member.userId != state.userId && !member.verified) {
                            val existing = state.rooms.any { !it.isGroup && it.encrypted && it.peerId == member.userId }
                            TextButton(onClick = { direct(member.userId) }, enabled = !state.busy) {
                                Text(if (existing) "Open direct conversation" else "Invite to direct conversation")
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Done") } },
        dismissButton = { if (joined) TextButton(onClick = leave, enabled = !state.busy) { Text("Leave group") } })
}

@Composable
private fun GroupInviteDialog(contacts: List<MessengerRoom>, busy: Boolean, cancel: () -> Unit,
    invite: (String, (Boolean) -> Unit) -> Unit) {
    var chosen by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val shown = remember(contacts, search) { contacts.filter { groupContactMatches(it, search) } }
    val selected = chosen?.takeIf { id -> contacts.any { it.peerId == id } }
    AlertDialog(onDismissRequest = { if (!sending) cancel() }, title = { Text("Add member") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (contacts.isEmpty()) Text("No other verified contacts to invite. Verify a contact in a direct conversation first.")
                if (contacts.isNotEmpty()) GroupContactSearch(search, !sending) { search = it; chosen = null; failed = false }
                if (search.isNotBlank() && shown.isEmpty()) Text("No matching verified contacts.")
                for (contact in shown) {
                    val id = requireNotNull(contact.peerId)
                    Row(Modifier.fillMaxWidth().selectable(selected = id == selected, role = Role.RadioButton, enabled = !sending,
                        onClick = { chosen = id; failed = false }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RadioButton(selected = id == selected, onClick = null)
                        Column {
                            Text(contact.title, fontWeight = FontWeight.Medium)
                            Text(id, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (failed) Text("The invitation could not be sent. Check the group members and your connection.", color = MaterialTheme.colorScheme.error)
            }
        }, confirmButton = {
            TextButton(enabled = selected != null && !busy && !sending, onClick = {
                if (!sending && selected != null) {
                    sending = true
                    invite(selected) { sent -> sending = false; failed = !sent }
                }
            }) { Text(if (sending) "Inviting…" else "Send invitation") }
        }, dismissButton = { TextButton(onClick = cancel, enabled = !sending) { Text("Cancel") } })
}
