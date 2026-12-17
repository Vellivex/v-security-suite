package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

internal fun MessengerRoom.isAdditionalRecipient(currentRoom: String) = id != currentRoom && !isGroup &&
    !peerId.isNullOrBlank() && membership == MessengerMembership.Joined && encrypted && peerVerified

internal fun additionalRecipients(state: MessengerState, source: String): List<MessengerRoom> =
    state.rooms.filter { it.isAdditionalRecipient(source) && it.peerId != state.userId &&
        it.peerId != state.selectedRoom?.peerId }.distinctBy { it.peerId }

@Composable
internal fun AdditionalMediaRecipients(choices: List<MessengerRoom>, selected: List<MessengerRoom>,
    enabled: Boolean, change: (List<MessengerRoom>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    if (choices.isEmpty() && selected.isEmpty()) return
    for (room in selected) Text("Also to ${room.title} · ${room.peerId}")
    TextButton(enabled = enabled, onClick = { open = true }) {
        Text(if (selected.isEmpty()) "Add other recipients" else "Change recipients")
    }
    if (!open) return
    var draft by remember { mutableStateOf(selected) }
    AlertDialog(onDismissRequest = { open = false }, title = { Text("Send separate copies") },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            Text("Choose up to four more verified contacts. Each gets a separate encrypted copy of this attachment and caption.")
            for (contact in choices) {
                val checked = draft.any { it.id == contact.id }
                TextButton(enabled = checked || draft.size < 4, onClick = {
                    draft = if (checked) draft.filterNot { it.id == contact.id } else draft + contact
                }) { Text((if (checked) "✓ " else "") + "${contact.title} · ${contact.peerId}") }
            }
            TextButton(onClick = { draft = emptyList() }) { Text("Clear choices") }
        } }, confirmButton = { TextButton(onClick = {
            change(draft.filter { chosen -> choices.any { it.id == chosen.id && it.peerId == chosen.peerId } })
            open = false
        }) { Text("Review") } }, dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } })
}
