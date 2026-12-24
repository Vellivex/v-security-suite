package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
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

internal class MessengerPollActions(
    val create: (MessengerPoll, (Boolean) -> Unit) -> Unit,
    val vote: (String, List<Int>, (Boolean) -> Unit) -> Unit,
    val end: ((String) -> Unit)? = null,
)

@Composable
internal fun NewMessengerPollDialog(close: () -> Unit, create: (MessengerPoll, (Boolean) -> Unit) -> Unit) {
    var question by remember { mutableStateOf("") }
    var choices by remember { mutableStateOf(listOf("", "")) }
    var multiple by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    val poll = newMessengerPoll(question, choices, multiple)
    AlertDialog(onDismissRequest = { if (!sending) close() }, title = { Text("New poll") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PrivateClipboardProvider {
                OutlinedTextField(question, { if (it.length <= MAX_POLL_QUESTION) question = it },
                    singleLine = true, enabled = !sending, label = { Text("Question") }, modifier = Modifier.fillMaxWidth())
            }
            choices.forEachIndexed { index, choice ->
                PrivateClipboardProvider {
                    OutlinedTextField(choice, { text ->
                        if (text.length <= MAX_POLL_CHOICE) choices = choices.toMutableList().also { it[index] = text }
                    }, singleLine = true, enabled = !sending, label = { Text("Option ${index + 1}") }, modifier = Modifier.fillMaxWidth())
                }
            }
            Row {
                if (choices.size < MAX_POLL_CHOICES) TextButton(onClick = { choices = choices + "" }, enabled = !sending) { Text("Add option") }
                if (choices.size > 2) TextButton(onClick = { choices = choices.dropLast(1) }, enabled = !sending) { Text("Remove last") }
            }
            Row(Modifier.fillMaxWidth().toggleable(value = multiple, enabled = !sending,
                role = Role.Checkbox, onValueChange = { multiple = it }), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = multiple, onCheckedChange = null, enabled = !sending)
                Text("Allow multiple answers")
            }
            Text("Group members can see who voted for each option.", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = {
        TextButton(onClick = {
            if (!sending && poll != null) {
                sending = true
                create(poll) { sent -> sending = false; if (sent) close() }
            }
        }, enabled = poll != null && !sending) { Text(if (sending) "Sending…" else "Send poll") }
    }, dismissButton = { TextButton(onClick = close, enabled = !sending) { Text("Cancel") } })
}

@Composable
internal fun MessengerPollCard(poll: MessengerPoll, enabled: Boolean, end: (() -> Unit)? = null, vote: (List<Int>, (Boolean) -> Unit) -> Unit) {
    var editing by remember(poll.closed) { mutableStateOf(false) }
    var ending by remember(poll.closed) { mutableStateOf(false) }
    var showVotes by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(if (poll.closed) "Poll ended" else "Poll", style = MaterialTheme.typography.labelSmall)
        HeldMessage(poll) {
            Text(poll.question, fontWeight = FontWeight.SemiBold)
            poll.choices.forEachIndexed { index, label ->
                val count = poll.totals[index]
                Text("$label · $count ${if (count == 1) "vote" else "votes"}" + if (index in poll.mine) " · Your vote" else "")
            }
        }
        Text("${poll.voterCount} ${if (poll.voterCount == 1) "voter" else "voters"}", style = MaterialTheme.typography.bodySmall)
        Row {
            if (!poll.closed) TextButton(onClick = { editing = true }, enabled = enabled) { Text(if (poll.mine.isEmpty()) "Vote" else "Change vote") }
            TextButton(onClick = { showVotes = true }, enabled = poll.voterCount > 0) { Text("View votes") }
        }
        if (end != null && !poll.closed) {
            TextButton(onClick = { ending = true }, enabled = enabled) { Text("End poll") }
            if (ending) AlertDialog(onDismissRequest = { ending = false }, title = { Text("End poll?") },
                text = { Text("New votes will no longer count in updated Messenger apps. You cannot reopen this poll.") },
                confirmButton = { TextButton(enabled = enabled, onClick = { ending = false; end() }) { Text("End poll for everyone") } },
                dismissButton = { TextButton(onClick = { ending = false }) { Text("Cancel") } })
        }
    }
    if (showVotes) {
        AlertDialog(onDismissRequest = { showVotes = false }, title = { Text("Poll votes") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(poll.question, fontWeight = FontWeight.SemiBold)
                for ((option, voters) in poll.choices.zip(poll.votersByChoice)) {
                    Text(option, fontWeight = FontWeight.Medium)
                    Text(if (voters.isEmpty()) "No votes" else voters.joinToString("\n"))
                }
            }
        }, confirmButton = { TextButton(onClick = { showVotes = false }) { Text("Done") } })
    }
    if (editing) {
        var selected by remember { mutableStateOf(poll.mine) }
        var sending by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { if (!sending) editing = false }, title = { Text(poll.question) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(if (poll.multiple) "Choose one or more options." else "Choose one option.")
                poll.choices.forEachIndexed { index, label ->
                    val checked = index in selected
                    Row(Modifier.fillMaxWidth().toggleable(value = checked, enabled = !sending, role = Role.Checkbox,
                        onValueChange = { value ->
                            selected = if (!value) selected - index else if (poll.multiple) selected + index else setOf(index)
                        }), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = checked, enabled = !sending, onCheckedChange = null)
                        Text(label)
                    }
                }
                Text("Group members can see who voted for each option.", style = MaterialTheme.typography.bodySmall)
            }
        }, confirmButton = {
            TextButton(enabled = enabled && !sending && selected != poll.mine, onClick = {
                if (!sending) {
                    sending = true
                    vote(selected.sorted()) { sent -> sending = false; if (sent) editing = false }
                }
            }) { Text(if (sending) "Sending…" else if (selected.isEmpty()) "Remove vote" else "Submit vote") }
        }, dismissButton = { TextButton(onClick = { editing = false }, enabled = !sending) { Text("Cancel") } })
    }
}
