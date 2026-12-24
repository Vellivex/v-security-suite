// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.launch

private val secureRosterDialog = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)

@Composable
internal fun RosterTimerDialog(dismiss: () -> Unit, apply: (Long) -> Unit) {
    var input by remember { mutableStateOf("") }
    var unit by remember { mutableStateOf(RosterTimeUnit.Minutes) }
    val duration = rosterDuration(input, unit)
    AlertDialog(onDismissRequest = dismiss, properties = secureRosterDialog, title = { Text("Message timer") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Choose how long your next posts remain visible. The timer starts when you send. It resets to 28 days when you leave this screen.")
            OutlinedTextField(input, { value -> if (value.length <= 7 && value.all { it in '0'..'9' }) input = value },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true,
                label = { Text("Amount") }, isError = input.isNotEmpty() && duration == null)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RosterTimeUnit.entries.forEach { choice ->
                    FilterChip(selected = unit == choice, onClick = { unit = choice }, label = { Text(choice.label) })
                }
            }
            Text("Choose 5 seconds to 28 days. A short timer can expire before a member reconnects. Recipients can save copies.")
        } },
        confirmButton = {
            TextButton(enabled = duration != null, onClick = { duration?.let(apply) }) { Text("Set timer") }
        }, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}

@Composable
internal fun RosterMentions(draft: String, members: List<String>, owner: String, maxBytes: Int, insert: (String) -> Unit) {
    val choices = remember(draft, members, owner) { rosterMentions(draft, members, owner) }
    if (choices.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(choices, key = { it }) { member ->
            val value = draft.substringBeforeLast('@') + member + " "
            OutlinedButton(enabled = value.encodeToByteArray().size <= maxBytes, onClick = { insert(value) }) {
                Text(member)
            }
        }
    }
}

@Composable
internal fun RosterQuote(post: PrivateRosterMessage, owner: String) {
    Column(Modifier.fillMaxWidth()) {
        Text(if (post.sender == owner) "Reply to you" else "Reply to " + post.sender,
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(if (LocalHoldToRead.current) "Reply preview hidden" else if (isProtectedMediaContent(post.content)) "Attachment" else post.content.optString("body"),
            maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun RosterResponses(reactions: Map<String,String>, owner: String, enabled: Boolean,
    reply: () -> Unit, react: (String) -> Unit, dismiss: () -> Unit) {
    val mine = reactions[owner]
    AlertDialog(onDismissRequest = dismiss, properties = secureRosterDialog,
        title = { Text(if (enabled) "Reply or react" else "Reactions") }, text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (enabled) {
                    Text("Reactions are shared with the group and expire with the message.")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (emoji in listOf("👍", "❤️", "😂", "😮", "😢", "🙏", "👎", "🎉")) {
                            FilterChip(selected = emoji == mine,
                                onClick = { react(if (emoji == mine) "" else emoji) },
                                label = { Text(emoji, style = MaterialTheme.typography.titleLarge) })
                        }
                    }
                    if (mine != null) TextButton(onClick = { react("") }) { Text("Remove my reaction") }
                }
                if (reactions.isNotEmpty()) {
                    HorizontalDivider()
                    for ((actor, emoji) in reactions) Text(emoji + "   " + if (actor == owner) "You" else actor)
                }
            }
        }, confirmButton = { if (enabled) TextButton(onClick = reply) { Text("Reply") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Close") } })
}

internal enum class RosterAction(val label: String) {
    Connect("Connect"), Open("Review chat"), Promote("Make admin"), Demote("Remove admin role"),
    Restrict("Read only"), Allow("Allow posts"), Remove("Remove"), Cancel("Cancel invitation")
}

@Composable
internal fun RosterMemberReview(peer: String, action: RosterAction, delegate: Boolean, direct: Boolean,
    enabled: Boolean, confirm: () -> Unit, dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, properties = secureRosterDialog,
        title = { Text(action.label + "?") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(peer, fontWeight = FontWeight.Bold)
            Text(when (action) {
                RosterAction.Connect -> "Confirm this ID with the person first. A new direct chat invitation shares your account ID with them. The service sees both accounts."
                RosterAction.Open -> "Open the direct conversation to check this account and any pending invitation. You choose whether to accept."
                RosterAction.Promote -> "This member will be able to ask the host phone to remove or restrict ordinary members."
                RosterAction.Demote -> "This member will lose permission to manage other members."
                RosterAction.Restrict -> "This member will be able to read new posts but unable to send them."
                RosterAction.Allow -> "This member will be able to send new posts to the group."
                RosterAction.Remove -> "This member will leave the group. They can keep copies already received."
                RosterAction.Cancel -> "Withdraw this pending invitation."
            })
            if (action != RosterAction.Connect && action != RosterAction.Open && action != RosterAction.Cancel) {
                if (delegate) Text("Changes wait for the host phone and may be cancelled if membership changes.")
                if (direct) Text("Phones can still use the previous member list until the update reaches them.")
            }
        } },
        confirmButton = { TextButton(enabled = enabled, onClick = confirm) { Text("Confirm") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Back") } })
}

@Composable
internal fun RosterMemberActions(group: PrivateRoster, owner: String, peer: String, state: MessengerState,
    enabled: Boolean, choose: (RosterAction) -> Unit) {
    if (peer == owner) return
    val host = owner == group.creator
    val joined = peer in group.members
    val active = !group.paused && joined
    val moderator = host || (group.direct && active && owner in group.admins && peer !in group.admins)
    val directChats = state.rooms.filter { !it.isGroup && it.encrypted && it.peerId == peer }
    val ready = directChats.singleOrNull { it.matchesVerifiedDirect(it.id, peer) &&
        it.contactKeyRevision != null && it.canPost }?.automaticReady == true
    if (group.direct && active && !ready) Text(
        if (directChats.isEmpty()) "Direct chat needed" else "Check the direct chat before delivery",
        style = MaterialTheme.typography.bodySmall)
    val actions = buildList {
        if (group.direct && active && !ready) {
            add(if (directChats.isEmpty()) RosterAction.Connect else RosterAction.Open)
        }
        if (group.direct && host && active && peer !in group.readOnly) {
            add(if (peer in group.admins) RosterAction.Demote else RosterAction.Promote)
        }
        if (moderator && active && peer !in group.admins) {
            add(if (peer in group.readOnly) RosterAction.Allow else RosterAction.Restrict)
        }
        if (moderator) add(if (joined) RosterAction.Remove else RosterAction.Cancel)
    }
    if (actions.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        actions.forEach { action ->
            TextButton(enabled = enabled, onClick = { choose(action) }) { Text(action.label) }
        }
    }
}

@Composable
internal fun RosterLinkDialog(group: PrivateRoster, account: String, state: MessengerState, repository: MatrixRepository,
    now: Long, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var duration by remember { mutableStateOf(GroupLinkDuration.Day) }
    var current by remember { mutableStateOf(GroupLinkStatus()) }
    var failed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    suspend fun update(action: GroupLinkAction): GroupLinkStatus? {
        loading = true
        return try {
            val next = repository.rosterLinkStatus(account, group.id, group.revision, action, duration)
            failed = next == null
            current = next ?: GroupLinkStatus()
            next
        } finally { loading = false }
    }
    val online = state.connection == MessengerConnection.Synced
    LaunchedEffect(online, group.members, group.pending, group.paused) {
        current = GroupLinkStatus()
        if (online) update(GroupLinkAction.Read) else loading = false
    }
    val expected = current
    val active = expected.expires > now
    val enabled = !loading && online && !state.busy
    AlertDialog(onDismissRequest = dismiss, properties = secureRosterDialog,
        title = { Text("Group link and QR code") }, text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(group.title, fontWeight = FontWeight.SemiBold)
                Text("Anyone with the link can read your account ID. The group name and list stay private. A contact requests an invitation in an encrypted chat. You approve each request here on this phone.")
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!online) Text("Reconnect to manage links.")
                if (failed) Text("Recheck your group or connection and reopen this screen.")
                if (active) {
                    Text((if (expected.once) "Single approval" else "Reusable") + " · Expires " +
                        java.text.DateFormat.getDateTimeInstance().format(java.util.Date(expected.expires)))
                    if (online && expected.canShowPrivateLink(group, account, now)) {
                        GroupLinkSharing(expected, enabled, recheck = {
                            update(GroupLinkAction.Read) == expected &&
                                repository.state.value.userId == account &&
                                repository.currentPrivateRoster(group.id)?.let { fresh ->
                                    fresh.revision == group.revision &&
                                        expected.canShowPrivateLink(fresh, account, System.currentTimeMillis())
                                } == true
                        }) {
                            val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, expected.url)
                            context.startActivity(Intent.createChooser(share, "Share invitation link"))
                        }
                    }
                    Text("Disabling stops future approvals. Invitations already sent stay valid.")
                    TextButton(enabled = enabled, onClick = { scope.launch { update(GroupLinkAction.Revoke) } }) {
                        Text("Disable this link")
                    }
                } else if (group.acceptsRequests(account)) {
                    Text("New link expires in")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GroupLinkDuration.entries.forEach { option ->
                            FilterChip(selected = duration == option, onClick = { duration = option },
                                enabled = enabled, label = { Text(option.label) })
                        }
                    }
                    OutlinedButton(enabled = enabled && !failed, onClick = { scope.launch { update(GroupLinkAction.CreateOnce) } }) {
                        Text("Create single-approval link")
                    }
                    OutlinedButton(enabled = enabled && !failed, onClick = { scope.launch { update(GroupLinkAction.Create) } }) {
                        Text("Create reusable link")
                    }
                }
                if (!group.acceptsRequests(account)) Text("Check the group and available places before inviting more people.")
            }
        }, confirmButton = { TextButton(onClick = dismiss) { Text("Close") } })
}
