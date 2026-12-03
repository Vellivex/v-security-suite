package com.vellivex.messenger

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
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
    val edit: (String, String, String, (Boolean) -> Unit) -> Unit = { _, _, _, done -> done(false) },
    val delete: (String, (Boolean) -> Unit) -> Unit = { _, done -> done(false) },
    val loadEarlier: (() -> Unit)? = null,
)

internal fun MessengerMessage.canDeleteOwn(): Boolean =
    own && delivery == MessengerDelivery.Sent && id.startsWith('$')

internal fun MessengerMessage.canEditText(now: Long = System.currentTimeMillis()): Boolean =
    canDeleteOwn() && editableText && timestampMillis in (now - 15 * 60_000L)..now

internal fun matchesChatSearch(message: MessengerMessage, query: String): Boolean {
    val phrase = query.trim()
    if (phrase.isEmpty()) return true
    val text = messengerTransferName(message.text) ?: message.text
    return text.contains(phrase, ignoreCase = true) || message.attachment?.name?.contains(phrase, ignoreCase = true) == true
}

internal fun replySummary(message: MessengerMessage?): String {
    if (message == null) return "Earlier message"
    if (message.attachment != null) return safeMediaName(message.attachment.name)
    messengerTransferName(message.text)?.let { return it }
    return message.text.take(100).replace(Regex("\\s+"), " ").trim().ifEmpty { "Message" }
}

@Composable
internal fun MessageActionsMenu(message: MessengerMessage, reply: () -> Unit, react: (String, Boolean) -> Unit,
    edit: () -> Unit, delete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "Message actions") }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Reply") }, onClick = { menu = false; reply() })
            DropdownMenuItem(text = { Text("React") }, onClick = { menu = false; picking = true })
            if (message.canEditText()) DropdownMenuItem(text = { Text("Edit") }, onClick = { menu = false; edit() })
            if (message.canDeleteOwn()) DropdownMenuItem(text = { Text("Delete for everyone") }, onClick = { menu = false; delete() })
        }
    }
    if (picking) AlertDialog(onDismissRequest = { picking = false }, title = { Text("React to message") },
        text = { Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            for (emoji in MESSENGER_REACTIONS) {
                val mine = message.reactions.any { it.emoji == emoji && it.mine }
                TextButton(onClick = { picking = false; react(emoji, !mine) }, modifier = Modifier.semantics {
                    contentDescription = if (mine) "Remove $emoji reaction" else "Add $emoji reaction"
                }) { Text(emoji) }
            }
        } }, confirmButton = { TextButton(onClick = { picking = false }) { Text("Close") } })
}

@Composable
internal fun EditMessageDialog(original: MessengerMessage, close: () -> Unit, save: (String, (Boolean) -> Unit) -> Unit) {
    var text by remember(original.id) { mutableStateOf(original.text) }
    var saving by remember(original.id) { mutableStateOf(false) }
    var failed by remember(original.id) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { if (!saving) close() }, title = { Text("Edit message") },
        text = { OutlinedTextField(value = text, onValueChange = {
            if (it.encodeToByteArray().size <= 4096) { text = it; failed = false }
        }, enabled = !saving, label = { Text("Message") }, maxLines = 6, isError = failed,
            supportingText = if (failed) { { Text("Couldn’t save. Check your connection or reopen the message.") } } else null) },
        confirmButton = { TextButton(enabled = !saving && text != original.text && text.isNotBlank(), onClick = {
            saving = true
            save(text) { ok -> saving = false; if (ok) close() else failed = true }
        }) { Text("Save edit") } },
        dismissButton = { TextButton(enabled = !saving, onClick = close) { Text("Cancel") } })
}

@Composable
internal fun DeleteMessageDialog(close: () -> Unit, delete: ((Boolean) -> Unit) -> Unit) {
    var deleting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { if (!deleting) close() }, title = { Text("Delete for everyone?") },
        text = { Text(if (failed) "Couldn’t delete this message. Check your connection and try again."
            else "This removes the message from the conversation. Copies people have already saved may remain.") },
        confirmButton = { TextButton(enabled = !deleting, onClick = {
            deleting = true
            delete { ok -> deleting = false; if (ok) close() else failed = true }
        }) { Text("Delete") } }, dismissButton = { TextButton(enabled = !deleting, onClick = close) { Text("Cancel") } })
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
