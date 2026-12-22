package com.vellivex.messenger

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
private fun GroupContactSearch(search: String, enabled: Boolean, label: String = "Search contacts", change: (String) -> Unit) {
    OutlinedTextField(value = search, onValueChange = { change(it.take(256)) }, enabled = enabled,
        label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        leadingIcon = { Icon(Icons.Outlined.Search, null) },
        trailingIcon = {
            if (search.isNotEmpty()) IconButton(enabled = enabled, onClick = { change("") }) {
                Icon(Icons.Outlined.Close, "Clear search")
            }
        })
}

internal enum class GroupRosterFilter(val label: String) {
    All("All"), Joined("Joined"), Invited("Invited"), Unverified("Unverified"), Admins("Admins");

    fun matches(member: MessengerGroupMember, roles: GroupPermissions?): Boolean = when (this) {
        All -> true
        Joined -> member.membership == MessengerMembership.Joined
        Invited -> member.membership == MessengerMembership.Invited
        Unverified -> !member.verified
        Admins -> member.membership == MessengerMembership.Joined && roles?.isAdmin(member.userId) == true
    }
}

internal fun filteredGroupMembers(members: List<MessengerGroupMember>, filter: GroupRosterFilter,
    search: String, roles: GroupPermissions? = null): List<MessengerGroupMember> {
    val term = search.trim()
    return members.filter { member ->
        filter.matches(member, roles) && (term.isEmpty() || member.userId.contains(term, ignoreCase = true) ||
            member.label?.contains(term, ignoreCase = true) == true)
    }
}

private const val ROSTER_BATCH = 12

// Render a small batch, but search the complete current roster. Do not keep names or queries in saved state.
@Composable
internal fun GroupMemberDirectory(roomId: String, members: List<MessengerGroupMember>, actor: String?,
    joined: Boolean, roles: GroupPermissions? = null, start: GroupRosterFilter = GroupRosterFilter.All,
    actions: @Composable (MessengerGroupMember) -> Unit) {
    var search by remember(roomId, actor, joined) { mutableStateOf("") }
    var filter by remember(roomId, actor, joined, roles, start) { mutableStateOf(start) }
    val matches = remember(members, roles, filter, search) { filteredGroupMembers(members, filter, search, roles) }
    var limit by remember(roomId, actor, members, filter, search) { mutableIntStateOf(ROSTER_BATCH) }
    if (joined) {
        GroupContactSearch(search, true, "Find by ID or label") { search = it }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (option in GroupRosterFilter.entries) {
                if (option == GroupRosterFilter.Admins && roles == null) continue
                val count = members.count { option.matches(it, roles) }
                FilterChip(selected = filter == option, onClick = { filter = option },
                    label = { Text("${option.label} · $count") })
            }
        }
        if (filter == GroupRosterFilter.Admins)
            Text("Includes the group creator.", style = MaterialTheme.typography.bodySmall)
        if (matches.isEmpty()) {
            Text("No members match this view.", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { search = ""; filter = GroupRosterFilter.All }) { Text("Show all members") }
        }
    }
    for (member in matches.take(limit)) key(member.userId) {
        val self = member.userId == actor
        val invited = member.membership == MessengerMembership.Invited
        val membership = if (invited) "Invited" else "Joined"
        val status = when {
            self -> "You"
            member.verified -> "Verified"
            else -> "Unverified"
        }
        val role = if (invited) "Invited" else roles?.role(member.userId)
        Surface(Modifier.fillMaxWidth(), color = VxPanel, contentColor = VxWhite, shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    VxAvatar(member.label ?: member.userId, member.userId, 34.dp)
                    Column(Modifier.weight(1f)) {
                        Text(member.userId, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                        member.label?.let { Text("Member label · $it", color = VxMuted, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                if (roles != null && role != null) Text(if (self) "You · $role" else role,
                    color = VxBlue, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                Text("$membership · $status", color = if (!self && !member.verified) VxCoral else VxSky,
                    style = MaterialTheme.typography.bodySmall)
                actions(member)
            }
        }
    }
    if (limit < matches.size) {
        Text("${minOf(limit, matches.size)} of ${matches.size} shown", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { limit += ROSTER_BATCH }, modifier = Modifier.fillMaxWidth()) {
            Text("Show more members")
        }
    }
}

@Composable
private fun GroupContactIdentity(contact: MessengerRoom, id: String) {
    VxAvatar(contact.title, id, 32.dp)
    Column {
        Text(contact.title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
        Text(id, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun NewGroupDialog(state: MessengerState, creating: Boolean, close: () -> Unit, create: (String, List<String>) -> Unit) {
    var name by remember(state.userId) { mutableStateOf("") }
    var search by remember(state.userId) { mutableStateOf("") }
    var selected by remember(state.userId) { mutableStateOf(emptySet<String>()) }
    var review by remember(state.userId) { mutableStateOf(false) }
    val contacts = remember(state.rooms, state.userId) { verifiedContacts(state) }
    val invitees = contacts.mapNotNull { it.peerId }.filter { it in selected }
    val reviewing = review && invitees.isNotEmpty()
    val shown = remember(contacts, search, reviewing, invitees) {
        contacts.filter { if (reviewing) it.peerId in invitees else groupContactMatches(it, search) }
    }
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
                if (invitees.isNotEmpty()) FilterChip(selected = reviewing, enabled = !creating,
                    onClick = { review = !reviewing }, label = { Text(if (reviewing) "Back to all contacts" else "Review selection") })
                if (contacts.isNotEmpty() && !reviewing) GroupContactSearch(search, !creating) { search = it; review = false }
                if (!reviewing && search.isNotBlank() && shown.isEmpty()) Text("No matching verified contacts.")
                for (contact in shown) {
                    val id = requireNotNull(contact.peerId)
                    val checked = id in invitees
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = if (checked) .15f else .05f))
                        .toggleable(value = checked, enabled = !creating && (checked || invitees.size < GROUP_MAX_MEMBERS - 1),
                            role = Role.Checkbox, onValueChange = {
                                selected = if (it) invitees.toSet() + id else invitees.toSet() - id
                                if (selected.isEmpty()) review = false
                            })
                        .padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Checkbox(checked = checked, onCheckedChange = null)
                        GroupContactIdentity(contact, id)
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
    var adding by remember(room.id, state.userId, canAdd) { mutableStateOf(false) }
    var lastInvite by remember(room.id, state.userId) { mutableStateOf<String?>(null) }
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
                    Column(Modifier.fillMaxWidth().vxContours().background(VxPanel).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            VxAvatar(room.title, room.id, 34.dp, group = true)
                            Text(room.title, color = VxWhite, fontWeight = FontWeight.SemiBold)
                        }
                        LinearProgressIndicator(progress = { members.size.toFloat() / GROUP_MAX_MEMBERS },
                            modifier = Modifier.fillMaxWidth(), color = VxBlue, trackColor = VxRaised)
                        Text("${members.size} of $GROUP_MAX_MEMBERS places used, including pending invitations.",
                            color = VxWhite, style = MaterialTheme.typography.bodySmall)
                    }
                }
                lastInvite?.let { Text("Invitation sent to $it.", style = MaterialTheme.typography.bodySmall) }
                if (canAdd || joined && repository != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (canAdd) OutlinedButton(onClick = { lastInvite = null; adding = true }, enabled = !state.busy) { Text("Add member") }
                    if (joined && repository != null) OutlinedButton(onClick = { settings = true }, enabled = !state.busy) {
                        Text("Group settings")
                    }
                }
                GroupMemberDirectory(room.id, members, state.userId, joined) { member ->
                    if (member.userId != state.userId && !member.verified) {
                        val existing = state.rooms.any { !it.isGroup && it.encrypted && it.peerId == member.userId }
                        TextButton(onClick = { direct(member.userId) }, enabled = !state.busy) {
                            Text(if (existing) "Open direct conversation" else "Invite to direct conversation")
                        }
                    }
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
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = if (id == selected) .15f else .05f))
                        .selectable(selected = id == selected, role = Role.RadioButton, enabled = !sending,
                            onClick = { chosen = id; failed = false }).padding(10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RadioButton(selected = id == selected, onClick = null)
                        GroupContactIdentity(contact, id)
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
