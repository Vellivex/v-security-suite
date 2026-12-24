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
import androidx.compose.foundation.shape.RoundedCornerShape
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
                Text(label, color = VxSky, style = MaterialTheme.typography.bodySmall)
            }
            Text(if (group.status == PrivateRosterStatus.Invited) "Review" else "Open",color = VxSky)
        }
    }
}

@Composable
internal fun PrivateRosterDialog(state: MessengerState, repository: MatrixRepository, group: PrivateRoster, close: () -> Unit) {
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
    var text by remember(group.id,group.revision) { mutableStateOf("") }
    var duration by remember(group.id) { mutableLongStateOf(PRIVATE_GROUP_LIFETIME) }
    var now by remember(group.id) { mutableLongStateOf(System.currentTimeMillis()) }
    var preview by remember(group.id) { mutableStateOf<Pair<String,ByteArray>?>(null) }
    var voice by remember(group.id,group.revision) { mutableStateOf(false) }
    var denied by remember(group.id,group.revision) { mutableStateOf(false) }
    var draft by remember(group.id,group.revision) { mutableStateOf<MessengerMediaDraft?>(null) }
    var pickedFor by remember(group.id) { mutableStateOf<Long?>(null) }
    val canWrite = online && !group.paused && isJoined && group.members.size >= 2 && owner !in group.readOnly
    val canAct = online && !working && !state.busy
    val attachment = draft
    val opened = preview
    DisposableEffect(attachment) { onDispose { attachment?.bytes?.fill(0) } }
    DisposableEffect(opened) { onDispose { opened?.second?.fill(0) } }
    val visible = group.messages.filter { it.expires > now && privatePayloadAllowed(it.content,server,now) &&
        repository.safetyPolicy(owner)?.blocked?.contains(it.sender) == false }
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
                    if (isJoined && !group.paused && opened == null) TextButton(onClick = { members = !members }) {
                        Text(if (members) "Chat" else "Members · " + group.members.size)
                    }
                }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!online) Text("Reconnecting. Sending is paused.")
                if (status.isNotBlank()) Text(status, color = MaterialTheme.colorScheme.primary)
                if (leaving) {
                    Text(if (host) "End the group for everyone? Copies already read may remain on other phones."
                        else "Leave this group and clear its local messages?")
                    Button(onClick = { runAction { repository.leavePrivateGroup(group.id).also { if (it) close() } } },
                        enabled = canAct) { Text(if (host) "End group" else "Leave group") }
                    TextButton(onClick = { leaving = false }) { Text("Cancel") }
                } else if (!isJoined) {
                    Text("Invited by " + group.creator, fontWeight = FontWeight.Bold)
                    Text("Joining shares your ID with the members. The host phone manages the list, relays messages and identifies their authors. The service sees direct traffic and active callers.")
                    if (group.status == PrivateRosterStatus.Invited) {
                        Button(onClick = { runAction { repository.acceptPrivateGroup(group.id) } }, enabled = canAct) {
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
                            Text("The host phone forwards posts. Members can see the joined list. An active call reveals its participants to the call service.")
                            TextButton(onClick = { leaving = true }) { Text(if (host) "End group" else "Leave group") }
                        }
                        items(group.members + group.pending,key = { it }) { peer ->
                            Surface(Modifier.fillMaxWidth(),shape = RoundedCornerShape(16.dp),color = VxPanel,contentColor = VxWhite) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(peer,fontWeight = FontWeight.SemiBold)
                                    Text(when (peer) {
                                        group.creator -> "Host"
                                        in group.pending -> "Invited"
                                        in group.readOnly -> "Read only"
                                        else -> "Member"
                                    },color = VxSky)
                                    if (host && peer != owner) Row {
                                        if (!group.paused && peer !in group.pending) TextButton(enabled = canAct,onClick = {
                                            runAction { repository.privateReadOnly(group.id,peer,peer !in group.readOnly,group.revision) }
                                        }) { Text(if (peer in group.readOnly) "Allow posts" else "Read only") }
                                        TextButton(enabled = canAct,onClick = {
                                            runAction { repository.removePrivateMember(group.id,peer,group.revision) }
                                        }) { Text(if (peer in group.pending) "Cancel invitation" else "Remove") }
                                    }
                                }
                            }
                        }
                        if (host && !group.paused && group.members.size + group.pending.size < GROUP_MAX_MEMBERS && eligible.isNotEmpty()) {
                            item { Text("Invite a contact",fontWeight = FontWeight.Bold) }
                            items(eligible,key = { it.id }) { contact ->
                                OutlinedButton(enabled = canAct,onClick = {
                                    runAction { repository.invitePrivateMember(group.id,contact,group.revision) }
                                }) { Text(contact.id) }
                            }
                        }
                    }
                } else if (opened != null) {
                    val media = visible.singleOrNull { it.id == opened.first }?.let { privateMedia(it,server) }
                    if (media != null) MessengerMediaPreview(media.meta,opened.second)
                } else {
                    Text(if (queued > 0) "Private group deliveries pending · " + queued
                        else "Encrypted · Messages pass through the host phone",style = MaterialTheme.typography.bodySmall)
                    if (group.members.size >= 2) PrivateConferenceControls(state,repository,group) { status = it }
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
                                        if (media != null) {
                                            if (media.caption.isNotBlank()) Text(media.caption)
                                            OutlinedButton(enabled = canAct,onClick = {
                                                runAction {
                                                    val bytes = repository.readPrivateMedia(group.id,row.id)
                                                    if (bytes == null) false else {
                                                        if (row.expires > System.currentTimeMillis()) preview = row.id to bytes
                                                        else bytes.fill(0)
                                                        true
                                                    }
                                                }
                                            }) { Text("Open " + media.meta.name) }
                                        } else Text(row.content.getString("body"))
                                        val time = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(row.at))
                                        Text(when {
                                            row.uncertain -> "Delivery unconfirmed · " + time
                                            !row.confirmed -> "Waiting for host · " + time
                                            isCall -> time
                                            else -> time + " · Expires " + android.text.format.DateFormat.format("d MMM HH:mm",row.expires)
                                        },style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                    if (owner in group.readOnly) Text("Only other members can post.")
                    if (canWrite) {
                        if (attachment != null) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(attachment.name,Modifier.weight(1f),maxLines = 1,overflow = TextOverflow.Ellipsis)
                            TextButton(enabled = !working,onClick = { draft = null }) { Text("Remove") }
                        }
                        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(enabled = canAct && attachment == null,onClick = {
                                pickedFor = group.revision
                                picker.launch(arrayOf("*/*"))
                            }) { Text("Attach") }
                            TextButton(enabled = canAct && attachment == null,onClick = { voice = true }) { Text("Voice") }
                            TextButton(enabled = canAct,onClick = { duration = when (duration) {
                                PRIVATE_GROUP_LIFETIME -> 3_600_000L
                                3_600_000L -> 86_400_000L
                                else -> PRIVATE_GROUP_LIFETIME
                            } }) { Text(when (duration) { 3_600_000L -> "1 hour"; 86_400_000L -> "1 day"; else -> "28 days" }) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(text,{ if (it.encodeToByteArray().size <= if (attachment == null) 8192 else 1024) text = it },
                                Modifier.weight(1f),enabled = !working,maxLines = 4,label = { Text(if (attachment != null) "Caption" else "Message") })
                            Button(enabled = canAct && (text.isNotBlank() || attachment != null),onClick = {
                                runAction {
                                    val ok = if (attachment == null) repository.postPrivateGroup(group.id,
                                        JSONObject().put("msgtype","m.text").put("body",text),System.currentTimeMillis()+duration,group.revision)
                                    else repository.postPrivateMedia(group.id,group.revision,attachment,text,duration)
                                    if (ok) { text = ""; draft = null }
                                    ok
                                }
                            }) { Text("Send") }
                        }
                    }
                }
            }
        }
    }
    if (voice && canWrite) MessengerVoiceRecorder(onDraft = { draft = it; voice = false },close = { voice = false },
        requestPermission = { microphone.launch(Manifest.permission.RECORD_AUDIO) },permissionDenied = denied)
}
