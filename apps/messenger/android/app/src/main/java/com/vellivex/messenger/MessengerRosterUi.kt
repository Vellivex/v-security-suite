// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import android.Manifest
import android.content.ContentResolver
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal const val PRIVATE_GROUP_LIFETIME = 28L * 86_400_000

internal fun privatePayloadAllowed(body: JSONObject, server: String, now: Long): Boolean {
    if (body.has(PRIVATE_INTERACTION)) return rosterInteraction(body, server) != null
    if (body.has(PRIVATE_CALL_FIELD)) return PrivateCallInvite.parse(body) != null
    if (isProtectedMediaContent(body)) return !body.has(EXPIRY_FIELD) && !body.has(VIEW_ONCE_FIELD) &&
        !body.has(PROFILE_SHARE_FIELD) && !body.has(FORWARDED_FIELD) &&
        parseProtectedMedia(body,now,server,now) != null
    val text = body.opt("body") as? String ?: return false
    return body.length() == 2 && body.opt("msgtype") == "m.text" && text.isNotBlank() &&
        text.encodeToByteArray().size <= 8_192
}

internal fun privateMedia(item: PrivateRosterMessage, server: String): IncomingMedia? {
    val now = System.currentTimeMillis()
    if (item.expires <= now || !isProtectedMediaContent(item.content) ||
        !privatePayloadAllowed(item.content,server,now)) return null
    return parseProtectedMedia(item.content,item.at,server,now)?.media
}

@Composable
internal fun PrivateRosterRow(group: PrivateRoster, open: () -> Unit) {
    Surface(onClick = open, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(22.dp), color = VxPanel, contentColor = VxWhite) {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            VxAvatar(group.title,group.id,44.dp)
            Column(Modifier.weight(1f)) {
                Text(group.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                val label = when (group.status) {
                    PrivateRosterStatus.Invited -> "Private invitation from " + group.creator
                    PrivateRosterStatus.Joining -> "Waiting for the host phone"
                    PrivateRosterStatus.Joined -> "Private group · " + group.members.size + " joined" +
                        if (group.pending.isEmpty()) "" else " · " + group.pending.size + " invited"
                }
                if (group.keyConflict) Text("Group keys disagree · Sharing paused", color = VxCoral,
                    style = MaterialTheme.typography.bodySmall)
                else Text(label, color = VxSky, style = MaterialTheme.typography.bodySmall)
            }
            Text(if (group.status == PrivateRosterStatus.Invited) "Review" else "Open",color = VxSky)
        }
    }
}

@Composable
internal fun PrivateRosterDialog(state: MessengerState, repository: MatrixRepository, group: PrivateRoster, close: () -> Unit) {
    // Changing protection must dispose any open viewer, draft and in-flight picker.
    val restricted = maximumChosen()
    key(restricted) { PrivateRosterContent(state, repository, group, restricted, close) }
}

@Composable
private fun PrivateRosterContent(state: MessengerState, repository: MatrixRepository, group: PrivateRoster,
    restricted: Boolean, close: () -> Unit) {
    val owner = state.userId ?: return
    val server = owner.substringAfter(':')
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val online = state.connection == MessengerConnection.Synced
    val host = owner == group.creator
    val isJoined = group.status == PrivateRosterStatus.Joined
    val queued by repository.pendingPrivateCopies.collectAsStateWithLifecycle()
    var members by remember(group.id) { mutableStateOf(false) }
    var leaving by remember(group.id) { mutableStateOf(false) }
    var working by remember(group.id) { mutableStateOf(false) }
    var status by remember(group.id) { mutableStateOf("") }
    var text by remember(owner,group.id,group.revision) { mutableStateOf("") }
    val chatKeyboard = rememberChatKeyboard(owner, "private/" + group.id, group.revision) { text = "" }
    var duration by remember(group.id) { mutableLongStateOf(PRIVATE_GROUP_LIFETIME) }
    var timer by remember(group.id, group.revision) { mutableStateOf(false) }
    var link by remember(group.id, group.revision) { mutableStateOf(false) }
    var action by remember(group.id, group.revision) { mutableStateOf<Pair<String,RosterAction>?>(null) }
    var reply by remember(group.id, group.revision) { mutableStateOf<RosterTarget?>(null) }
    var response by remember(group.id, group.revision) { mutableStateOf<RosterTarget?>(null) }
    var now by remember(group.id) { mutableLongStateOf(System.currentTimeMillis()) }
    var preview by remember(group.id) { mutableStateOf<Pair<String,ByteArray>?>(null) }
    var voice by remember(group.id,group.revision) { mutableStateOf(false) }
    var denied by remember(group.id,group.revision) { mutableStateOf(false) }
    var draft by remember(group.id,group.revision) { mutableStateOf<MessengerMediaDraft?>(null) }
    var approvedVideo by remember(owner,group.id,group.revision) { mutableStateOf<ApprovedVideo?>(null) }
    var pickedFor by remember(group.id) { mutableStateOf<Long?>(null) }
    val canWrite = !restricted && online && group.canPost(owner)
    val canAct = online && !working && !state.busy
    val attachment = draft
    val videoPending = attachment?.needsVideoReview(approvedVideo) == true
    val attachMeta = attachment?.let { attachmentMetadata(it.name, it.mime, it.bytes.size.toLong(), it.voice, it.durationMillis) }
    val editable = attachMeta?.kind in setOf(MessengerAttachmentKind.Image, MessengerAttachmentKind.Video)
    var editing by remember(attachment) { mutableStateOf(false) }
    var reviewing by remember(attachment) { mutableStateOf(editable) }
    fun sameDraft() = editing && draft === attachment && repository.state.value.userId == owner &&
        repository.currentPrivateRoster(group.id)?.let { it.canPost(owner) && it.revision == group.revision } == true
    fun discardDraft() { draft = null; approvedVideo = null }
    val opened = preview
    DisposableEffect(attachment) { onDispose { attachment?.bytes?.fill(0) } }
    DisposableEffect(opened) { onDispose { opened?.second?.fill(0) } }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
        if (editing || reviewing || draft?.mime?.startsWith("video/") == true) discardDraft()
    }
    val blocked = repository.safetyPolicy(owner)?.blocked
    val timeline = remember(group.messages, blocked, now, server) {
        val allowed = group.messages.filter { it.expires > now && blocked != null && it.sender !in blocked &&
            privatePayloadAllowed(it.content,server,now) }
        rosterTimeline(allowed, server, now)
    }
    val visible = timeline.rows
    val replying = reply?.let { target -> visible.singleOrNull {
        it.reference() == target && it.canRespond() && it.sender in group.members
    } }
    LaunchedEffect(group.id) {
        while (true) {
            delay(1_000L)
            now = System.currentTimeMillis()
            if (preview != null && repository.currentPrivateRoster(group.id)?.messages?.any {
                    it.id == preview?.first && it.expires > now
                } != true) preview = null
        }
    }
    fun runAction(task: suspend () -> Boolean) {
        if (working) return
        working = true
        status = ""
        scope.launch {
            try {
                if (!task()) status = "Could not complete that action. Review the group and connection."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status = "Could not complete that action." }
            finally { working = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val requested = pickedFor
        pickedFor = null
        if (uri != null && uri.scheme == ContentResolver.SCHEME_CONTENT && requested == group.revision && canWrite) {
            runAction {
                var value: MessengerMediaDraft? = null
                try {
                    withContext(Dispatchers.IO) { value = readPickedMedia(context,uri,MessengerPick.File) }
                    if (repository.currentPrivateRoster(group.id)?.revision != requested) false
                    else { draft = value; value = null; true }
                } finally { value?.bytes?.fill(0) }
            }
        }
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        denied = !granted
        voice = true
    }
    val list = rememberLazyListState()
    LaunchedEffect(visible.lastOrNull()?.id) { if (visible.isNotEmpty()) list.scrollToItem(0) }
    val dismiss: () -> Unit = {
        when {
            videoPending || editing && attachMeta?.kind == MessengerAttachmentKind.Video -> discardDraft()
            editing -> editing = false
            reviewing -> reviewing = false
            preview != null -> preview = null
            leaving -> leaving = false
            members -> members = false
            else -> close()
        }
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = dismiss) { Text("Back") }
                    Text(group.title,Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,fontWeight = FontWeight.Bold)
                    if (isJoined && !group.paused && opened == null && !videoPending && !reviewing) TextButton(onClick = { members = !members }) {
                        Text(if (members) "Chat" else "Members · " + group.members.size)
                    }
                }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (restricted) Text("Maximum Protection pauses group deliveries, calls and attachments. Other phones will receive member changes when deliveries resume.",
                    style = MaterialTheme.typography.bodySmall)
                else if (!online) Text("Reconnecting. Sending is paused.")
                if (isJoined && group.direct && !group.paused) RosterKeyStatus(repository, group, details = members)
                if (status.isNotBlank()) Text(status, color = MaterialTheme.colorScheme.primary)
                if (leaving) {
                    Text(if (host) "End the group for everyone? Copies already read may remain on other phones."
                        else "Leave this group and clear its local messages?")
                    Button(onClick = { runAction { repository.leavePrivateGroup(group.id).also { if (it) close() } } },
                        enabled = canAct) { Text(if (host) "End group" else "Leave group") }
                    TextButton(onClick = { leaving = false }) { Text("Cancel") }
                } else if (!isJoined) {
                    Text("Invited by " + group.creator, fontWeight = FontWeight.Bold)
                    Text(if (group.direct)
                        "Joining shares your account ID with all members. Open a direct chat with each member for delivery. The host manages the list. The service sees direct connections and active callers."
                        else "Joining shares your ID with the members. The host phone manages the list, relays messages and identifies their authors. The service sees direct traffic and active callers.")
                    if (group.status == PrivateRosterStatus.Invited) {
                        Button(onClick = { runAction { repository.acceptPrivateGroup(group.id) } }, enabled = canAct && !restricted) {
                            Text("Join private group")
                        }
                    } else Text("Waiting for the host to confirm your place.")
                    TextButton(onClick = { runAction { repository.leavePrivateGroup(group.id).also { if (it) close() } } },
                        enabled = canAct) { Text(if (group.status == PrivateRosterStatus.Invited) "Decline" else "Cancel request") }
                } else if (members || group.paused) {
                    if (group.paused) Text(if (host)
                        "Sharing paused. Remove the blocked member or leave this group."
                        else "Sharing paused because someone in this group is blocked. You can leave the group.")
                    val eligible = groupInviteContacts(state).filter { it.id !in group.members && it.id !in group.pending }
                    LazyColumn(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            Text("Host · " + group.creator, fontWeight = FontWeight.Bold)
                            if (group.keyConflict) {
                                Text("Compare contact codes separately and check who belongs in this group. A member can report a wrong result.")
                                Text("Sharing resumes after the host changes members or permissions. This does not verify identities. If in doubt, leave or start a new group.")
                                Text("Unsent copies were cancelled. Others may already have received a copy.",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            if (group.direct) {
                                Text("Each member needs a direct chat with every other member. The host sends invitations and applies admin changes. Calls reveal active participants to the call service.")
                                Text("Offline phones may send to the previous list until they receive an update.",
                                    style = MaterialTheme.typography.bodySmall)
                                if (!restricted && host && group.awaiting.isNotEmpty()) {
                                    Text("Waiting for " + group.awaiting.size + " member updates")
                                    TextButton(enabled = canAct && !group.paused, onClick = {
                                        runAction { repository.retryPrivateRoster(group.id, group.revision) }
                                    }) { Text("Resend member updates") }
                                }
                            } else Text("Earlier group. The host forwards messages. Create a new group to send directly between members. An active call reveals participants to the call service.")
                            if (host) TextButton(enabled = canAct, onClick = { link = true }) { Text("Group link and QR code") }
                            TextButton(onClick = { leaving = true }) { Text(if (host) "End group" else "Leave group") }
                        }
                        items(group.members + group.pending,key = { it }) { peer ->
                            Surface(Modifier.fillMaxWidth(),shape = RoundedCornerShape(16.dp),color = VxPanel,contentColor = VxWhite) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(peer,fontWeight = FontWeight.SemiBold)
                                    Text(when (peer) {
                                        group.creator -> "Host"
                                        in group.pending -> "Invited"
                                        in group.admins -> "Admin"
                                        in group.readOnly -> "Read only"
                                        else -> "Member"
                                    },color = VxSky)
                                    if (peer in group.awaiting) Text("Update unconfirmed", style = MaterialTheme.typography.bodySmall)
                                    if (peer in group.unsent) Text("Delivery pending", style = MaterialTheme.typography.bodySmall)
                                    RosterMemberActions(group, owner, peer, state, canAct) { action = peer to it }
                                }
                            }
                        }
                        if (!restricted && group.acceptsRequests(owner) && eligible.isNotEmpty()) {
                            item { Text("Invite a contact",fontWeight = FontWeight.Bold) }
                            items(eligible,key = { it.id }) { contact ->
                                OutlinedButton(enabled = canAct,onClick = {
                                    runAction { repository.invitePrivateMember(group.id,contact,group.revision) }
                                }) { Text(contact.id) }
                            }
                        }
                    }
                } else if (attachment != null && videoPending) {
                    VideoVoiceReview(owner, attachment, discard = { draft = null }) { selected ->
                        if (draft !== attachment || repository.currentPrivateRoster(group.id)?.revision != group.revision ||
                            repository.state.value.userId != owner) false
                        else {
                            approvedVideo = selected
                            draft = selected.draft
                            true
                        }
                    }
                } else if (attachment != null && editing && attachMeta?.kind == MessengerAttachmentKind.Video) {
                    val prior = approvedVideo
                    if (prior == null || prior.draft !== attachment) LaunchedEffect(attachment) { discardDraft() }
                    else MessengerVideoMaskEditor(owner, prior, discard = ::discardDraft) { changed ->
                        if (!sameDraft() || approvedVideo !== prior || changed.draft === attachment) false
                        else {
                            approvedVideo = changed
                            draft = changed.draft
                            true
                        }
                    }
                } else if (attachment != null && editing && attachMeta?.kind == MessengerAttachmentKind.Image) {
                    MessengerPhotoEditor(attachment, save = { changed ->
                        check(sameDraft() && changed !== attachment)
                        draft = changed
                    }, close = { editing = false })
                } else if (attachment != null && reviewing && attachMeta != null) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Review attachment", style = MaterialTheme.typography.titleMedium)
                        Text(mediaDetails(attachMeta))
                        MessengerMediaPreview(attachMeta, attachment.bytes)
                        if (attachMeta.kind == MessengerAttachmentKind.Image) {
                            OutlinedButton(enabled = canWrite, onClick = { editing = true }) { Text("Edit photo or blur faces") }
                        } else VideoMaskButton(owner, canWrite) { editing = true }
                        Button(enabled = canWrite, onClick = { reviewing = false }) { Text("Use this copy") }
                        TextButton(onClick = ::discardDraft) { Text("Discard attachment") }
                    }
                } else if (opened != null) {
                    val media = visible.singleOrNull { it.id == opened.first }?.let { privateMedia(it,server) }
                    if (media != null) MessengerMediaPreview(media.meta,opened.second)
                } else {
                    Text(when {
                        group.keyConflict -> "Open Members to review this group."
                        group.direct && group.unsent.isNotEmpty() -> "Delivery pending · Check Members for connections"
                        group.direct -> "Encrypted · Direct delivery between members"
                        queued > 0 -> "Private group deliveries pending · " + queued
                        else -> "Encrypted · Messages pass through the host phone"
                    }, style = MaterialTheme.typography.bodySmall)
                    if (!restricted && group.members.size >= 2) PrivateConferenceControls(state,repository,group) { status = it }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(),state = list,reverseLayout = true,
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (visible.isEmpty()) item {
                            Text(if (group.members.size < 2) "Waiting for someone to accept." else "No messages yet.")
                        }
                        items(visible.asReversed(),key = { it.sender + "/" + it.id }) { row ->
                            val mine = row.sender == owner
                            val media = privateMedia(row,server)
                            val isCall = row.content.has(PRIVATE_CALL_FIELD)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
                                Surface(shape = RoundedCornerShape(18.dp),modifier = Modifier.fillMaxWidth(.91f),
                                    color = if (mine) MaterialTheme.colorScheme.primaryContainer else VxPanel,
                                    contentColor = if (mine) MaterialTheme.colorScheme.onPrimaryContainer else VxWhite) {
                                    Column(Modifier.padding(12.dp),verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Text(if (mine) "You" else row.sender, style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold)
                                        val reference = row.reference()
                                        if (row.content.has(PRIVATE_INTERACTION)) {
                                            val quoted = timeline.quotes[reference]
                                            if (quoted != null) RosterQuote(quoted, owner)
                                            else Text("Original message unavailable", style = MaterialTheme.typography.bodySmall)
                                            HorizontalDivider()
                                        }
                                        if (!mine && hasGroupMention(media?.caption ?: row.content.optString("body"), owner))
                                            Text("Mentioned you", fontWeight = FontWeight.Bold, color = VxSky)
                                        if (media != null) {
                                            if (media.caption.isNotBlank()) HeldMessage(media.caption) { Text(media.caption) }
                                            if (restricted) Text("Attachment blocked by Maximum Protection")
                                            else OutlinedButton(enabled = canAct,onClick = {
                                                runAction {
                                                    val bytes = repository.readPrivateMedia(group.id,row.id)
                                                    if (bytes == null) false else {
                                                        if (!VGuardMaximum.restricted(context, owner) && row.expires > System.currentTimeMillis())
                                                            preview = row.id to bytes
                                                        else bytes.fill(0)
                                                        true
                                                    }
                                                }
                                            }) { Text(if (LocalHoldToRead.current) "Open attachment" else "Open " + media.meta.name) }
                                        } else HeldMessage(row.content) { Text(row.content.getString("body")) }
                                        val time = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(row.at))
                                        Text(when {
                                            row.uncertain -> "Delivery unconfirmed · " + time
                                            !row.confirmed && group.direct -> "Sending copies · " + time
                                            !row.confirmed -> "Waiting for host · " + time
                                            isCall -> time
                                            else -> time + " · Expires " + android.text.format.DateFormat.format("d MMM HH:mm",row.expires)
                                        },style = MaterialTheme.typography.labelSmall)
                                        if (group.direct && row.canRespond()) {
                                            val reactions = timeline.reactions[reference].orEmpty()
                                            val respond = canWrite && attachment == null && row.sender in group.members
                                            if (respond || reactions.isNotEmpty()) {
                                                val counts = reactions.values.groupingBy { it }.eachCount()
                                                TextButton(enabled = canAct, onClick = { response = reference }) {
                                                    Text(if (counts.isEmpty()) "Reply or react" else counts.entries
                                                        .joinToString("  ") { it.key + " " + it.value },
                                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (owner in group.readOnly) Text("Only other members can post.")
                    if (canWrite) {
                        if (reply != null) Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                if (replying != null) RosterQuote(replying, owner)
                                else Text("This message is no longer available. Cancel the reply to send a new message.")
                            }
                            TextButton(enabled = !working, onClick = { reply = null }) { Text("Cancel reply") }
                        }
                        if (attachment != null) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(attachment.name,Modifier.weight(1f),maxLines = 1,overflow = TextOverflow.Ellipsis)
                            approvedVideo?.takeIf { it.draft === attachment && it.effect != MessengerVoiceEffect.Original }?.let {
                                Text("Voice · " + it.effect.name, style = MaterialTheme.typography.bodySmall)
                            }
                            if (editable) TextButton(enabled = !working, onClick = { reviewing = true }) { Text("Review") }
                            TextButton(enabled = !working,onClick = { draft = null; approvedVideo = null }) { Text("Remove") }
                        }
                        if (attachment?.voice == true) {
                            val meta = attachmentMetadata(attachment.name, attachment.mime, attachment.bytes.size.toLong(),
                                true, attachment.durationMillis)
                            MessengerMediaPreview(meta, attachment.bytes)
                        }
                        FlowRow(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(enabled = canAct && attachment == null && reply == null,onClick = {
                                pickedFor = group.revision
                                picker.launch(arrayOf("*/*"))
                            }) { Text("Attach") }
                            TextButton(enabled = canAct && attachment == null && reply == null,onClick = { voice = true }) { Text("Voice") }
                            TextButton(enabled = canAct,onClick = { duration = when (duration) {
                                PRIVATE_GROUP_LIFETIME -> 3_600_000L
                                3_600_000L -> 86_400_000L
                                else -> PRIVATE_GROUP_LIFETIME
                            } }) { Text(rosterTimeLabel(duration)) }
                            TextButton(enabled = canAct, onClick = { timer = true }) { Text("Custom") }
                        }
                        if (!working) RosterMentions(text, group.members, owner, if (attachment == null) 8192 else 1024) { text = it }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val label = if (attachment != null) "Caption" else "Message"
                            val limit = if (attachment == null) 8192 else 1024
                            val changeText: (String) -> Unit = { if (it.encodeToByteArray().size <= limit) text = it }
                            SecureComposer(chatKeyboard, text, changeText, Modifier.weight(1f),
                                enabled = !working, label = label, maxBytes = limit) {
                                PrivateClipboardProvider {
                                    OutlinedTextField(text, changeText, Modifier.weight(1f), enabled = !working,
                                        maxLines = 4, label = { Text(label) })
                                }
                            }
                            Button(enabled = canAct && (text.isNotBlank() || attachment != null) &&
                                (reply == null || replying != null && attachment == null),onClick = {
                                runAction {
                                    if (editing || reviewing || draft !== attachment || attachment?.needsVideoReview(approvedVideo) == true)
                                        return@runAction false
                                    val ok = if (attachment == null) repository.postPrivateGroup(group.id,
                                        rosterText(text,reply),System.currentTimeMillis()+duration,group.revision)
                                    else repository.postPrivateMedia(group.id,group.revision,attachment,text,duration)
                                    if (ok) { chatKeyboard.sent(); text = ""; draft = null; approvedVideo = null; reply = null }
                                    ok
                                }
                            }) { Text("Send") }
                        }
                    }
                }
            }
        }
    }
    if (isJoined && (members || group.paused) && link && host) key(group.id, group.revision, owner) {
        RosterLinkDialog(group, owner, state, repository, now) { link = false }
    }
    if (canWrite && timer && !members) RosterTimerDialog({ timer = false }) { duration = it; timer = false }
    if (isJoined && !group.paused && !members && !leaving) response?.let { target ->
        val selected = visible.singleOrNull { it.reference() == target && it.canRespond() }
        if (selected != null && group.direct) {
            RosterResponses(timeline.reactions[target].orEmpty(), owner,
                enabled = canWrite && canAct && selected.sender in group.members && attachment == null,
                reply = { reply = target; response = null }, react = { emoji ->
                    response = null
                    runAction {
                        repository.postPrivateGroup(group.id, rosterReaction(target, emoji), selected.expires, group.revision)
                    }
                }, dismiss = { response = null })
        } else SideEffect { response = null }
    }
    if (isJoined && (members || group.paused)) action?.let { (peer, choice) ->
        if (peer in group.members || peer in group.pending) {
            RosterMemberReview(peer, choice, !host, group.direct, canAct, confirm = {
                action = null
                runAction {
                    val ok = when (choice) {
                        RosterAction.Open, RosterAction.Connect -> {
                            val chat = repository.connectPrivateMember(owner, group.id, group.revision, peer,
                                allowCreate = choice == RosterAction.Connect)
                            if (chat != null && repository.state.value.userId == owner &&
                                repository.state.value.rooms.any { it.id == chat && it.peerId == peer && !it.isGroup }) {
                                repository.openRoom(chat).also { if (it) close() }
                            } else false
                        }
                        RosterAction.Demote, RosterAction.Promote ->
                            repository.privateAdmin(group.id, peer, choice == RosterAction.Promote, group.revision)
                        RosterAction.Restrict, RosterAction.Allow ->
                            repository.privateReadOnly(group.id, peer, choice == RosterAction.Restrict, group.revision)
                        RosterAction.Remove, RosterAction.Cancel ->
                            repository.removePrivateMember(group.id, peer, group.revision)
                    }
                    if (ok && !host && choice != RosterAction.Open && choice != RosterAction.Connect)
                        status = "Change requested. Check the member list after the host reconnects."
                    ok
                }
            }, dismiss = { action = null })
        } else SideEffect { action = null }
    }
    if (voice && canWrite) key(owner, group.id, group.revision) {
        Dialog(onDismissRequest = { voice = false }, properties = DialogProperties(usePlatformDefaultWidth = false,
            securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false)) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                    MessengerVoiceRecorder(owner, current = {
                        repository.state.value.userId == owner &&
                            repository.currentPrivateRoster(group.id)?.let {
                                it.revision == group.revision && it.canPost(owner)
                            } == true
                    }, onDraft = { draft = it; voice = false }, close = { voice = false }, requestPermission = {
                        voice = false
                        microphone.launch(Manifest.permission.RECORD_AUDIO)
                    }, permissionDenied = denied)
                }
            }
        }
    }
}
