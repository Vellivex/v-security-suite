// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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

@Composable
internal fun ChatProtectionDialog(room: MessengerRoom, connected: Boolean, checkCode: (() -> Unit)?, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, containerColor = VxPanel,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Encryption details", color = VxWhite) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Text(room.automaticStatus(connected) ?: "Encryption paused", color = VxBlue,
                        style = MaterialTheme.typography.titleMedium)
                    Text(room.protectionExplanation(connected), color = VxWhite)
                }
                room.identityReminder()?.let { reminder -> item { Text(reminder, color = VxWhite) } }
                item {
                    Text("A lock beside a message means it used automatic encryption. Earlier messages keep their original protection. The server can still see accounts and conversation metadata.",
                        color = VxMuted, style = MaterialTheme.typography.bodySmall)
                }
                item {
                    Text("Source and licences · libsignal 0.110.0 · AGPLv3", color = VxMuted)
                    SelectionContainer {
                        Text("https://github.com/Vellivex/v-security-suite\nhttps://github.com/signalapp/libsignal/tree/v0.110.0",
                            color = VxBlue, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close") } },
        dismissButton = {
            if (checkCode != null) TextButton(onClick = checkCode, enabled = connected) { Text("Contact security code") }
        })
}

private class EarlierText(val sender: String, val line: ProtectedLine)
private class EarlierChat(val room: MessengerRoom, val lines: List<ProtectedLine>)

/** Alpha 45 paired sessions use separate keys. Reading them never starts or resumes a send. */
@Composable
internal fun EarlierProtectedHistory(state: MessengerState, owner: String, repository: MatrixRepository, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val active = remember(owner) { AtomicBoolean(false) }
    val chats = remember(owner) { mutableStateMapOf<String, EarlierChat>() }
    var worker by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(System.currentTimeMillis()) }
    val choices = remember(owner, state.rooms, state.connection) {
        state.contactChecks(owner).filter { state.matchesPrivateCopy(owner, it) && !it.firstContact }
            .groupBy { it.peerId }.values.mapNotNull { it.singleOrNull() }
    }
    fun stop() {
        active.set(false)
        worker?.cancel()
        chats.clear()
    }
    LifecycleResumeEffect(owner) {
        active.set(true)
        onPauseOrDispose { stop() }
    }
    fun permitted(room: MessengerRoom): Boolean {
        val current = repository.state.value
        return current.matchesPrivateCopy(owner, room) && !repository.timerRefreshPending(room.id) &&
            current.rooms.singleOrNull { it.id == room.id }?.let { !it.sharedTimerUnavailable && !it.firstContact } == true &&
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
            for (chat in chats.values.toList()) {
                if (!permitted(chat.room)) chats.remove(chat.room.id)
                else if (chat.lines.any { it.expires <= now })
                    chats[chat.room.id] = EarlierChat(chat.room, chat.lines.filter { it.expires > now })
            }
            val expiry = chats.values.flatMap { it.lines }.minOfOrNull { it.expires }
            delay(if (expiry == null) 500L else (expiry - now).coerceIn(1L, 500L))
        }
    }
    val recent = chats.values.filter { permitted(it.room) }.flatMap { chat ->
        chat.lines.filter { visible(chat.room, it, tick) }.map { line ->
            EarlierText(if (line.event.own) owner else chat.room.peerId.orEmpty(), line)
        }
    }.sortedByDescending { it.line.event.time }
    val groups = recent.filter { it.line.group != null }.groupBy { checkNotNull(it.line.group).thread }
        .filter { (group, rows) -> rows.any { it.sender == group.creator } }
        .mapValues { (_, rows) -> rows.distinctBy { it.sender to it.line.group?.post } }
    fun refresh() {
        if (busy || !active.get()) return
        busy = true
        status = ""
        chats.clear()
        worker = scope.launch {
            try {
                var missed = 0
                for (target in choices) {
                    if (!active.get()) return@launch
                    val result = repository.protectedExchange(owner, target, ProtectedAction.Refresh) { active.get() }
                    if (!active.get()) return@launch
                    if (result == null || !permitted(target)) missed++
                    else {
                        if (result.incomplete) missed++
                        chats[target.id] = EarlierChat(target, result.lines.filter { it.expires > System.currentTimeMillis() })
                    }
                }
                status = if (missed > 0) "No earlier history was available in some chats." else "Up to date"
            } finally { busy = false }
        }
    }
    fun dismiss() { stop(); close() }
    AlertDialog(onDismissRequest = { dismiss() }, containerColor = VxPanel,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Earlier protected messages", color = VxWhite) },
        text = {
            LazyColumn(Modifier.testTag("earlier-protected-history"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("Read-only history from Alpha 45", color = VxBlue)
                    Text("Only unexpired messages from this phone appear here. Send new messages in your usual conversations.",
                        color = VxWhite)
                }
                if (choices.isEmpty()) item { Text("No earlier conversations available.", color = VxMuted) }
                else item {
                    TextButton(enabled = !busy, onClick = { refresh() }) { Text(if (busy) "Checking…" else "Check history") }
                    if (status.isNotEmpty()) Text(status, color = VxMuted)
                    if (!busy && status.isNotEmpty() && recent.none { it.line.group == null } && groups.isEmpty())
                        Text("No messages within their original timers.", color = VxWhite)
                }
                for ((group, rows) in groups) {
                    item { Text(group.title + " · " + group.creator, color = VxBlue) }
                    items(rows) { EarlierBubble(it, owner) }
                }
                for (chat in chats.values.filter { permitted(it.room) }) {
                    val lines = chat.lines.filter { it.group == null && visible(chat.room, it, tick) }
                    if (lines.isNotEmpty()) {
                        item { Text(chat.room.title + " · " + chat.room.peerId, color = VxBlue) }
                        items(lines.sortedByDescending { it.event.time }) {
                            EarlierBubble(EarlierText(if (it.event.own) owner else chat.room.peerId.orEmpty(), it), owner)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { dismiss() }) { Text(if (busy) "Stop and close" else "Close") } })
}

@Composable
private fun EarlierBubble(row: EarlierText, owner: String) {
    Surface(color = VxRaised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(if (row.sender == owner) "You" else row.sender, color = VxBlue, style = MaterialTheme.typography.bodySmall)
            HeldMessage(row.line.text) { Text(row.line.text, color = VxWhite) }
        }
    }
}
