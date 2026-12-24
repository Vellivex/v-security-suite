package com.vellivex.messenger

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Always check permissions against everyone in the group, even when the viewer filters the list.
internal fun GroupDetails.managementActions(id: String, paused: Boolean): List<GroupChange> =
    listOf(GroupEdit.Promote, GroupEdit.Demote, GroupEdit.Remove)
        .filterNot { paused && it == GroupEdit.Promote }
        .map { GroupChange(it, id) }
        .filter { roles.allows(actor, it, members) }

@Composable
internal fun GroupRolesDialog(current: GroupDetails, filter: GroupRosterFilter, paused: Boolean, busy: Boolean,
    select: (GroupChange) -> Unit, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("Members and roles") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (paused) Text("Group updates are paused. Admins can still remove members and revoke admin permissions.")
            GroupMemberDirectory(current.roomId, current.members, current.actor, joined = true, roles = current.roles,
                start = filter) { member ->
                val choices = current.managementActions(member.userId, paused)
                if (choices.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (candidate in choices) {
                        TextButton(onClick = { select(candidate) }, enabled = !busy) {
                            Text(when (candidate.action) {
                                GroupEdit.Promote -> "Make admin"
                                GroupEdit.Demote -> "Remove admin role"
                                else -> if (member.membership == MessengerMembership.Invited) "Withdraw invitation" else "Remove member"
                            }, color = when {
                                busy -> VxMuted
                                candidate.action == GroupEdit.Remove -> VxCoral
                                else -> VxBlue
                            })
                        }
                    }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Back to group settings") } })
}

@Composable
internal fun GroupSettingsDialog(room: MessengerRoom, state: MessengerState, repository: MatrixRepository, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var details by remember(room.id, state.userId) { mutableStateOf<GroupDetails?>(null) }
    var directory by remember(room.id, state.userId, room.members) { mutableStateOf<GroupRosterFilter?>(null) }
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
        memberLabel = current?.editableLabel.orEmpty()
        description = current?.description.orEmpty()
        details = current
    }
    if (showLink) {
        GroupLinkDialog(room, state, repository) { showLink = false }
        return
    }
    val current = details?.takeIf { it.roomId == room.id && it.actor == state.userId && it.members == room.members }
    val change = pending?.takeIf { !paused || it.action == GroupEdit.Remove || it.action == GroupEdit.Demote }
    if (current != null && change != null) {
        val descriptionOfChange = when (change.action) {
            GroupEdit.Label -> (if (change.text.isEmpty()) "Clear this label?" else "Share this encrypted label with current group members?") +
                " The server sees membership and a display name change. Earlier public labels may remain in history. This can interrupt group calls." +
                if (current.profile?.creator == current.actor) " You may need to enter the group name and description again." else ""
            GroupEdit.Promote -> "Make ${change.member} an admin? Admins can remove ordinary members and have Matrix moderation permissions." +
                if (current.roles.adminInvites) " They can also invite verified contacts." else " Invitation permissions will stay unchanged."
            GroupEdit.Demote -> "Remove admin permissions from ${change.member}? They will stay in the group."
            GroupEdit.Remove -> if (current.members.singleOrNull { it.userId == change.member }?.membership == MessengerMembership.Invited)
                "Withdraw the invitation to ${change.member} for ${room.title}? They will need a new invitation to join."
                else "Remove ${change.member} from ${room.title}? They can keep earlier messages. They will need a new invitation to return."
            GroupEdit.AdminInvites -> "Allow admins to invite verified contacts and approve requests? Their existing unexpired links may work again."
            GroupEdit.CreatorInvites -> "Require creator-level permission for invitations and link approvals? Existing invitations stay valid."
            GroupEdit.AdminPosting -> "Allow only admins and the creator to post messages and reactions? This also restricts encrypted call invitations."
            GroupEdit.EveryonePosting -> "Allow all verified members to post messages again?"
            GroupEdit.HideOldName -> "Replace the old server-visible name with “Vellivex group”? The encrypted details stay unchanged. Earlier names can remain in server history."
            GroupEdit.Title, GroupEdit.Description -> when {
                current.unavailable -> "The old details are unavailable. Save this new name and clear the previous description for the group? Earlier copies may remain in members’ history."
                current.profile?.legacy == true -> {
                    val name = if (change.action == GroupEdit.Title) change.text else current.title
                    val about = if (change.action == GroupEdit.Description) change.text else current.description
                    "Share these details with verified members? The server can still see membership and may retain earlier details.\n\n" +
                        "Name · $name\nDescription · " + about.ifBlank { "None" }
                }
                else -> "Share the updated name and description with verified group members? Future verified joins also receive the latest details."
            }
        }
        AlertDialog(onDismissRequest = { if (!updating) pending = null },
            title = { Text("Confirm group change") },
            text = { Text(descriptionOfChange, modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(enabled = !state.busy && !updating, onClick = {
                updating = true
                scope.launch {
                    val ok = repository.editGroup(current, change)
                    updating = false
                    pending = null
                    directory = null
                    details = null
                    status = if (ok) "Change accepted. Reopen group settings after sync to see the current details."
                        else "Could not apply this change. Check group permissions and reopen the member list."
                }
            }) { Text(if (updating) "Updating…" else "Confirm") } },
            dismissButton = { TextButton(onClick = { pending = null }, enabled = !updating) { Text("Cancel") } })
        return
    }
    val activeFilter = directory
    if (current != null && activeFilter != null) {
        GroupRolesDialog(current, activeFilter, paused, state.busy, select = { pending = it }) { directory = null }
        return
    }
    AlertDialog(onDismissRequest = close, title = { Text("Group settings") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (status.isNotEmpty()) Text(status)
            if (current != null) {
                val actor = current.actor
                val roles = current.roles
                Surface(Modifier.fillMaxWidth(), color = VxPanel, contentColor = VxWhite, shape = MaterialTheme.shapes.medium) {
                    Column(Modifier.fillMaxWidth().vxContours().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(room.title, fontWeight = FontWeight.Bold)
                        Text("Your role · ${roles.role(actor)}", color = VxBlue, style = MaterialTheme.typography.labelLarge)
                        OutlinedButton(onClick = { directory = GroupRosterFilter.All }, modifier = Modifier.fillMaxWidth()) {
                            Text("Members and roles")
                        }
                        val waiting = current.members.count { it.membership == MessengerMembership.Invited }
                        if (waiting > 0) TextButton(onClick = { directory = GroupRosterFilter.Invited }) {
                            Text("Review invitations · $waiting")
                        }
                    }
                }
                if (paused) Text("Group updates are paused. Admins can still remove members and revoke admin permissions.")
                if (!paused && room.canReadHistory && current.profile?.legacy != true && current.description.isNotBlank())
                    Text(current.description)
                if (!paused && current.members.all { it.verified }) {
                    if (current.ownLegacyLabel != null && !labelEdit)
                        Text("This phone hides your old label. The service can still see it. Edit your label to encrypt or clear it.",
                            style = MaterialTheme.typography.bodySmall)
                    if (labelEdit) {
                        OutlinedTextField(memberLabel, { memberLabel = it.take(32) }, label = { Text("My group label") },
                            isError = !safeGroupLabel(memberLabel.trim()), modifier = Modifier.fillMaxWidth(), singleLine = true)
                        val previous = current.editableLabel
                        val legacy = current.ownLegacyLabel != null
                        val candidate = GroupChange(GroupEdit.Label, actor, memberLabel.trim())
                        val canClear = previous != null || current.ownLabelReference != null
                        Text(when {
                            legacy -> "Your old label is visible to the server. Save it again to encrypt this update."
                            !room.canPost || !room.peerVerified -> "New labels require posting permission and another verified member."
                            else -> "Encrypted for current members. People who join later may need you to share it again."
                        }, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { pending = candidate },
                            enabled = current.ownMembership != null && roles.allows(actor, candidate, current.members) &&
                                if (candidate.text.isEmpty()) canClear else room.canPost && room.peerVerified) {
                            Text(when {
                                candidate.text.isEmpty() -> "Clear label"
                                legacy -> "Encrypt label"
                                previous == candidate.text -> "Share label again"
                                else -> "Save label"
                            })
                        }
                    } else TextButton(onClick = { labelEdit = true }) { Text("Edit my group label") }
                }
                val source = current.profile
                if (source?.nameStillPublic == true) {
                    Text("The service still shows an earlier group name. The creator can hide it once the encrypted details load.",
                        style = MaterialTheme.typography.bodySmall)
                    val repair = GroupChange(GroupEdit.HideOldName)
                    if (!paused && current.permitsProfileChange(repair)) {
                        TextButton(onClick = { pending = repair }, enabled = !state.busy) { Text("Hide old group name") }
                    }
                }
                if (source?.legacy == true) Text("This phone hides the old group name and description. The service can still see them. The creator can review and encrypt them.",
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
                        Text(when {
                            source.legacy -> "Review old group details"
                            current.unavailable -> "Replace unavailable details"
                            else -> "Edit group name"
                        })
                    }
                    if (renaming && source.legacy && current.description.isNotBlank())
                        Text("Old description · ${current.description}", style = MaterialTheme.typography.bodySmall)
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
                val invites = GroupChange(if (roles.adminInvites) GroupEdit.CreatorInvites else GroupEdit.AdminInvites)
                if (!paused && roles.allows(actor, invites, current.members)) OutlinedButton(onClick = { pending = invites }) {
                    Text(if (roles.adminInvites) "Restrict invites to creator level" else "Allow admins to invite")
                }
                if (roles.isAdmin(actor) || current.hasLocalLink) OutlinedButton(onClick = { showLink = true }) {
                    Text(if (paused || !room.canInvite) "Manage existing link" else "Group link and QR code")
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Back to members") } })
}

@Composable
internal fun GroupLinkDialog(room: MessengerRoom, state: MessengerState, repository: MatrixRepository, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var active by remember(room.id, state.userId) { mutableStateOf(GroupLinkStatus()) }
    var duration by remember(room.id, state.userId) { mutableStateOf(GroupLinkDuration.Week) }
    var reset by remember(room.id, state.userId) { mutableStateOf<GroupLinkAction?>(null) }
    var notice by remember(room.id) { mutableStateOf("Loading…") }
    var ready by remember(room.id) { mutableStateOf(false) }
    suspend fun update(action: GroupLinkAction): GroupLinkStatus? {
        ready = false
        val next = try { repository.groupLinkStatus(room.id, action, duration) } finally { ready = true }
        active = next ?: GroupLinkStatus()
        notice = when {
            next == null -> "Could not update this link. Check your group permissions."
            next.expires == 0L -> "No active link on this phone."
            else -> (if (next.once) "One approval only. " else "Multiple approvals. ") +
                "Expires " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(next.expires)) +
                ". Signing out or disabling it stops new approvals."
        }
        return next
    }
    LaunchedEffect(room.id, state.userId, room.canInvite, state.connection) { update(GroupLinkAction.Read) }
    LaunchedEffect(active.expires) {
        val ending = active.expires
        if (ending > 0L) {
            delay((ending - System.currentTimeMillis()).coerceAtLeast(1L))
            if (active.expires == ending) {
                active = GroupLinkStatus()
                notice = "This link has expired."
                reset = null
            }
        }
    }
    val replacement = reset
    if (replacement != null) {
        AlertDialog(onDismissRequest = { reset = null }, title = { Text("Replace group link?") },
            text = { Text("The new link lasts ${duration.label}. Pending requests made with the old link will stop working. Invitations already sent remain valid.") },
            confirmButton = { TextButton(enabled = ready && room.canInvite && !state.busy, onClick = {
                reset = null
                scope.launch { update(replacement) }
            }) { Text("Replace link") } },
            dismissButton = { TextButton(onClick = { reset = null }) { Text("Cancel") } })
        return
    }
    AlertDialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Group invitation link") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(room.title, fontWeight = FontWeight.Medium)
            Text("The link shares your ID. A verified contact can request an invitation in a private chat. Review each request on this phone.")
            val expected = active
            if (expected.canShowGroupLink(room.id, state)) {
                GroupLinkSharing(expected, ready && !state.busy, recheck = {
                    update(GroupLinkAction.Read) == expected && expected.canShowGroupLink(room.id, repository.state.value)
                }) {
                    val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, expected.url)
                    context.startActivity(Intent.createChooser(share, "Share invitation link"))
                }
            }
            if (active.expires > 0L) {
                TextButton(enabled = ready && !state.busy, onClick = { scope.launch { update(GroupLinkAction.Revoke) } }) {
                    Text("Disable this link")
                }
            }
            if (room.canInvite) {
                Text("New link expires in", style = MaterialTheme.typography.labelLarge)
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GroupLinkDuration.entries.forEach { option ->
                        androidx.compose.material3.FilterChip(selected = option == duration,
                            onClick = { duration = option }, enabled = ready && !state.busy,
                            label = { Text(option.label) })
                    }
                }
                for (mode in listOf(GroupLinkAction.CreateOnce, GroupLinkAction.Create)) {
                    OutlinedButton(enabled = ready && !state.busy && state.connection == MessengerConnection.Synced,
                        onClick = {
                            if (active.expires > 0L) reset = mode else scope.launch { update(mode) }
                        }) {
                        Text((if (active.expires > 0L) "Replace with " else "Create ") +
                            if (mode == GroupLinkAction.CreateOnce) "single-approval link" else "reusable link")
                    }
                }
            }
            Text(notice, style = MaterialTheme.typography.bodySmall)
            Text("Create a fresh link after updating from Alpha 27, changing group permissions or editing your own group label.",
                style = MaterialTheme.typography.bodySmall)
            if (!room.canInvite) Text("Check membership, permissions and available space before sending more invitations.")
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Close") } })
}

@Composable
internal fun GroupLinkSharing(link: GroupLinkStatus, enabled: Boolean, recheck: suspend () -> Boolean, share: () -> Unit) {
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(link)
    var visible by remember(link) { mutableStateOf(false) }
    var pending by remember(link) { mutableStateOf<Any?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { visible = false; pending = null }
    fun present(qr: Boolean) {
        if (!enabled || pending != null) return
        // A delayed check cannot carry a gesture across a pause, rotation or subsequent tap.
        val gesture = Any()
        visible = false
        pending = gesture
        scope.launch {
            try {
                if (recheck() && pending === gesture && latest == link) {
                    if (qr) visible = true else share()
                }
            } finally { if (pending === gesture) pending = null }
        }
    }
    if (visible) {
        LaunchedEffect(link) { delay(60_000); visible = false }
        if (enabled) {
            val image = remember(link) { renderContactCode(link.url).asImageBitmap() }
            Image(image, "Scan to request a group invitation", Modifier.size(220.dp))
        }
        TextButton(onClick = { visible = false }) { Text("Hide QR code") }
    } else {
        OutlinedButton(enabled = enabled && pending == null, onClick = { present(true) }) { Text("Show QR code") }
    }
    OutlinedButton(enabled = enabled && pending == null, onClick = { present(false) }) { Text("Share link") }
}

@Composable
internal fun GroupRequestDialog(link: GroupLink, state: MessengerState, repository: MatrixRepository,
    openDirect: ((String) -> Unit)?, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val forCall = link.callExpires != null
    val requester = state.userId
    val direct = state.rooms.firstOrNull { !it.isGroup && it.encrypted && it.peerId == link.owner &&
        it.membership == MessengerMembership.Joined && it.peerVerified &&
        (!forCall || requester != null && it.callRequestBinding(requester) != null) }
    var sent by remember(link, requester) { mutableStateOf(false) }
    var sending by remember(link, requester) { mutableStateOf(false) }
    var expired by remember(link, requester) { mutableStateOf(!link.current()) }
    var failed by remember(link, requester) { mutableStateOf(false) }
    LaunchedEffect(link, requester) {
        val until = link.callExpires ?: return@LaunchedEffect
        delay((until - System.currentTimeMillis()).coerceIn(0L, CALL_REQUEST_LIFETIME + 60_000L))
        expired = true
    }
    val done = sent || expired || requester == link.owner || (direct == null && openDirect == null)
    AlertDialog(onDismissRequest = { if (!sending) close() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (forCall) "Request a three-person call" else "Group invitation request") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(link.owner, fontWeight = FontWeight.Bold)
            Text(when {
                sent && forCall -> "Request sent. If the host approves, check Messages for a new group invitation. Confirm the host and the other caller before you join."
                sent -> "Request sent. The admin can now send you a private group invitation."
                expired -> "This call link has expired or the time is incorrect. Check your clock or ask the host for a fresh link."
                state.userId == link.owner -> "You created this link. Share it with a contact."
                direct == null && forCall -> "Open a direct chat with this host in Messages. Reopen the link when encryption is ready."
                direct == null -> "Check this ID. Continuing can send the host a direct chat invitation with your account ID. Reopen the link after the chat is ready to request a group invitation."
                forCall -> "Send this host an encrypted request for a new group with one other person. Check who else is invited with the host first. Other members see your ID when you join. The call service sees active callers."
                else -> "Check the host’s ID. Send this account an encrypted request. Only the host can approve it. If you then join, the members will see your ID."
            })
            if (forCall && !expired && requester != link.owner) {
                Text("You decide whether to join. Calls start separately in the group. Your microphone and camera stay off here.",
                    style = MaterialTheme.typography.bodySmall)
                if (!sent && direct != null && state.connection != MessengerConnection.Synced)
                    Text("Reconnect before sending a request.")
            }
            if (failed) Text(state.error ?: "Could not send this request. Check the conversation.",
                color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        TextButton(enabled = !sending && !state.busy &&
            (done || direct == null || !forCall || state.connection == MessengerConnection.Synced), onClick = {
            if (done) close()
            else if (direct == null) openDirect?.invoke(link.owner)
            else {
                sending = true
                scope.launch {
                    sent = repository.requestGroupInvite(link, direct.id, requester)
                    failed = !sent
                    sending = false
                }
            }
        }) { Text(when {
            done -> "Done"
            direct == null -> "Open conversation"
            forCall -> if (sending) "Sending…" else "Request call group"
            else -> "Request invitation"
        }) }
    }, dismissButton = { if (!done) TextButton(onClick = close, enabled = !sending) { Text("Cancel") } })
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
    val companion = current.callCompanion
    var expired by remember(current) { mutableStateOf(false) }
    LaunchedEffect(current) {
        if (companion != null) {
            delay((current.link.expires - System.currentTimeMillis()).coerceIn(0L, CALL_REQUEST_LIFETIME))
            expired = true
        }
    }
    fun decide(approve: Boolean) {
        waiting = true
        scope.launch {
            if (repository.decideGroupRequest(current, approve)) notice = when {
                !approve -> "Request declined."
                companion != null -> "Private invitations queued. Once both contacts join, open the group in Messages to call."
                current.rosterRevision != null -> "Private invitation queued."
                else -> "Invitation sent."
            }
            review = null
            waiting = false
        }
    }
    if (companion != null) {
        AlertDialog(onDismissRequest = { if (!waiting) review = null },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("Create a call group?") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Requested by", style = MaterialTheme.typography.labelMedium)
                Text(current.applicant, fontWeight = FontWeight.SemiBold)
                Text("Also invite", style = MaterialTheme.typography.labelMedium)
                Text(companion, fontWeight = FontWeight.SemiBold)
                Text("Both people receive a new encrypted group invitation. They can each decline. Joining shares their IDs with members. The call service sees active callers.")
                Text("No earlier chat is shared. Membership continues after the call. Start the call separately from the private group in Messages.",
                    style = MaterialTheme.typography.bodySmall)
                Text(if (expired) "Link expired. Create another in Calls."
                    else "Approving uses up this link even if delivery fails. Declining keeps the link active.",
                    style = MaterialTheme.typography.bodySmall)
            } },
            confirmButton = { TextButton(enabled = !waiting && !expired && state.canSend &&
                state.connection == MessengerConnection.Synced, onClick = { decide(true) }) { Text("Invite both") } },
            dismissButton = { TextButton(enabled = !waiting, onClick = {
                if (expired) review = null else decide(false)
            }) { Text(if (expired) "Close" else "Decline request") } })
        return
    }
    AlertDialog(onDismissRequest = { if (!waiting) review = null }, title = { Text("Review group request") },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(current.applicant, fontWeight = FontWeight.Bold)
            Text("Invite this contact to the following group?")
            Text(current.title, fontWeight = FontWeight.Bold)
            Text("The invitation shares the group name and holds a place. Members see each other’s IDs after joining.")
            if (current.link.once) Text("Approving uses up the link even if delivery fails. Declining keeps it available.")
        } },
        confirmButton = { TextButton(enabled = !waiting && state.connection == MessengerConnection.Synced,
            onClick = { decide(true) }) { Text("Approve and invite") } },
        dismissButton = { TextButton(enabled = !waiting, onClick = { decide(false) }) { Text("Decline request") } })
}

@Composable
internal fun GroupMentionSuggestions(room: MessengerRoom, account: String?, draft: String, insert: (String) -> Unit) {
    val matches = remember(room.id, room.members, room.peerVerified, account, draft) { mentionSuggestions(draft, room, account) }
    if (matches.isNotEmpty()) {
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            items(matches.size) { index ->
                val item = matches[index]
                val replacement = draft.substringBeforeLast('@') + item + " "
                val label = room.members.singleOrNull { it.userId == item }?.label
                    ?.takeIf { it.isNotBlank() && safeGroupLabel(it) }
                TextButton(enabled = replacement.encodeToByteArray().size <= 4096, onClick = { insert(replacement) }) {
                    Column {
                        if (label != null) Text(label, style = MaterialTheme.typography.labelSmall)
                        Text(item)
                    }
                }
            }
        }
    }
}
