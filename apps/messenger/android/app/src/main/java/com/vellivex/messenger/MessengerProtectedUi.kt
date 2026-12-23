// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private class RecentText(val sender: String, val line: ProtectedLine)
private class CheckedPhone(val room: MessengerRoom, val view: ProtectedView)
private fun ProtectedView?.usable() = this != null && stage == ProtectedStage.Active && pending == null && !incomplete

@Composable
internal fun ProtectedChatsDialog(state: MessengerState, owner: String, repository: MatrixRepository, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val active = remember(owner) { AtomicBoolean(false) }
    val phones = remember(owner) { mutableStateMapOf<String, CheckedPhone>() }
    var selected by remember { mutableStateOf<MessengerRoom?>(null) }
    var creating by remember { mutableStateOf(false) }
    var thread by remember { mutableStateOf<PrivateThread?>(null) }
    var chosen by remember { mutableStateOf(emptyList<MessengerRoom>()) }
    var name by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var worker by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(System.currentTimeMillis()) }
    val choices = remember(owner, state.rooms, state.connection) {
        state.contactChecks(owner).filter { state.matchesPrivateCopy(owner, it) }
            .groupBy { it.peerId }.values.mapNotNull { it.singleOrNull() }
    }
    fun reset() {
        selected = null
        thread = null
        creating = false
        chosen = emptyList()
        name = ""
        body = ""
        status = ""
    }
    fun stop() {
        active.set(false)
        worker?.cancel()
        phones.clear()
        reset()
        close()
    }
    LifecycleResumeEffect(owner) {
        active.set(true)
        onPauseOrDispose { active.set(false); worker?.cancel(); phones.clear(); reset() }
    }
    fun permitted(room: MessengerRoom): Boolean {
        val current = repository.state.value
        return current.matchesPrivateCopy(owner, room) && !repository.timerRefreshPending(room.id) &&
            current.rooms.singleOrNull { it.id == room.id }?.sharedTimerUnavailable == false &&
            repository.safetyPolicy(owner)?.visibleRoom(room) == room
    }
    fun visible(room: MessengerRoom, line: ProtectedLine, now: Long): Boolean {
        val policy = repository.safetyPolicy(owner) ?: return false
        val sender = if (line.event.own) owner else room.peerId ?: return false
        return line.expires > now && policy.allows(room.id, sender, line.event.id, line.event.time) &&
            line.group?.thread?.members?.none { it in policy.blocked } != false
    }
    LaunchedEffect(owner) {
        while (true) {
            val now = System.currentTimeMillis()
            tick = now
            val snapshot = phones.values.toList()
            for (item in snapshot) if (!permitted(item.room)) phones.remove(item.room.id)
            val expiry = snapshot.flatMap { it.view.lines }.map { it.expires }.filter { it > now }.minOrNull()
            delay(if (expiry == null) 500L else (expiry - now).coerceIn(1L, 500L))
        }
    }
    val room = selected
    val view = room?.let { phones[it.id]?.view }
    val recent = phones.values.filter { permitted(it.room) }.flatMap { phone ->
        phone.view.lines.filter { visible(phone.room, it, tick) }.map { line ->
            RecentText(if (line.event.own) owner else phone.room.peerId.orEmpty(), line)
        }
    }.sortedByDescending { it.line.event.time }
    val groups = recent.filter { it.line.group != null }.groupBy { checkNotNull(it.line.group).thread }
        .filter { (group, rows) -> rows.any { it.sender == group.creator } }
        .mapValues { (_, rows) -> rows.distinctBy { it.sender to it.line.group?.post } }
    val existing = thread
    val group = remember(existing, name, chosen) { existing ?: PrivateThread.create(owner, name, chosen) }
    val post = remember(group) { group?.let { PrivateThreadPost(it) } }
    val targets = if (existing != null) choices.filter { it.peerId in existing.members } else chosen
    val available = choices.filter { phones[it.id]?.view.usable() && permitted(it) }
    val ready = group != null && group.covers(owner, targets) && targets.all { it in available } &&
        (existing == null || groups.containsKey(existing))
    fun run(block: suspend () -> Unit) {
        if (busy || !active.get()) return
        busy = true
        status = ""
        worker = scope.launch {
            try { block() }
            finally { busy = false }
        }
    }
    suspend fun exchange(target: MessengerRoom, action: ProtectedAction): ProtectedView? {
        if (!active.get()) return null
        val result = repository.protectedExchange(owner, target, action) { active.get() }
        if (result == null || !active.get() || !permitted(target)) {
            phones.remove(target.id)
            return null
        }
        phones[target.id] = CheckedPhone(target, result)
        return result
    }
    fun refresh(list: List<MessengerRoom>) = run {
        var missed = 0
        for (item in list) if (exchange(item, ProtectedAction.Refresh) == null) missed++
        if (missed > 0) status = "Couldn’t check $missed chats. Check verification, timers and signed-in devices."
    }
    fun action(target: MessengerRoom, request: ProtectedAction) = run {
        val result = exchange(target, request)
        if (result == null) {
            status = "Paused. Check both phones and refresh before retrying. A copy may have arrived."
        } else if (request is ProtectedAction.Write || request is ProtectedAction.Resend) {
            body = ""
            status = "Submitted. Refresh to check for delivery and replies."
            delay(900L)
            if (exchange(target, ProtectedAction.Refresh) == null) status = "Submitted. Couldn’t check delivery yet."
        }
    }
    fun sendGroup(posting: PrivateThreadPost) = run sending@{
        val roster = targets.toList()
        val checked = roster.associate { it.id to phones[it.id]?.view?.identity }
        val text = body
        fun current() = active.get() && posting.thread.covers(owner, roster) &&
            roster.all { permitted(it) && phones[it.id]?.view.usable() && checked[it.id] == phones[it.id]?.view?.identity } &&
            (existing == null || phones.values.any { phone -> permitted(phone.room) && phone.view.lines.any { line ->
                line.group?.thread == existing && (if (line.event.own) owner else phone.room.peerId) == existing.creator &&
                    visible(phone.room, line, System.currentTimeMillis())
            } })
        for (target in roster) {
            if (!exchange(target, ProtectedAction.Refresh).usable() || !current()) {
                status = "A member or chat changed. No copies sent. Check the group again."
                return@sending
            }
        }
        var sent = 0
        for (target in roster) {
            val identity = checked[target.id]
            if (!current() || identity == null || exchange(target, ProtectedAction.Write(identity, text, posting)) == null) {
                status = "Submitted $sent copies. Check " + target.peerId + " before retrying. Later members were skipped."
                return@sending
            }
            sent++
            status = "Submitted $sent of " + roster.size
        }
        reset()
        status = "Submitted $sent protected copies. Check all chats to see replies."
    }
    val atHome = room == null && !creating && existing == null
    AlertDialog(onDismissRequest = { stop() }, containerColor = VxPanel,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (atHome) "Protected chats" else room?.title ?: existing?.title ?: "New protected group", color = VxWhite) },
        text = {
            key(room?.id, creating, existing) {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (busy) item { Text("Checking protected chats…", color = VxBlue) }
                    if (status.isNotBlank()) item { Text(status, color = VxWhite) }
                    if (room != null) {
                        item { Text(room.peerId.orEmpty(), color = VxBlue) }
                        item { TextButton(onClick = { refresh(listOf(room)) }, enabled = !busy) { Text("Refresh") } }
                        if (view != null && permitted(room)) {
                            item { PairingDetails(view, busy) { action(room, it) } }
                            if (view.usable()) item {
                                ProtectedEditor(body, { if (!busy) body = it }, !busy, "Send protected text") {
                                    action(room, ProtectedAction.Write(view.identity, body))
                                }
                            }
                            val direct = recent.filter { it.line.group == null && view.lines.contains(it.line) }
                            items(direct) { ProtectedBubble(it, owner) }
                            if (view.lines.any { it.group != null }) item {
                                Text("Group message here. Go back and check all chats to read group replies.", color = VxMuted)
                            }
                        }
                    } else if (atHome) {
                        item {
                            Text("Hybrid post-quantum text test", color = VxBlue)
                            Text("Both people need Alpha 45, one signed-in phone each and a verified direct chat. Choose a contact to pair. Ordinary chats, files and calls keep their existing encryption.", color = VxWhite)
                            Text("Refresh to read recent messages. They last up to a day. Shorter timers apply. Pairing and protected history stay on this phone.", color = VxMuted)
                        }
                        if (choices.isEmpty()) item { Text("Start a new direct chat and verify the contact first.", color = VxWhite) }
                        else item {
                            TextButton(enabled = !busy, onClick = { refresh(choices) }) { Text("Check all chats") }
                            TextButton(enabled = !busy && available.size >= 2, onClick = { reset(); creating = true }) { Text("New protected group") }
                            Text("Pair at least two contacts to create a group.", color = VxMuted)
                        }
                        items(groups.keys.toList()) { entry ->
                            ProtectedChoice(entry.title + " · " + entry.members.size, "Created by " + entry.creator, !busy) {
                                reset()
                                thread = entry
                            }
                        }
                        items(choices) { contact ->
                            val label = if (phones[contact.id]?.view.usable()) "Paired · " else ""
                            ProtectedChoice(contact.title, label + contact.peerId, !busy) {
                                reset()
                                selected = contact
                                refresh(listOf(contact))
                            }
                        }
                        item {
                            Text("Uses libsignal 0.110.0 under AGPLv3. Source and licences", color = VxMuted)
                            SelectionContainer { Text("https://github.com/Vellivex/v-security-suite/tree/qa/messenger-alpha45-protected-chats\nhttps://github.com/signalapp/libsignal/tree/v0.110.0", color = VxBlue, style = MaterialTheme.typography.bodySmall) }
                        }
                    } else {
                        if (existing == null) {
                            item {
                                OutlinedTextField(value = name, onValueChange = { if (it.length <= 48) name = it }, enabled = !busy,
                                    singleLine = true, label = { Text("Group name") }, modifier = Modifier.fillMaxWidth())
                                Text("Select 2–99 paired contacts · " + chosen.size + " selected", color = VxWhite)
                            }
                            items(available) { target ->
                                val picked = target in chosen
                                ProtectedChoice((if (picked) "✓ " else "") + target.title, target.peerId.orEmpty(),
                                    !busy && (picked || chosen.size < GROUP_MAX_MEMBERS - 1)) {
                                    chosen = if (picked) chosen - target else chosen + target
                                }
                            }
                        } else item {
                            Text("Created by " + existing.creator, color = VxBlue)
                            TextButton(enabled = !busy, onClick = { refresh(targets) }) { Text("Refresh group") }
                        }
                        item {
                            Text("Everyone receives the full list of IDs. Each copy is sent separately. Some may arrive even if you stop. Keep this open while sending.", color = VxMuted)
                            if (group != null) Text(group.members.joinToString("\n"), color = VxWhite)
                            if (!ready) Text("Enter a group name and choose paired members, or check all chats again. Replies need a recent message from the creator.", color = VxCoral)
                            ProtectedEditor(body, { if (!busy) body = it }, !busy && ready && post?.allows(body) == true, "Send to all " + targets.size) {
                                if (post != null && ready) sendGroup(post)
                            }
                        }
                        if (existing != null && groups[existing] != null) items(groups[existing].orEmpty()) { ProtectedBubble(it, owner) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { stop() }) { Text(if (busy) "Stop and close" else "Close") } },
        dismissButton = { if (!atHome) TextButton(onClick = { reset() }, enabled = !busy) { Text("Back") } })
}

@Composable
private fun PairingDetails(view: ProtectedView, busy: Boolean, act: (ProtectedAction) -> Unit) {
    var checked by remember(view.pin, view.identity) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (view.incomplete) Text("Some packets could not be read. Check the other phone before continuing.", color = VxCoral)
        val packet = view.pending
        if (packet != null) {
            Text("Delivery unknown. Check with the other person. Retry sends the same sealed packet.", color = VxCoral)
            Button(onClick = { act(ProtectedAction.Resend(packet)) }, enabled = !busy) { Text("Retry packet") }
        } else when (view.stage) {
            ProtectedStage.New -> {
                Text("On both phones, send a pairing request here. Then refresh to compare your codes.", color = VxWhite)
                Button(onClick = { act(ProtectedAction.Start) }, enabled = !busy) { Text("Send pairing request") }
            }
            ProtectedStage.Exchange -> Text("Waiting for the other phone to send its request. Refresh when it does.", color = VxWhite)
            ProtectedStage.Compare -> {
                val digits = checkNotNull(view.pin)
                Text("Compare all 60 digits in person or using another trusted channel. If any differ, close this screen.", color = VxWhite)
                Text(digits.chunked(5).chunked(3).joinToString("\n") { it.joinToString(" ") }, fontFamily = FontFamily.Monospace, color = VxBlue)
                Row {
                    Checkbox(checked, onCheckedChange = { checked = it }, enabled = !busy)
                    Text("I compared all 60 digits and they match.", color = VxWhite)
                }
                Button(onClick = { act(ProtectedAction.Approve(view.identity, digits)) }, enabled = checked && !busy) { Text("Confirm match") }
            }
            ProtectedStage.Waiting -> Text("After you both confirm, refresh on both phones. One of you will need to finish pairing.", color = VxWhite)
            ProtectedStage.Confirm -> Button(onClick = { act(ProtectedAction.Finish) }, enabled = !busy) { Text("Finish pairing") }
            ProtectedStage.Active -> Text("Paired · recent protected texts · newest first", color = VxBlue)
        }
    }
}

@Composable
private fun ProtectedChoice(title: String, detail: String, enabled: Boolean, pick: () -> Unit) {
    Surface(onClick = pick, enabled = enabled, color = VxRaised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(title, color = VxWhite)
            Text(detail, color = VxBlue, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ProtectedEditor(body: String, edit: (String) -> Unit, enabled: Boolean, label: String, send: () -> Unit) {
    Column {
        OutlinedTextField(value = body, onValueChange = { if (it.encodeToByteArray().size <= 3000) edit(it) },
            label = { Text("Protected message") }, maxLines = 5, modifier = Modifier.fillMaxWidth().testTag("protected-text"))
        Button(enabled = enabled && privateCopyTextAllowed(body), onClick = send) { Text(label) }
    }
}

@Composable
private fun ProtectedBubble(row: RecentText, owner: String) {
    Surface(color = VxRaised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(if (row.sender == owner) "You" else row.sender, color = VxBlue, style = MaterialTheme.typography.bodySmall)
            Text(row.line.text, color = VxWhite)
        }
    }
}
