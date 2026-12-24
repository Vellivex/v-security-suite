package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class ThreadPage { Inbox, Write, Review, Sending, Finished }

@Composable
internal fun PrivateGroupsDialog(state: MessengerState, owner: String, repository: MatrixRepository, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val active = remember(owner) { AtomicBoolean(false) }
    var worker by remember { mutableStateOf<Job?>(null) }
    var page by remember { mutableStateOf(ThreadPage.Inbox) }
    var selected by remember { mutableStateOf(emptyList<MessengerRoom>()) }
    var existing by remember { mutableStateOf<PrivateThread?>(null) }
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var expiry by remember { mutableStateOf(ChatExpiry.Day) }
    var revision by remember { mutableStateOf(0) }
    var sent by remember { mutableStateOf(0) }
    var snapshot by remember { mutableStateOf(emptyList<PrivateThreadRow>()) }
    var loading by remember { mutableStateOf(true) }
    var incomplete by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(System.currentTimeMillis()) }
    val choices = remember(state.rooms, state.connection, owner) {
        state.contactChecks(owner).filter { state.matchesPrivateCopy(owner, it) }
            .groupBy { it.peerId }.values.mapNotNull { it.singleOrNull() }
    }
    fun stop() { active.set(false); worker?.cancel(); snapshot = emptyList(); body = ""; close() }
    LifecycleResumeEffect(owner) {
        active.set(true)
        onPauseOrDispose { active.set(false); worker?.cancel(); snapshot = emptyList(); body = "" }
    }
    LaunchedEffect(owner, revision) {
        loading = true
        incomplete = false
        val found = mutableListOf<PrivateThreadRow>()
        // Bounded local snapshots only. An incomplete view is labelled, never
        // interpreted as approval for a smaller set of recipients.
        for (contact in choices) {
            val batch = repository.localThreadRows(owner, contact)
            if (batch == null) incomplete = true else found.addAll(batch)
            if (found.size >= 1000) { incomplete = true; break }
        }
        snapshot = found.take(1000)
        loading = false
    }
    fun permitted(row: PrivateThreadRow, at: Long): Boolean {
        val policy = repository.safetyPolicy(owner) ?: return false
        return !repository.timerRefreshPending(row.source.id) &&
            row.info.thread.members.none { it in policy.blocked } &&
            row.visible(repository.state.value, owner, policy, at)
    }
    LaunchedEffect(owner) {
        while (true) {
            val now = System.currentTimeMillis()
            if (now < tick) { stop(); break }
            tick = now
            snapshot = snapshot.filter { permitted(it, now) }
            val next = snapshot.minOfOrNull { it.message.expiresAt ?: now }
            delay(if (next == null) 750L else (next - now).coerceIn(1L, 750L))
        }
    }
    val live = remember(snapshot, state.rooms, state.connection, tick) {
        privateThreads(snapshot.filter { permitted(it, tick) })
    }
    val current = existing
    val rows = current?.let { live[it] }.orEmpty()
    val anchor = rows.firstOrNull { it.message.sender == current?.creator }
    val group = remember(current, title, selected) { current ?: PrivateThread.create(owner, title, selected) }
    val post = remember(group) { group?.let { PrivateThreadPost(it) } }
    val waiting = selected.any { target ->
        state.rooms.firstOrNull { it.id == target.id }?.sharedTimerUnavailable != false ||
            repository.timerRefreshPending(target.id)
    }
    val ready = !waiting && post != null && state.privateListReady(owner, selected) && post.thread.covers(owner, selected) &&
        post.allows(body) && (current == null || anchor != null)
    fun start(thread: PrivateThread?) {
        existing = thread
        selected = thread?.let { state.threadRecipients(owner, it) }.orEmpty()
        title = thread?.title.orEmpty()
        body = ""
        page = ThreadPage.Write
    }
    fun back() {
        when (page) {
            ThreadPage.Review -> page = ThreadPage.Write
            ThreadPage.Write -> { body = ""; selected = emptyList(); existing = null; page = ThreadPage.Inbox }
            ThreadPage.Sending -> Unit
            else -> stop()
        }
    }
    fun submit() {
        val proof = post ?: return
        if (page != ThreadPage.Review || !active.get() || !ready) return
        val audience = selected.toList()
        val message = body
        val maxAge = expiry
        val creatorRow = anchor
        page = ThreadPage.Sending
        sent = 0
        worker = scope.launch {
            for (contact in audience) {
                if (!repository.sendThreadCopy(owner, audience, contact, proof, message, maxAge, creatorRow) {
                    active.get() && (creatorRow == null || permitted(creatorRow, System.currentTimeMillis()))
                }) break
                sent++
            }
            body = ""
            page = ThreadPage.Finished
        }
    }
    val heading = when (page) {
        ThreadPage.Inbox -> "Private groups"
        ThreadPage.Write -> current?.title ?: "New private group"
        ThreadPage.Review -> "Review everyone"
        ThreadPage.Sending -> "Sending"
        ThreadPage.Finished -> "Sent $sent of " + selected.size
    }
    AlertDialog(onDismissRequest = { back() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        containerColor = VxPanel, title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(heading, modifier = Modifier.weight(1f), color = VxWhite)
                MessengerLockButton()
            }
        },
        text = {
            key(page) {
                when (page) {
                    ThreadPage.Inbox -> ThreadList(live, loading, incomplete, { start(it) }, { revision++ })
                    ThreadPage.Write -> PrivateGroupComposer(current, rows, title, { title = it }, body, { body = it },
                        choices, selected, { selected = it }, expiry, { expiry = it },
                        selected.any { !state.matchesPrivateCopy(owner, it) }, waiting)
                    ThreadPage.Review -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        item {
                            Text(title, color = VxBlue)
                            Text(body, color = VxWhite)
                            Text("Every recipient gets the full member list including your ID. The service sees the individual connections and timing. It can infer who is in the group.", color = VxMuted)
                            Text("Separate encrypted copies last up to " + expiry.label + ". Shorter chat timers apply. People can save copies. Keep this screen open. Large groups can take several minutes. A failed send can leave some people out.", color = VxMuted)
                            Text("Sending as " + owner, color = VxBlue)
                            if (!ready) Text("A contact, timer or group changed. Reopen the group and review again.", color = VxCoral)
                        }
                        items(selected) { Text(it.peerId.orEmpty(), color = VxWhite) }
                    }
                    ThreadPage.Sending -> Text("Sent $sent of " + selected.size + ". Stopping cannot recall earlier copies.", color = VxWhite)
                    ThreadPage.Finished -> Text(if (sent == selected.size) "Check the direct chats for each copy. Reopen Private groups to see recent replies."
                        else "Stopped at " + selected[sent].peerId + ". Check that chat before retrying. A copy may have arrived. Later contacts were skipped.", color = VxWhite)
                }
            }
        }, confirmButton = {
            when (page) {
                ThreadPage.Inbox -> TextButton(onClick = { start(null) }) { Text("New group") }
                ThreadPage.Write -> TextButton(enabled = ready && !state.busy, onClick = { page = ThreadPage.Review }) { Text("Review") }
                ThreadPage.Review -> TextButton(enabled = ready && !state.busy, onClick = { submit() }) { Text("Send to " + selected.size) }
                ThreadPage.Sending -> TextButton(onClick = { stop() }) { Text("Stop sending") }
                ThreadPage.Finished -> TextButton(onClick = { stop() }) { Text("Done") }
            }
        }, dismissButton = {
            if (page != ThreadPage.Sending && page != ThreadPage.Finished)
                TextButton(onClick = { back() }) { Text(if (page == ThreadPage.Inbox) "Close" else "Back") }
        })
}

@Composable
private fun ThreadList(groups: Map<PrivateThread, List<PrivateThreadRow>>, loading: Boolean, incomplete: Boolean,
    open: (PrivateThread) -> Unit, refresh: () -> Unit) {
    LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("Review a text and send it to each member in a separate chat. No shared room is created. To change members, start a new group.", color = VxMuted)
            Text("Only recent copies on this phone appear here, while a message from the creator remains. Read other messages in the direct chats.", color = VxMuted)
            if (incomplete) Text("Some chats or older copies could not be checked.", color = VxCoral)
            if (!loading && groups.isEmpty()) Text("No recent groups here.", color = VxWhite)
            TextButton(enabled = !loading, onClick = refresh) { Text(if (loading) "Checking chats…" else "Refresh replies") }
        }
        items(groups.keys.sortedByDescending { groups[it]?.firstOrNull()?.message?.timestampMillis }) { group ->
            Surface(onClick = { open(group) }, color = VxRaised, shape = MaterialTheme.shapes.medium) {
                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                    Text(group.title + " · " + group.members.size, color = VxWhite)
                    Text("Created by " + group.creator, color = VxBlue)
                }
            }
        }
    }
}

@Composable
internal fun PrivateGroupComposer(current: PrivateThread?, rows: List<PrivateThreadRow>, title: String, name: (String) -> Unit,
    body: String, write: (String) -> Unit, choices: List<MessengerRoom>, selected: List<MessengerRoom>,
    choose: (List<MessengerRoom>) -> Unit, expiry: ChatExpiry, change: (ChatExpiry) -> Unit, changed: Boolean, waiting: Boolean) {
    LazyColumn(Modifier.fillMaxWidth().testTag("private-group-composer"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            if (current == null) {
                OutlinedTextField(value = title, onValueChange = { if (it.length <= 48) name(it) },
                    label = { Text("Group name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (title.isNotEmpty() && !validThreadName(title)) Text("Use letters and numbers without outer spaces.", color = VxCoral)
            } else {
                Text("Created by " + current.creator + " · " + current.members.size + " people", color = VxBlue)
                if (rows.isEmpty()) Text("The creator’s message is no longer available. Check the direct chats.", color = VxCoral)
                else if (selected.isEmpty()) Text("To reply, you need one encrypted direct chat per person. Check all contacts first.", color = VxCoral)
            }
            PrivateClipboardProvider {
                OutlinedTextField(value = body, onValueChange = { if (it.length <= 4096) write(it) }, maxLines = 5,
                    label = { Text(if (current == null) "First message" else "Reply to everyone") }, modifier = Modifier.fillMaxWidth())
            }
            if (body.isNotEmpty() && (body.contains("||") || !privateCopyTextAllowed(body) ||
                !privateCopyTextAllowed(privateThreadPrefix(title) + body)))
                Text("Use a shorter plain text without spoiler markers.", color = VxCoral)
            TextButton(onClick = { change(when (expiry) {
                ChatExpiry.Hour -> ChatExpiry.Day
                ChatExpiry.Day -> ChatExpiry.Week
                else -> ChatExpiry.Hour
            }) }) { Text("Maximum time · " + expiry.label) }
            if (changed) Text("A contact changed. Go back and check the members again.", color = VxCoral)
            else if (waiting) Text("Waiting for chat timers to sync. If this continues, open each chat and check its timer.", color = VxMuted)
            if (current == null) Text("Choose 2–99 contacts · " + selected.size + " selected", color = VxWhite)
            else Text("Recent messages · newest first", color = VxWhite)
        }
        if (current == null) {
            items(choices, key = { it.id }) { room ->
                val picked = selected.any { it.id == room.id }
                Surface(onClick = { choose(if (picked) selected.filterNot { it.id == room.id } else selected + room) },
                    enabled = picked || selected.size < GROUP_MAX_MEMBERS - 1, shape = MaterialTheme.shapes.medium, color = VxRaised) {
                    Column(Modifier.fillMaxWidth().padding(10.dp)) {
                        Text((if (picked) "✓ " else "") + room.title, color = if (picked) VxBlue else VxWhite)
                        Text(room.peerId.orEmpty(), color = VxMuted)
                    }
                }
            }
        } else {
            items(rows) { row ->
                Column {
                    Text(row.message.sender, color = VxBlue, style = MaterialTheme.typography.bodySmall)
                    HeldMessage(row.text) { Text(row.text, color = VxWhite) }
                }
            }
            if (rows.isNotEmpty()) {
                item { Text("Members", color = VxBlue) }
                items(current.members) { Text(it, color = VxWhite) }
            }
        }
    }
}
