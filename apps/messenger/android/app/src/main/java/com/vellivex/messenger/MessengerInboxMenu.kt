package com.vellivex.messenger

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

@Composable
internal fun InboxRoomMenu(title: String, pinned: Boolean, archived: Boolean, enabled: Boolean, move: (InboxDestination) -> Unit) {
    var show by remember { mutableStateOf(false) }
    Box {
        IconButton(enabled = enabled, onClick = { show = true }) {
            Icon(Icons.Outlined.MoreVert, "Manage chat with $title")
        }
        DropdownMenu(expanded = show, onDismissRequest = { show = false }) {
            if (!archived) DropdownMenuItem(text = { Text(if (pinned) "Unpin chat" else "Pin chat") },
                onClick = { show = false; move(if (pinned) InboxDestination.Inbox else InboxDestination.Pinned) })
            DropdownMenuItem(text = { Text(if (archived) "Unarchive chat" else "Archive chat") },
                onClick = { show = false; move(if (archived) InboxDestination.Inbox else InboxDestination.Archived) })
        }
    }
}
