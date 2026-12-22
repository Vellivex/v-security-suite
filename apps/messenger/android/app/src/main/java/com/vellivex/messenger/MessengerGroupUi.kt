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
import androidx.compose.runtime.SideEffect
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

// Only keep the identity the user saw. A new room, key or display name invalidates the choice.
// Do not retain contact details in saved state or log them via the generated data class string.
internal data class GroupInviteContact(val id: String, val title: String, private val room: String,
    private val revision: ContactKeyRevision?) {
    override fun toString() = "GroupInviteContact"
}

internal fun groupInviteContacts(state: MessengerState): List<GroupInviteContact> {
    val owner = state.userId ?: return emptyList()
    return state.rooms.mapNotNull { room ->
        val id = room.peerId ?: return@mapNotNull null
        if (id == owner || room.isGroup || room.selfNotes || !room.encrypted || !room.peerVerified ||
            room.membership != MessengerMembership.Joined || room.contactKeyChanged || room.contactComparison.requiresCheck)
            return@mapNotNull null
        GroupInviteContact(id, room.title, room.id, room.contactKeyRevision)
    }.distinctBy { it.id }.sortedWith(compareBy({ it.title.lowercase() }, { it.id }))
}

internal fun groupContactMatches(room: MessengerRoom, search: String): Boolean =
    groupContactMatches(room.title, room.peerId, search)

private fun groupContactMatches(title: String, id: String?, search: String): Boolean {
    val term = search.trim()
    return term.isEmpty() || title.contains(term, ignoreCase = true) || id?.contains(term, ignoreCase = true) == true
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
private fun GroupContactIdentity(contact: GroupInviteContact) {
    VxAvatar(contact.title, contact.id, 32.dp)
    Column {
        Text(contact.id, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
        Text(contact.title, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun NewGroupDialog(state: MessengerState, creating: Boolean, close: () -> Unit, create: (String, List<String>) -> Unit) {
    var name by remember(state.userId) { mutableStateOf("") }
    var search by remember(state.userId) { mutableStateOf("") }
    var selected by remember(state.userId) { mutableStateOf(emptySet<GroupInviteContact>()) }
    var changed by remember(state.userId) { mutableStateOf(false) }
    var selectedOnly by remember(state.userId) { mutableStateOf(false) }
    val contacts = remember(state.rooms, state.userId) { groupInviteContacts(state) }
    val recipients = remember(contacts, selected) { contacts.filter { it in selected } }
    val invitees = recipients.map { it.id }
    var reviewing by remember(state.userId, recipients) { mutableStateOf(false) }
    // Remove stale choices permanently, even if verification later returns for the same ID.
    if (recipients.size != selected.size) SideEffect {
        selected = recipients.toSet()
        selectedOnly = false
        changed = true
    }
    val shown = remember(contacts, search, selectedOnly, recipients) {
        if (selectedOnly) recipients else contacts.filter { groupContactMatches(it.title, it.id, search) }
    }
    val validName = normalizedGroupName(name)?.takeIf(::validPrivateGroupName)
    val ready = validName != null && validGroupInvitees(state.userId, invitees) && recipients.size == selected.size
    if (reviewing && ready && validName != null) {
        AlertDialog(onDismissRequest = { if (!creating) reviewing = false }, title = { Text("Review invitations") },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(validName, fontWeight = FontWeight.SemiBold)
                    Text("Check all ${recipients.size} IDs. The server and group members can see who was invited, even before anyone accepts.",
                        style = MaterialTheme.typography.bodySmall)
                    for (contact in recipients) Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) { GroupContactIdentity(contact) }
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = { TextButton(onClick = { create(validName, invitees) }, enabled = !creating && !state.busy) {
                Text(if (creating) "Creating…" else "Create group")
            } },
            dismissButton = { TextButton(onClick = { reviewing = false }, enabled = !creating) { Text("Edit group") } })
        return
    }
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
                if (changed) Text("A selected contact changed or is no longer available. Check who is still selected.",
                    color = MaterialTheme.colorScheme.error)
                if (invitees.isNotEmpty()) FilterChip(selected = selectedOnly, enabled = !creating,
                    onClick = { selectedOnly = !selectedOnly }, label = { Text(if (selectedOnly) "Back to all contacts" else "Show selected") })
                if (contacts.isNotEmpty() && !selectedOnly) GroupContactSearch(search, !creating) { search = it }
                if (!selectedOnly && search.isNotBlank() && shown.isEmpty()) Text("No matching verified contacts.")
                for (contact in shown) {
                    val checked = contact in selected
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = if (checked) .15f else .05f))
                        .toggleable(value = checked, enabled = !creating && (checked || invitees.size < GROUP_MAX_MEMBERS - 1),
                            role = Role.Checkbox, onValueChange = {
                                selected = if (it) selected + contact else selected - contact
                                changed = false
                                if (selected.isEmpty()) selectedOnly = false
                            })
                        .padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Checkbox(checked = checked, onCheckedChange = null)
                        GroupContactIdentity(contact)
                    }
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = { reviewing = true }, enabled = !creating && !state.busy && ready) {
                Text("Review invitations")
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
            groupInviteContacts(state).filter { it.id !in existing }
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
private fun GroupInviteDialog(contacts: List<GroupInviteContact>, busy: Boolean, cancel: () -> Unit,
    invite: (String, (Boolean) -> Unit) -> Unit) {
    var chosen by remember { mutableStateOf<GroupInviteContact?>(null) }
    var changed by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val shown = remember(contacts, search) { contacts.filter { groupContactMatches(it.title, it.id, search) } }
    val selected = chosen?.takeIf { it in shown }
    if (chosen != null && selected == null) SideEffect { chosen = null; changed = true }
    AlertDialog(onDismissRequest = { if (!sending) cancel() }, title = { Text("Add member") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (contacts.isEmpty()) Text("No other verified contacts to invite. Verify a contact in a direct conversation first.")
                if (contacts.isNotEmpty()) {
                    Text("Check the ID. The server and group members can see who you invite, even before they join.",
                        style = MaterialTheme.typography.bodySmall)
                    GroupContactSearch(search, !sending) { search = it; chosen = null; failed = false }
                }
                if (changed) Text("The selected contact changed. Choose a verified contact again.", color = MaterialTheme.colorScheme.error)
                if (search.isNotBlank() && shown.isEmpty()) Text("No matching verified contacts.")
                for (contact in shown) {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = if (contact == selected) .15f else .05f))
                        .selectable(selected = contact == selected, role = Role.RadioButton, enabled = !sending,
                            onClick = { chosen = contact; changed = false; failed = false }).padding(10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RadioButton(selected = contact == selected, onClick = null)
                        GroupContactIdentity(contact)
                    }
                }
                if (failed) Text("The invitation could not be sent. Check the group members and your connection.", color = MaterialTheme.colorScheme.error)
            }
        }, confirmButton = {
            TextButton(enabled = selected != null && !busy && !sending, onClick = {
                if (!sending && selected != null) {
                    sending = true
                    invite(selected.id) { sent -> sending = false; failed = !sent }
                }
            }) { Text(if (sending) "Inviting…" else "Send invitation") }
        }, dismissButton = { TextButton(onClick = cancel, enabled = !sending) { Text("Cancel") } })
}
