package com.vellivex.messenger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

@Composable
internal fun ContactChecksDialog(state: MessengerState, owner: String, open: (MessengerRoom) -> Unit, close: () -> Unit) {
    if (!state.canReviewContacts(owner)) return
    val contacts = remember(state.rooms, owner) { state.contactChecks(owner) }
    AlertDialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        containerColor = VxPanel, title = { Text("Contact checks", color = VxWhite) },
        text = {
            LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("Your unarchived direct chats, with key warnings first. This list uses the latest checks on this phone. Tap a chat to open it.",
                        color = VxMuted, style = MaterialTheme.typography.bodyMedium)
                }
                if (contacts.isEmpty()) item { Text("No direct chats to review.", color = VxWhite) }
                items(contacts, key = { it.id }) { room ->
                    Surface(onClick = { open(room) }, enabled = !state.busy, shape = MaterialTheme.shapes.medium,
                        color = VxRaised, contentColor = VxWhite) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(room.contactCheckLabel(), fontWeight = FontWeight.SemiBold,
                                color = when {
                                    room.contactWarning() -> VxCoral
                                    room.peerVerified -> VxBlue
                                    else -> VxWhite
                                })
                            Text(room.peerId.orEmpty(), color = VxWhite)
                            if (room.contactWarning()) Text("Compare the contact security code before sending.",
                                color = VxMuted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close", color = VxBlue) } })
}
