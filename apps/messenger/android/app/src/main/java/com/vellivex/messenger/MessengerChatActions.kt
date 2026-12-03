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
)

internal fun replySummary(message: MessengerMessage?): String {
    if (message == null) return "Earlier message"
    if (message.attachment != null) return safeMediaName(message.attachment.name)
    if (MessengerCipherRelay.isPackage(message.text)) return "V Cipher package"
    return message.text.take(100).replace(Regex("\\s+"), " ").trim().ifEmpty { "Message" }
}

@Composable
internal fun MessageActionsMenu(message: MessengerMessage, reply: () -> Unit, react: (String, Boolean) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "Message actions") }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Reply") }, onClick = { menu = false; reply() })
            DropdownMenuItem(text = { Text("React") }, onClick = { menu = false; picking = true })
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
