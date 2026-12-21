package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import org.json.JSONObject

// Stored only in the account's encrypted personal inbox. A shared profile, message,
// notification or invitation must never pick up a private nickname or note.
internal data class PrivateContact(val reference: String, val nickname: String, val note: String) {
    init {
        require(Regex("[A-Za-z0-9+/]{43}").matches(reference))
        require(nickname.isNotEmpty() || note.isNotEmpty())
        require(nickname.length <= 50 && nickname == nickname.trim() && nickname.none { it == '@' || it == ':' })
        require(note.length <= 500 && note == note.trim())
        require((nickname + note).all { !it.isISOControl() && it !in '\u2028'..'\u2029' &&
            Character.getType(it) != Character.FORMAT.toInt() })
        (nickname + note).encodeToByteArray(throwOnInvalidSequence = true)
    }

    fun json() = JSONObject().put("reference", reference).put("nickname", nickname).put("note", note)
    override fun toString() = "PrivateContact(redacted)"

    companion object {
        fun read(contacts: JSONObject): Map<String, PrivateContact> = contacts.keys().asSequence().associateWith { id ->
            val data = contacts.getJSONObject(id)
            require(data.length() == 3)
            PrivateContact(data.get("reference") as String, data.get("nickname") as String, data.get("note") as String)
        }
    }
}

internal fun MessengerRoom.canUsePrivateContact() = peerId != null && !selfNotes && !isGroup &&
    membership == MessengerMembership.Joined && encrypted && peerVerified && !contactKeyChanged &&
    !contactComparison.requiresCheck && contactKeyRevision != null

internal fun MessengerRoom.privateContact(contacts: Map<String, PrivateContact>): PrivateContact? {
    if (!canUsePrivateContact()) return null
    return contacts[peerId]?.takeIf { it.reference == contactKeyRevision?.localReference() }
}

internal fun MessengerRoom.privateNickname(contacts: Map<String, PrivateContact>): String? =
    privateContact(contacts)?.nickname?.ifBlank { null }

@Composable
internal fun PrivateContactDialog(inbox: InboxController, room: MessengerRoom, close: () -> Unit) {
    val local = inbox.value ?: return
    if (!room.canUsePrivateContact()) return
    val peer = room.peerId ?: return
    val reference = room.contactKeyRevision?.localReference() ?: return
    val saved = room.privateContact(local.privateContacts)
    var name by remember(inbox.owner, peer, reference) { mutableStateOf(saved?.nickname.orEmpty()) }
    var note by remember(inbox.owner, peer, reference) { mutableStateOf(saved?.note.orEmpty()) }
    val candidate = remember(reference, name, note) {
        runCatching { PrivateContact(reference, name.trim(), note.trim()) }.getOrNull()
    }
    AlertDialog(onDismissRequest = close, title = { Text("Nickname and note") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(peer)
            Text("Only you can see these on this phone. Signing out removes them.", style = MaterialTheme.typography.bodySmall)
            if (saved == null && peer in local.privateContacts)
                Text("The verified key changed. Saving replaces this contact’s earlier private details.")
            OutlinedTextField(name, { if (it.length <= 50) name = it }, Modifier.fillMaxWidth(),
                label = { Text("Nickname") }, singleLine = true)
            OutlinedTextField(note, { if (it.length <= 500) note = it }, Modifier.fillMaxWidth(),
                label = { Text("Private note") }, maxLines = 5)
            if (candidate == null && (name.isNotBlank() || note.isNotBlank()))
                Text("Use plain text on a single line. Leave out @ and colon characters in the nickname.")
            if (inbox.failure) Text("Could not save. Try a shorter note or free some space.")
            if (peer in local.privateContacts) TextButton(enabled = !inbox.writing, onClick = {
                inbox.save(local.copy(privateContacts = local.privateContacts - peer), close)
            }) { Text("Remove nickname and note") }
        }
    }, confirmButton = {
        TextButton(enabled = !inbox.writing && candidate != null && candidate != saved &&
            (peer in local.privateContacts || local.privateContacts.size < 1_000), onClick = {
            candidate?.let { inbox.save(local.copy(privateContacts = local.privateContacts + (peer to it)), close) }
        }) { Text("Save") }
    }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
