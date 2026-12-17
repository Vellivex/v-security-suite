package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal class MessengerChatActions(
    val reply: (String, String, () -> Unit) -> Unit,
    val react: (String, String, Boolean) -> Unit,
    val edit: (String, String, (Boolean) -> Unit) -> Unit = { _, _, done -> done(false) },
    val forward: (String, String, (Boolean) -> Unit) -> Unit = { _, _, done -> done(false) },
    val timed: (String, ChatExpiry, String?, () -> Unit) -> Unit = { _, _, _, _ -> },
    val earlier: ((Boolean) -> Unit) -> Unit = { it(false) },
    val setPinned: (Boolean) -> Unit = {},
    val pinMessage: ((String, Boolean, Long) -> Unit)? = null,
)

internal fun replySummary(message: MessengerMessage?): String {
    if (message == null) return "Earlier message"
    if (message.attachment != null) return safeMediaName(message.attachment.name)
    messengerTransferName(message.text)?.let { return it }
    return parseChatDisplay(message.text).text.take(100).replace(Regex("\\s+"), " ").trim().ifEmpty { "Message" }
}

@Composable
internal fun MessageActionsMenu(message: MessengerMessage, reply: () -> Unit, react: (String, Boolean) -> Unit,
    edit: (() -> Unit)? = null, forward: (() -> Unit)? = null,
    safety: (() -> Unit)? = null, active: Boolean = true, pin: ((Long) -> Unit)? = null) {
    var pinning by remember(message.id) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "Message actions") }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (active) DropdownMenuItem(text = { Text("Reply") }, onClick = { menu = false; reply() })
            if (active && edit != null && message.canEdit()) DropdownMenuItem(text = { Text("Edit") }, onClick = { menu = false; edit() })
            if (active && forward != null && message.canForward()) DropdownMenuItem(text = { Text("Forward") }, onClick = { menu = false; forward() })
            if (active) DropdownMenuItem(text = { Text("React") }, onClick = { menu = false; picking = true })
            if (safety != null) DropdownMenuItem(text = { Text(if (message.own) "Delete message" else "Delete, block or report") },
                onClick = { menu = false; safety() })
            if (active && pin != null && message.canPinMessage()) DropdownMenuItem(
                text = { Text(if (message.messagePinned) "Unpin message" else "Pin message for everyone") },
                onClick = { menu = false; if (message.messagePinned) pin(0L) else pinning = true })
        }
    }
    if (pinning && pin != null) AlertDialog(onDismissRequest = { pinning = false }, title = { Text("Pin for everyone") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Choose how long to pin this message. A fourth pin replaces the oldest. Timed messages still expire.")
            for ((duration, title) in pinDurations)
                TextButton(onClick = { pinning = false; pin(duration) }) { Text(title) }
        } }, confirmButton = { TextButton(onClick = { pinning = false }) { Text("Cancel") } })
    if (picking) AlertDialog(onDismissRequest = { picking = false }, title = { Text("React to message") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            var custom by remember { mutableStateOf("") }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                for (emoji in MESSENGER_REACTIONS) {
                    val mine = message.reactions.any { it.emoji == emoji && it.mine }
                    TextButton(onClick = { picking = false; react(emoji, !mine) }, modifier = Modifier.semantics {
                        contentDescription = if (mine) "Remove $emoji reaction" else "Add $emoji reaction"
                    }) { Text(emoji) }
                }
            }
            OutlinedTextField(custom, { if (it.length <= 48) custom = it }, singleLine = true,
                label = { Text("Emoji from your keyboard") })
            if (custom.isNotEmpty()) {
                val mine = message.reactions.any { it.emoji == custom && it.mine }
                TextButton(enabled = validChatReaction(custom), onClick = { picking = false; react(custom, !mine) }) {
                    Text(if (mine) "Remove reaction" else "Add reaction")
                }
            }
        } }, confirmButton = { TextButton(onClick = { picking = false }) { Text("Close") } })
}

@Composable
internal fun ReactionCounts(message: MessengerMessage, enabled: Boolean, react: (String, Boolean) -> Unit) {
    if (message.reactions.isEmpty()) return
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        for (reaction in message.reactions) {
            TextButton(onClick = { react(reaction.emoji, !reaction.mine) }, enabled = enabled,
                modifier = Modifier.padding(end = 2.dp).semantics {
                    contentDescription = "${reaction.emoji}, ${reaction.count} reactions" + if (reaction.mine) ", including yours" else ""
                }) { Text("${reaction.emoji} ${reaction.count}") }
        }
    }
}

@Composable
internal fun ChatSearchDialog(state: MessengerState, actions: MessengerChatActions, close: () -> Unit,
    select: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var more by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(false) }
    val matches = remember(query, state.messages) { searchChatMessages(state.messages, query) }
    AlertDialog(onDismissRequest = close, title = { Text("Search conversation") }, text = { Column {
        OutlinedTextField(query, { query = it.take(128) }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), label = { Text("Text, sender or filename") })
        if (query.isNotBlank()) {
            if (matches.isEmpty()) Text("No matches in loaded messages.")
            LazyColumn(Modifier.heightIn(max = 280.dp)) {
                items(matches, key = { it.id }) { msg ->
                    TextButton(onClick = { select(msg.id) }) { Text(replySummary(msg)) }
                }
            }
            if (more) TextButton(onClick = {
                loading = true
                actions.earlier { remaining -> loading = false; more = remaining }
            }, enabled = !loading && !state.busy) { Text(if (loading) "Loading…" else "Search earlier messages") }
        }
    } }, confirmButton = { TextButton(onClick = close) { Text("Close") } })
}

@Composable
internal fun ChatEditDialog(message: MessengerMessage, actions: MessengerChatActions, close: () -> Unit) {
    var draft by remember(message.id) { mutableStateOf(message.text) }
    var saving by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text("Edit message") }, text = {
        OutlinedTextField(draft, { if (it.encodeToByteArray().size <= 4096) draft = it }, label = { Text("Message") })
    }, confirmButton = { TextButton(onClick = {
        saving = true
        actions.edit(message.id, draft) { ok -> saving = false; if (ok) close() }
    }, enabled = !saving && draft.isNotBlank() && draft != message.text) { Text("Save") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
internal fun ChatForwardDialog(message: MessengerMessage, rooms: List<MessengerRoom>, actions: MessengerChatActions, close: () -> Unit) {
    var selected by remember(message.id) { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    val recipient = rooms.find { it.id == selected }
    AlertDialog(onDismissRequest = close, title = { Text("Forward message") }, text = { Column {
        Text(replySummary(message))
        if (message.attachment != null) Text("Forwarding downloads the attachment and uploads a newly encrypted copy.")
        if (rooms.isEmpty()) Text("No other verified conversations.")
        LazyColumn(Modifier.heightIn(max = 230.dp)) {
            items(rooms, key = { it.id }) { room ->
                TextButton(onClick = { selected = room.id }) {
                    Text((if (room.id == selected) "✓ " else "") + room.title + (if (room.isGroup) " (group)" else ""))
                }
            }
        }
    } }, confirmButton = { TextButton(onClick = {
        if (recipient != null) {
            sending = true
            actions.forward(message.id, recipient.id) { ok -> sending = false; if (ok) close() }
        }
    }, enabled = !sending && recipient != null) { Text("Forward") } }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
internal fun ChatExpiryDialog(selected: ChatExpiry?, forConversation: Boolean, saving: Boolean, error: String?,
    select: (ChatTimerChoice) -> Unit, inherit: (() -> Unit)?, close: () -> Unit) {
    AlertDialog(onDismissRequest = { if (!saving) close() },
        title = { Text(if (forConversation) "Default timer for my texts" else "Timer for next text") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            if (forConversation) Text("Applies to new texts and replies you write in this conversation on this device. Timed texts need a connection to send.")
            Text("The timer starts when the server receives your message. Updated Messenger apps hide it at expiry. Encrypted history, backups and copies the recipient saves can remain.")
            for (duration in listOf(null) + ChatExpiry.entries) TextButton(enabled = !saving,
                onClick = { select(ChatTimerChoice(duration)) }) {
                Text((if (selected == duration) "✓ " else "") + (duration?.label ?: "Off"))
            }
            if (inherit != null) TextButton(onClick = inherit) { Text("Use conversation default") }
            Text("Use an updated Messenger app on each phone for the new timer lengths.")
            CustomChatTimer(saving, select)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } }, confirmButton = { TextButton(enabled = !saving, onClick = close) { Text("Close") } })
}
